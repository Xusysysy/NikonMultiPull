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
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * CameraActor 集成测试（与桌面端 / tools/nikon_pull.py 同一模型）：
 *  - 连接就绪后一直挂起 0x9010（不依赖 ObjectAdded 事件）→ 队列里的照片自动下载
 *  - 多相机：每台独立连接/队列/重连；一台掉线/关机不影响其它相机；重新开机后自动重连
 *  - 下载中断（连接被复位）→ 自动重连 → 相机重新入队 → .part 断点续传
 */
class TransferIntegrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private val cams = mutableListOf<FakePtpCamera>()
    private val scopes = mutableListOf<CoroutineScope>()
    private val actors = mutableListOf<CameraActor>()
    private val repo = MemoryTransferRepository()

    @After fun tearDown() = runBlocking {
        actors.forEach { it.stop() }
        actors.clear()
        scopes.forEach { it.cancel() }
        scopes.clear()
        cams.forEach { it.stop() }
        cams.clear()
    }

    private fun settings(retries: Int = 6, backoff: Int = 100) = AppSettings(
        pollIntervalMs = 120, reconcileIntervalMs = 5000, downloadConcurrency = 4,
        objectNotReadyRetries = retries, objectNotReadyBackoffMs = backoff,
        transferTimeoutMs = 15000, saveDir = tmp.root.absolutePath, chunkBytes = 1024 * 1024,
    )

    private fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    private fun addActor(
        profile: CameraProfile, s: AppSettings = settings(), singleFolder: Boolean = false,
        notifier: (CameraStatus) -> Unit = {},
    ): CameraActor {
        val actor = CameraActor(
            profile, { s }, repo, DirectoryStorage(tmp.root) { singleFolder },
            sessionFactory = { host, port, _ -> PtpIpSession(host, port, Dispatchers.IO) },
            notifier = notifier,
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
        waitUntil(8000) { a.status.value.state == CameraRuntimeState.ONLINE }
        // 只入队、不推 ObjectAdded：验证 0x9010 常驻挂起能直接取到
        val h = cm.addObject("DSC_0001.JPG", 96 * 1024, readyAfterMs = 200)
        waitUntil(15000) { repo.all().any { it.status == TransferStatus.DONE } }
        val done = repo.all().first { it.status == TransferStatus.DONE }
        val norm = done.finalPath!!.replace('\\', '/')
        assertTrue(norm.contains("Pictures/NikonMultiPull/"))
        assertTrue(norm.endsWith("DSC_0001_cam-1.JPG"))
        val f = File(done.finalPath!!)
        assertTrue(f.exists())
        assertEquals(96 * 1024L, f.length())
        assertArrayEquals(cm.contentOf(h), f.readBytes())
        assertEquals(1, a.status.value.downloaded)
    }

    @Test fun threeCamerasDownloadConcurrently() = runBlocking {
        val camList = (1..3).map { cam("Nikon Z6III #$it", "SN-$it") }
        val actorList = camList.mapIndexed { i, c -> addActor(profile(c, "cam-${i + 1}")).also { it.start(newScope()) } }
        actorList.forEach { it.pair() }
        waitUntil(8000) { actorList.all { it.status.value.state == CameraRuntimeState.ONLINE } }
        val handles = camList.mapIndexed { i, c -> c.addObject("DSC_100$i.NEF", 200 * 1024 + i * 333) }
        waitUntil(20000) { repo.all().count { it.status == TransferStatus.DONE } == 3 }
        for (i in 0..2) {
            val rec = repo.all().first { it.cameraId == "cam-${i + 1}" && it.status == TransferStatus.DONE }
            assertArrayEquals(camList[i].contentOf(handles[i]), File(rec.finalPath!!).readBytes())
            assertEquals(1, actorList[i].status.value.downloaded)
        }
    }

    @Test fun oneCameraOfflineDoesNotBlockOthersAndReconnectsOnRestart() = runBlocking {
        val c1 = cam("Nikon Z6III", "SN-1")
        val c2 = cam("Nikon Z7II", "SN-2")
        val a1 = addActor(profile(c1, "cam-1")).also { it.start(newScope()) }
        val a2 = addActor(profile(c2, "cam-2")).also { it.start(newScope()) }
        a1.pair(); a2.pair()
        waitUntil(8000) { a1.status.value.state == CameraRuntimeState.ONLINE && a2.status.value.state == CameraRuntimeState.ONLINE }

        // 相机 1 "关机"：另一台照常工作
        c1.stop()
        waitUntil(8000) { a1.status.value.state != CameraRuntimeState.ONLINE }
        val h2 = c2.addObject("ok.jpg", 20 * 1024)
        waitUntil(12000) { repo.all().any { it.cameraId == "cam-2" && it.status == TransferStatus.DONE } }
        val rec2 = repo.all().first { it.cameraId == "cam-2" && it.status == TransferStatus.DONE }
        assertArrayEquals(c2.contentOf(h2), File(rec2.finalPath!!).readBytes())

        // 相机 1 "重新开机"（同端口重新监听，GUID 仍记得）→ 自动重连并继续收图
        c1.restart()
        waitUntil(15000) { a1.status.value.state == CameraRuntimeState.ONLINE }
        val h1 = c1.addObject("back.jpg", 24 * 1024)
        waitUntil(12000) { repo.all().any { it.cameraId == "cam-1" && it.status == TransferStatus.DONE } }
        val rec1 = repo.all().first { it.cameraId == "cam-1" && it.status == TransferStatus.DONE }
        assertArrayEquals(c1.contentOf(h1), File(rec1.finalPath!!).readBytes())
    }

    @Test fun interruptedDownloadResumesAfterReconnect() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"))
        a.start(newScope())
        a.pair()
        waitUntil(8000) { a.status.value.state == CameraRuntimeState.ONLINE }
        val size = 2 * 1024 * 1024
        val h = cm.addObject("big.jpg", size)
        val original = cm.contentOf(h).copyOf()
        cm.failDownloadAfterBytes = 900 * 1024
        waitUntil(40000) { repo.all().any { it.cameraId == "cam-1" && it.status == TransferStatus.DONE } }
        val done = repo.all().first { it.cameraId == "cam-1" && it.status == TransferStatus.DONE }
        val f = File(done.finalPath!!)
        assertEquals(size.toLong(), f.length())
        assertArrayEquals(original, f.readBytes())
        assertFalse(File(done.finalPath!! + ".part").exists())
        assertTrue("应经历至少一次中断重试", (done.attempts) >= 1)
    }

    @Test fun transferStatusAndSpeedPublishedWhileDownloading() = runBlocking {
        val cm = cam()
        cm.chunkDelayMs = 300 // 慢速：每 1MiB 块延迟 300ms，让速度采样窗口触发
        val seen = java.util.concurrent.CopyOnWriteArrayList<TransferProgress>()
        val a = addActor(profile(cm, "cam-1"), notifier = { st -> st.transfer?.let { seen.add(it) } })
        a.start(newScope())
        a.pair()
        waitUntil(8000) { a.status.value.state == CameraRuntimeState.ONLINE }
        cm.addObject("DSC_0710.NEF", 2 * 1024 * 1024)
        waitUntil(15000) { repo.all().any { it.status == TransferStatus.DONE } }
        // 下载过程中状态流里应能看到 transfer（UI 显示「下载中」），且带速度
        assertTrue("下载中状态未推给 UI", seen.isNotEmpty())
        assertTrue("下载速度应 > 0", seen.any { it.speedBps > 0 })
        // 下载完成后 transfer 应清空（UI 恢复空闲）
        waitUntil(3000) { a.status.value.transfer == null }
        assertEquals(CameraRuntimeState.ONLINE, a.status.value.state)
    }

    @Test fun singleFolderModeIgnoresCameraAndDate() = runBlocking {
        val cm = cam("Nikon Z6III", "SN-FLAT")
        val a = addActor(profile(cm, "10.234.123.133:15740"), singleFolder = true)
        a.start(newScope())
        a.pair()
        waitUntil(8000) { a.status.value.state == CameraRuntimeState.ONLINE }
        cm.addObject("DSC_0700.NEF", 40 * 1024)
        waitUntil(15000) { repo.all().any { it.status == TransferStatus.DONE } }
        val done = repo.all().first { it.status == TransferStatus.DONE }
        val norm = done.finalPath!!.replace('\\', '/')
        // 单文件夹：.../Pictures/NikonMultiPull/<文件名>，没有 相机名/日期 子目录
        assertTrue(norm, norm.endsWith("Pictures/NikonMultiPull/DSC_0700_10.234.123.133_15740.NEF"))
        val tail = norm.substringAfter("Pictures/NikonMultiPull/")
        assertFalse("单文件夹下不应再有子目录: $tail", tail.contains('/'))
        assertTrue(File(done.finalPath!!).exists())
    }

    @Test fun discardQueueDropsQueuedPhotosAndResumesNormalDownload() = runBlocking {
        val cm = cam()
        val a = addActor(profile(cm, "cam-1"))
        a.start(newScope())
        a.pair()
        waitUntil(8000) { a.status.value.state == CameraRuntimeState.ONLINE }
        val before = cm.stats.partialReads.get()
        assertTrue(a.discardQueue())
        cm.addObject("drop1.jpg", 40 * 1024)
        cm.addObject("drop2.jpg", 44 * 1024)
        // 两张都被完整读出并丢弃（相机侧完成队列项），没有 DONE 记录
        waitUntil(15000) { cm.stats.partialReads.get() >= before + 2 }
        assertTrue("丢弃的照片不应保存", repo.all().none { it.status == TransferStatus.DONE })
        // 等丢弃窗口（初始 4s）过期后恢复正常下载
        delay(4600)
        val h3 = cm.addObject("keep.jpg", 48 * 1024)
        waitUntil(15000) { repo.all().any { it.status == TransferStatus.DONE } }
        val done = repo.all().first { it.status == TransferStatus.DONE }
        assertTrue(done.finalPath!!.endsWith("keep_cam-1.jpg"))
        assertArrayEquals(cm.contentOf(h3), File(done.finalPath!!).readBytes())
        assertEquals(1, repo.all().count { it.status == TransferStatus.DONE })
    }
}
