package dev.nikonmultipull.transfer

import dev.nikonmultipull.data.AppSettings
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.data.MemoryTransferRepository
import dev.nikonmultipull.data.TransferStatus
import dev.nikonmultipull.ptpip.FakePtpCamera
import dev.nikonmultipull.ptpip.PtpIpSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 集成测试：CameraActor（Z6III 实测协议：0x952B/0x935A 配对 + 0x9010/0x101B 队列下载）+ FakePtpCamera。
 * 覆盖：配对/自动连接、多相机同时新照片、重复事件、断网恢复、App 重启恢复、文件名冲突、对象未就绪、下载中断续传。
 */
class TransferIntegrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private val cams = mutableListOf<FakePtpCamera>()
    private val scopes = mutableListOf<CoroutineScope>()
    private val actors = mutableListOf<CameraActor>()

    @After fun tearDown() = runBlocking {
        actors.forEach { it.stop() }
        actors.clear()
        scopes.forEach { it.cancel() }
        scopes.clear()
        cams.forEach { it.stop() }
        cams.clear()
    }

    private val repo = MemoryTransferRepository()
    private val semaphore = Semaphore(4)

    private fun settings(retries: Int = 8, backoff: Int = 100, reconcile: Int = 5000) = AppSettings(
        pollIntervalMs = 120, reconcileIntervalMs = reconcile, downloadConcurrency = 4,
        objectNotReadyRetries = retries, objectNotReadyBackoffMs = backoff, transferTimeoutMs = 15000,
        saveDir = tmp.root.absolutePath,
    )

    private fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    private fun addActor(profile: CameraProfile, s: AppSettings = settings()): CameraActor {
        val actor = CameraActor(
            profile, { s }, repo, DirectoryStorage(tmp.root), semaphore,
            sessionFactory = { host, port, _ -> PtpIpSession(host, port, Dispatchers.IO) },
            log = { lvl, msg -> if (lvl == "ERROR" || lvl == "WARN") System.err.println("[test][$lvl] $msg") },
        )
        actors += actor
        return actor
    }

    private fun cam(name: String = "Nikon Z6III", serial: String = "SN-1"): FakePtpCamera =
        FakePtpCamera(name, serial).also { cams += it; it.start() }

    private fun profile(cam: FakePtpCamera, id: String) =
        CameraProfile(id = id, displayName = cam.name, host = "127.0.0.1", port = cam.port, serial = cam.serial, autoPull = true)

    private suspend fun waitUntil(timeoutMs: Long = 15000, cond: suspend () -> Boolean) {
        withTimeout(timeoutMs) { while (!cond()) delay(40) }
    }

    @Test fun pairThenAutoDownloadNewPhoto() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"))
        a.start(newScope())
        val guid = a.pair()
        assertTrue("相机应记住 GUID", cm.pairedGuids.contains(guid))
        assertTrue(a.profile.paired)
        assertEquals(CameraRuntimeState.ONLINE, a.status.value.state)
        val h = cm.addObject("DSC_0001.JPG", 96 * 1024, readyAfterMs = 200)
        cm.emitObjectAdded(h, 50)
        waitUntil(15000) { repo.all().any { it.status == TransferStatus.DONE } }
        val done = repo.all().first { it.status == TransferStatus.DONE }
        val norm = done.finalPath!!.replace('\\', '/')
        assertTrue(norm.contains("Pictures/NikonMultiPull/"))
        assertTrue(norm.endsWith("DSC_0001_cam-1.JPG"))
        val f = File(done.finalPath!!)
        assertTrue(f.exists())
        assertEquals((96 * 1024).toLong(), f.length())
        assertTrue(f.readBytes().contentEquals(cm.contentOf(h)))
    }

    @Test fun duplicateObjectAddedDoesNotDownloadTwice() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"))
        a.start(newScope())
        a.pair()
        val h = cm.addObject("dup.jpg", 32 * 1024)
        repeat(4) { cm.emitObjectAdded(h) }
        waitUntil(15000) { repo.all().count { it.status == TransferStatus.DONE } == 1 }
        delay(1200)
        assertEquals(1, repo.all().count { it.status == TransferStatus.DONE })
        assertEquals(1, cm.stats.nextTransfers.get())
        assertEquals(1, a.status.value.downloaded)
    }

    @Test fun objectNotReadyRetriesThenDownloads() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"), settings(retries = 12, backoff = 100))
        a.start(newScope())
        a.pair()
        val h = cm.addObject("slow.jpg", 16 * 1024, readyAfterMs = 700)
        cm.emitObjectAdded(h, 0)
        waitUntil(20000) { repo.all().any { it.status == TransferStatus.DONE } }
        assertEquals(1, repo.all().count { it.status == TransferStatus.DONE })
    }

    @Test fun objectNeverReadyFailsAfterRetries() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"), settings(retries = 2, backoff = 50))
        a.start(newScope())
        a.pair()
        val h = cm.addObject("never.jpg", 16 * 1024, readyAfterMs = 60_000)
        cm.emitObjectAdded(h, 0)
        waitUntil(20000) { repo.all().any { it.status == TransferStatus.FAILED } }
        assertEquals("OBJECT_NOT_READY", repo.all().first { it.status == TransferStatus.FAILED }.error)
    }

    @Test fun downloadInterruptedThenResumedAfterReconnect() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"))
        a.start(newScope())
        a.pair()
        val h = cm.addObject("big.jpg", 2 * 1024 * 1024)
        val original = cm.contentOf(h)
        cm.failDownloadAfterBytes = 900 * 1024
        cm.emitObjectAdded(h, 0)
        waitUntil(15000) { repo.all().any { it.status == TransferStatus.PAUSED } }
        val paused = repo.all().first { it.status == TransferStatus.PAUSED }
        val partFile = File(tmp.root, paused.finalPath!! + ".part")
        assertTrue(".part 应保留: ${partFile.absolutePath}", partFile.exists())
        assertTrue(partFile.length() in 1 until original.size.toLong())
        assertFalse(File(tmp.root, paused.finalPath!!).exists())
        // 相机恢复（中断注入关闭）；测试相机重连后把未下完对象重新入队并发 ObjectAdded
        cm.failDownloadAfterBytes = null
        waitUntil(30000) { repo.all().any { it.status == TransferStatus.DONE } }
        val done = repo.all().first { it.status == TransferStatus.DONE }
        val f = File(done.finalPath!!)
        assertEquals(original.size.toLong(), f.length())
        assertTrue(f.readBytes().contentEquals(original))
        assertFalse(File(tmp.root, paused.finalPath!! + ".part").exists())
    }

    @Test fun cameraDropReconnectAndBackfill() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"))
        a.start(newScope())
        a.pair()
        waitUntil { a.status.value.state == CameraRuntimeState.ONLINE }
        cm.dropConnections()
        waitUntil(15000) { a.status.value.state != CameraRuntimeState.ONLINE || a.status.value.lastError != null }
        // 离线期间"拍"一张：入队 + 事件（事件留在相机侧，重连后经 0x90C7 轮询取到）
        val h = cm.addObject("missed.jpg", 40 * 1024)
        cm.emitObjectAdded(h, 0)
        waitUntil(30000) { repo.all().count { it.status == TransferStatus.DONE } == 1 }
        val done = repo.all().first { it.status == TransferStatus.DONE }
        assertTrue(done.finalPath!!.endsWith("missed_cam-1.jpg"))
        assertEquals(40 * 1024L, File(done.finalPath!!).length())
    }

    @Test fun appRestartWithSavedGuidAutoReconnectsAndBackfills() = runBlocking {
        val cm = cam()
        val a1 = addActor(profile(cm, "cam-1"))
        a1.start(newScope())
        val guid = a1.pair()
        val h1 = cm.addObject("first.jpg", 20 * 1024)
        cm.emitObjectAdded(h1, 0)
        waitUntil(15000) { repo.all().count { it.status == TransferStatus.DONE } == 1 }
        a1.stop()
        // "重启"：新 Actor 只用持久化的 GUID（无需 PIN）
        val h2 = cm.addObject("second.jpg", 24 * 1024)
        cm.emitObjectAdded(h2, 0)
        val a2 = addActor(profile(cm, "cam-1").copy(guidHex = guid, paired = true))
        a2.start(newScope())
        waitUntil(20000) { a2.status.value.state == CameraRuntimeState.ONLINE }
        waitUntil(20000) { repo.all().any { it.originalFilename == "second.jpg" && it.status == TransferStatus.DONE } }
        val done2 = repo.all().first { it.originalFilename == "second.jpg" && it.status == TransferStatus.DONE }
        assertEquals(24 * 1024L, File(done2.finalPath!!).length())
        assertEquals(guid, a2.profile.guidHex)
    }

    @Test fun filenameConflictBetweenObjectsNeverOverwrites() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"))
        a.start(newScope())
        a.pair()
        val h1 = cm.addObject("same.jpg", 10 * 1024)
        val h2 = cm.addObject("same.jpg", 12 * 1024)
        cm.emitObjectAdded(h1, 0)
        cm.emitObjectAdded(h2, 0)
        waitUntil(20000) { repo.all().count { it.status == TransferStatus.DONE } == 2 }
        val paths = repo.all().filter { it.status == TransferStatus.DONE }.map { it.finalPath!! }.toSet()
        assertEquals(2, paths.size)
        assertTrue(paths.any { it.endsWith("same_cam-1.jpg") })
        assertTrue(paths.any { it.endsWith("same_cam-1_1.jpg") })
        assertEquals(10 * 1024L, File(paths.first { it.endsWith("same_cam-1.jpg") }).length())
        assertEquals(12 * 1024L, File(paths.first { it.endsWith("same_cam-1_1.jpg") }).length())
    }

    @Test fun oneCameraOfflineDoesNotBlockOtherCamera() = runBlocking {
        val c1 = cam("Nikon Z6III", "SN-1")
        val c2 = cam("Nikon Z7II", "SN-2")
        val a1 = addActor(profile(c1, "cam-1")); a1.start(newScope()); a1.pair()
        val a2 = addActor(profile(c2, "cam-2")); a2.start(newScope()); a2.pair()
        waitUntil { a1.status.value.state == CameraRuntimeState.ONLINE && a2.status.value.state == CameraRuntimeState.ONLINE }
        c1.stop()
        waitUntil(15000) { a1.status.value.state != CameraRuntimeState.ONLINE }
        val h = c2.addObject("ok.jpg", 20 * 1024)
        c2.emitObjectAdded(h, 0)
        waitUntil(15000) { repo.all().count { it.status == TransferStatus.DONE } == 1 }
        assertTrue(repo.all().first { it.status == TransferStatus.DONE }.finalPath!!.contains("cam-2"))
    }

    @Test fun unknownEventDoesNotBreakSession() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"))
        a.start(newScope())
        a.pair()
        cm.emitEvent(0x4111, listOf(1, 2), 20)
        delay(200)
        val h = cm.addObject("after.jpg", 12 * 1024)
        cm.emitObjectAdded(h, 0)
        waitUntil(15000) { repo.all().any { it.status == TransferStatus.DONE } }
        assertTrue(repo.all().first { it.status == TransferStatus.DONE }.finalPath!!.endsWith("after_cam-1.jpg"))
    }
}
