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
import java.util.concurrent.ConcurrentHashMap

/**
 * 集成测试：CameraActor（每相机一个 Actor） + FakePtpCamera 多相机 + 内存记录仓库 + 目录存储。
 * 覆盖：多相机同时在线/同时新照片、重复事件、断网恢复、应用重启恢复、文件名冲突、对象未就绪、下载中断续传。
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

    private fun settings(retries: Int = 6, backoff: Int = 120, reconcile: Int = 5000) = AppSettings(
        pollIntervalMs = 120, reconcileIntervalMs = reconcile, downloadConcurrency = 4,
        objectNotReadyRetries = retries, objectNotReadyBackoffMs = backoff, transferTimeoutMs = 15000,
        saveDir = tmp.root.absolutePath,
    )

    private fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    private fun addActor(profile: CameraProfile, s: AppSettings = settings(), scope: CoroutineScope = newScope()): CameraActor {
        val actor = CameraActor(
            profile, { s }, repo, DirectoryStorage(tmp.root), semaphore,
            sessionFactory = { host, port, _ -> PtpIpSession(host, port, Dispatchers.IO) },
            log = { lvl, msg -> System.err.println("[test][$lvl] $msg") },
        )
        actors += actor
        return actor
    }

    private fun cam(name: String, serial: String, pin: String = "1234"): FakePtpCamera =
        FakePtpCamera(name, serial, pin).also { cams += it; it.start() }

    private fun profile(cam: FakePtpCamera, id: String) =
        CameraProfile(id = id, displayName = cam.name, host = "127.0.0.1", port = cam.port, serial = cam.serial, autoPull = true)

    private suspend fun waitUntil(timeoutMs: Long = 15000, cond: suspend () -> Boolean) {
        withTimeout(timeoutMs) { while (!cond()) delay(40) }
    }

    @Test fun threeCamerasPairConcurrentlyAndDownloadNewPhotos() = runBlocking {
        val c = listOf(cam("Nikon Z6II", "SN-1"), cam("Nikon Z7II", "SN-2"), cam("Nikon Z9", "SN-3"))
        val list = c.mapIndexed { i, cm -> addActor(profile(cm, "cam-${i + 1}")).also { it.start(newScope()) } }
        list.forEach { it.pair("1234"); it.resumeAfterPair() }
        waitUntil { list.all { it.status.value.state == CameraRuntimeState.ONLINE } }
        c.forEachIndexed { i, cm ->
            val h = cm.addObject("DSC_100$i.JPG", 96 * 1024, readyAfterMs = 200)
            cm.emitObjectAdded(h, delayMs = 100)
        }
        waitUntil(20000) { repo.all().count { it.status == TransferStatus.DONE } == 3 }
        val recs = repo.all().filter { it.status == TransferStatus.DONE }
        assertEquals(3, recs.size)
        recs.forEach { r ->
            val f = File(r.finalPath!!)
            assertTrue("文件应存在 ${r.finalPath}", f.exists())
            assertEquals(96 * 1024L, f.length())
        }
        assertTrue(recs.map { it.finalPath!! }.toString(), recs.any { it.finalPath!!.contains("DSC_1000_cam-1.JPG") })
        assertTrue(recs.any { it.finalPath!!.contains("DSC_1001_cam-2.JPG") })
        assertTrue(recs.any { it.finalPath!!.contains("DSC_1002_cam-3.JPG") })
        assertTrue(recs.map { it.finalPath!! }.toString(), recs.all { it.finalPath!!.contains("Pictures") && it.finalPath!!.contains("NikonMultiPull") && it.finalPath!!.contains(Regex("\\d{4}-\\d{2}-\\d{2}")) })
    }

    @Test fun duplicateObjectAddedDoesNotDownloadTwice() = runBlocking {
        val cm = cam("Nikon Z6II", "SN-1")
        val a = addActor(profile(cm, "cam-1")).also { it.start(newScope()) }
        a.pair("1234").also { a.resumeAfterPair() }
        waitUntil { a.status.value.state == CameraRuntimeState.ONLINE }
        val h = cm.addObject("dup.jpg", 32 * 1024)
        repeat(4) { cm.emitObjectAdded(h) }
        cm.flushEvents()
        waitUntil(15000) { repo.all().count { it.status == TransferStatus.DONE } == 1 }
        delay(700)
        assertEquals(1, repo.all().count { it.status == TransferStatus.DONE })
        assertEquals(1, cm.stats.downloads.get())
        assertEquals(1, a.status.value.downloaded)
    }

    @Test fun objectNotReadyRetriesThenDownloads() = runBlocking {
        val cm = cam("Nikon Z6II", "SN-1")
        val a = addActor(profile(cm, "cam-1"), settings(retries = 10, backoff = 100)).also { it.start(newScope()) }
        a.pair("1234").also { a.resumeAfterPair() }
        waitUntil { a.status.value.state == CameraRuntimeState.ONLINE }
        val h = cm.addObject("slow.jpg", 16 * 1024, readyAfterMs = 700)
        cm.emitObjectAdded(h)
        cm.flushEvents()
        waitUntil(20000) { repo.all().any { it.status == TransferStatus.DONE } }
        assertEquals(1, repo.all().count { it.status == TransferStatus.DONE })
    }

    @Test fun objectNeverReadyFailsAfterRetries() = runBlocking {
        val cm = cam("Nikon Z6II", "SN-1")
        val a = addActor(profile(cm, "cam-1"), settings(retries = 2, backoff = 50)).also { it.start(newScope()) }
        a.pair("1234").also { a.resumeAfterPair() }
        waitUntil { a.status.value.state == CameraRuntimeState.ONLINE }
        val h = cm.addObject("never.jpg", 16 * 1024, readyAfterMs = 60_000)
        cm.emitObjectAdded(h)
        cm.flushEvents()
        waitUntil(15000) { repo.all().any { it.status == TransferStatus.FAILED } }
        assertEquals("OBJECT_NOT_READY", repo.all().first { it.status == TransferStatus.FAILED }.error)
    }

    @Test fun downloadInterruptedThenResumedAfterReconnect() = runBlocking {
        val cm = cam("Nikon Z6II", "SN-1")
        val a = addActor(profile(cm, "cam-1"), settings()).also { it.start(newScope()) }
        a.pair("1234").also { a.resumeAfterPair() }
        waitUntil { a.status.value.state == CameraRuntimeState.ONLINE }
        val h = cm.addObject("big.jpg", 2 * 1024 * 1024)
        cm.failDownloadAfterBytes = 900 * 1024
        cm.emitObjectAdded(h)
        cm.flushEvents()
        waitUntil(15000) { repo.all().any { it.status == TransferStatus.PAUSED } }
        val paused = repo.all().first { it.status == TransferStatus.PAUSED }
        assertTrue(paused.error!!.contains("DOWNLOAD_INTERRUPTED") || paused.error!!.contains("SESSION_DISCONNECTED"))
        // 中断时 Actor 已自动重连，可能很快续传完成：接受 PAUSED（.part 保留）或已续传 DONE
        if (paused.status == TransferStatus.PAUSED && !repo.all().any { it.status == TransferStatus.DONE }) {
            val partFile = if (File(paused.finalPath!!).isAbsolute) File(paused.finalPath!! + ".part") else File(tmp.root, paused.finalPath!! + ".part")
            assertTrue(".part 应保留: ${paused.finalPath} exists=${partFile.exists()} size=${partFile.length()} finalExists=${File(paused.finalPath!!).exists()}", partFile.exists())
            assertTrue(partFile.length() in 1..(2 * 1024 * 1024 - 1))
            assertFalse(File(paused.finalPath!!).exists())
        }
        // 相机恢复：断开注入结束 → Actor 自动重连 + 对账 → 续传完成
        cm.failDownloadAfterBytes = null
        waitUntil(30000) { repo.all().any { it.status == TransferStatus.DONE } }
        val done = repo.all().first { it.status == TransferStatus.DONE }
        assertEquals(2 * 1024 * 1024L, File(done.finalPath!!).length())
        assertFalse(File(done.finalPath!! + ".part").exists())
        assertTrue(File(done.finalPath!!).readBytes().contentEquals(cm.contentOf(h)))
    }

    @Test fun cameraDropAndReconnectBackfillsMissedPhoto() = runBlocking {
        val cm = cam("Nikon Z6II", "SN-1")
        val a = addActor(profile(cm, "cam-1"), settings(reconcile = 600)).also { it.start(newScope()) }
        a.pair("1234").also { a.resumeAfterPair() }
        waitUntil { a.status.value.state == CameraRuntimeState.ONLINE }
        cm.dropConnections()
        waitUntil(15000) { a.status.value.state != CameraRuntimeState.ONLINE }
        // 离线期间相机"拍了"一张（不推事件，靠重连后的对账发现）
        cm.addObject("missed.jpg", 40 * 1024)
        waitUntil(30000) { repo.all().count { it.status == TransferStatus.DONE } == 1 }
        val done = repo.all().first { it.status == TransferStatus.DONE }
        assertTrue(done.finalPath!!.endsWith("missed_cam-1.jpg"))
        assertEquals(40 * 1024L, File(done.finalPath!!).length())
    }

    @Test fun appRestartWithSavedGuidAutoReconnectsAndBackfills() = runBlocking {
        val cm = cam("Nikon Z6II", "SN-1")
        val a1 = addActor(profile(cm, "cam-1")).also { it.start(newScope()) }
        val guid = a1.pair("1234").also { a1.resumeAfterPair() }
        waitUntil { a1.status.value.state == CameraRuntimeState.ONLINE }
        val h1 = cm.addObject("first.jpg", 20 * 1024)
        cm.emitObjectAdded(h1); cm.flushEvents()
        waitUntil(15000) { repo.all().count { it.status == TransferStatus.DONE } == 1 }
        a1.stop()
        // "重启"：新 Actor 只用持久化的 GUID（无需 PIN）
        cm.addObject("second.jpg", 24 * 1024)
        val a2 = addActor(profile(cm, "cam-1").copy(guidHex = guid, paired = true), settings(reconcile = 500))
        a2.start(newScope())
        waitUntil(20000) { a2.status.value.state == CameraRuntimeState.ONLINE }
        waitUntil(20000) { repo.all().any { it.originalFilename == "second.jpg" && it.status == TransferStatus.DONE } }
        val done2 = repo.all().first { it.originalFilename == "second.jpg" && it.status == TransferStatus.DONE }
        assertEquals(24 * 1024L, File(done2.finalPath!!).length())
        assertEquals(guid, a2.profile.guidHex)
    }

    @Test fun filenameConflictBetweenObjectsNeverOverwrites() = runBlocking {
        val cm = cam("Nikon Z6II", "SN-1")
        val a = addActor(profile(cm, "cam-1"), settings()).also { it.start(newScope()) }
        a.pair("1234").also { a.resumeAfterPair() }
        waitUntil { a.status.value.state == CameraRuntimeState.ONLINE }
        val h1 = cm.addObject("same.jpg", 10 * 1024)
        val h2 = cm.addObject("same.jpg", 12 * 1024) // 不同句柄、同名 → _1 后缀
        // 对账在 connect 时已触发：两个同名对象可能先后（串行）下载完成，因此允许 1 或 2 条
        waitUntil(15000) { repo.all().count { it.status == TransferStatus.DONE } >= 1 }
        cm.emitObjectAdded(h2); cm.flushEvents()
        waitUntil(15000) { repo.all().count { it.status == TransferStatus.DONE } == 2 }
        val paths = repo.all().filter { it.status == TransferStatus.DONE }.map { it.finalPath!! }.toSet()
        assertEquals(2, paths.size)
        assertTrue(paths.any { it.endsWith("same_cam-1.jpg") })
        assertTrue(paths.any { it.endsWith("same_cam-1_1.jpg") })
        assertEquals(10 * 1024L, File(paths.first { it.endsWith("same_cam-1.jpg") }).length())
        assertEquals(12 * 1024L, File(paths.first { it.endsWith("same_cam-1_1.jpg") }).length())
    }

    @Test fun oneCameraOfflineDoesNotBlockOtherCamera() = runBlocking {
        val c1 = cam("Nikon Z6II", "SN-1", "1111")
        val c2 = cam("Nikon Z7", "SN-2", "2222")
        val a1 = addActor(profile(c1, "cam-1")).also { it.start(newScope()) }; a1.pair("1111").also { a1.resumeAfterPair() }
        val a2 = addActor(profile(c2, "cam-2")).also { it.start(newScope()) }; a2.pair("2222").also { a2.resumeAfterPair() }
        waitUntil { a1.status.value.state == CameraRuntimeState.ONLINE && a2.status.value.state == CameraRuntimeState.ONLINE }
        c1.stop() // 1 号相机彻底离线
        waitUntil(15000) { a1.status.value.state != CameraRuntimeState.ONLINE }
        val h = c2.addObject("ok.jpg", 20 * 1024)
        c2.emitObjectAdded(h); c2.flushEvents()
        waitUntil(15000) { repo.all().count { it.status == TransferStatus.DONE } == 1 }
        assertTrue(repo.all().first { it.status == TransferStatus.DONE }.finalPath!!.contains("cam-2"))
    }
}
