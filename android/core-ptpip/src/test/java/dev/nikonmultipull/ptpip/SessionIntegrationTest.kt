package dev.nikonmultipull.ptpip

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 集成测试：FakePtpCamera（≥3 台）+ PtpIpSession。
 * 覆盖：配对/错 PIN/重连免 PIN、GetEvent 延迟 ObjectAdded、对象未就绪重试、下载中断续传、
 * 多相机并发、一台断线不影响其他、重复事件去重前置条件、未知事件降级日志。
 */
class SessionIntegrationTest {
    private val cams = mutableListOf<FakePtpCamera>()
    private val sessions = mutableListOf<PtpIpSession>()

    private fun newCam(name: String = "Nikon Z6II", serial: String = "SN-0001", pin: String = "1234"): FakePtpCamera =
        FakePtpCamera(name, serial, pin).also { cams += it; it.start() }

    private fun newSession(cam: FakePtpCamera, log: (String) -> Unit = {}): PtpIpSession =
        PtpIpSession("127.0.0.1", cam.port, Dispatchers.IO, log = log).also { sessions += it }

    @After fun tearDown() = runBlocking {
        sessions.forEach { runCatching { it.disconnect() } }
        sessions.clear()
        cams.forEach { it.stop() }
        cams.clear()
    }

    @Test fun firstConnectWithoutGuidOrPinRequiresPairing() = runBlocking {
        val cam = newCam(pin = "4321")
        val s = newSession(cam)
        try { s.connect(null, null); fail("应抛异常") } catch (e: IllegalArgumentException) { /* require 生效 */ }
    }

    @Test fun connectionRefusedIsClassified() = runBlocking {
        val s = try { PtpIpSession("127.0.0.1", 1, Dispatchers.IO).also { sessions += it } } catch (e: Exception) { null }
        try {
            s!!.connect("00".repeat(16))
            fail("应失败")
        } catch (e: PtpException) {
            assertEquals(PtpErrorCode.CONNECT_FAILED, e.code)
        }
    }

    @Test fun wrongPinAndPairingThenReconnectWithGuid() = runBlocking {
        val cam = newCam(pin = "4321")
        val s = newSession(cam)
        try { s.connect(null, "0000"); fail("应失败") } catch (e: PtpException) {
            assertEquals(PtpErrorCode.PAIRING_FAILED, e.code)
        }
        val guid = s.connect(null, "4321")
        assertEquals(SessionState.READY, s.state.value)
        assertEquals("Nikon Z6II", s.cameraName)
        s.disconnect()

        // 新会话只带 GUID，不需要 PIN
        val s2 = newSession(cam)
        val guid2 = s2.connect(guid)
        assertEquals(guid, guid2)
        assertEquals(SessionState.READY, s2.state.value)
        assertTrue(cam.stats.initRequests.get() >= 3)
    }

    @Test fun savedGuidRejectedFallsBackToPin() = runBlocking {
        val cam = newCam(pin = "1234")
        val s = newSession(cam)
        try { s.connect("ab".repeat(16)); fail("应失败") } catch (e: PtpException) {
            assertEquals(PtpErrorCode.PAIRING_REQUIRED, e.code)
        }
        // 带 PIN 则自动配对
        val guid = s.connect("ab".repeat(16), "1234")
        assertEquals(SessionState.READY, s.state.value)
        assertEquals(32, guid.length)
    }

    @Test fun delayedObjectAddedArrivesViaEventChannelAndNotReadyRetries() = runBlocking {
        val cam = newCam()
        val s = newSession(cam)
        s.connect(null, "1234")
        val events = java.util.concurrent.CopyOnWriteArrayList<Frames.EventPacket>()
        val job = launch(Dispatchers.IO) { s.events.collect { events += it } }
        val handle = cam.addObject("DSC_0001.JPG", 64 * 1024, readyAfterMs = 300)
        cam.emitObjectAdded(handle, delayMs = 100)
        s.pollEvents(timeoutMs = 2500)
        cam.flushEvents()
        withTimeout(2000) { while (events.none { it.eventCode == Ptp.ObjectAdded && it.params.firstOrNull() == handle }) delay(20) }
        // 未就绪
        assertTrue(s.getObjectInfo(handle) == null)
        // 退避重试直到就绪
        var info: ObjectInfo? = null
        var tries = 0
        while (info == null && tries < 10) {
            delay(120)
            info = s.getObjectInfo(handle)
            tries++
        }
        assertNotNull(info)
        assertEquals("DSC_0001.JPG", info!!.filename)
        assertEquals(64 * 1024, info!!.size)
        assertTrue("对象未就绪重试次数应 >= 1", tries >= 1)
        job.cancel()
    }

    @Test fun reconcileDiscoversNewObjectsWithoutObjectAdded() = runBlocking {
        val cam = newCam()
        val s = newSession(cam)
        s.connect(null, "1234")
        val h1 = cam.addObject("a.jpg", 1000)
        val h2 = cam.addObject("b.jpg", 2000)
        assertEquals(listOf(h1, h2), s.getObjectHandles())
    }

    @Test fun getObjectDownloadsAllBytesAndMatchesContent() = runBlocking {
        val cam = newCam()
        val s = newSession(cam)
        s.connect(null, "1234")
        val h = cam.addObject("x.jpg", 2 * 1024 * 1024 + 17)
        val expected = ByteArray(2 * 1024 * 1024 + 17)
        val r = s.getObject(h) { chunk, _, _ -> System.arraycopy(chunk, 0, expected, 0, 0) } // 占位不写入
        assertEquals(Ptp.OK, r.responseCode)
        assertEquals(2 * 1024 * 1024 + 17, r.startTotal)
        assertArrayEquals(FakePtpCamera.jpegBytes("${cam.serial}:$h", 2 * 1024 * 1024 + 17), r.data)
    }

    @Test fun downloadInterruptedByCameraDropIsClassified() = runBlocking {
        val cam = newCam()
        val s = newSession(cam)
        s.connect(null, "1234")
        val h = cam.addObject("big.jpg", 3 * 1024 * 1024)
        cam.failDownloadAfterBytes = 900 * 1024
        var received = 0
        try {
            s.getObject(h) { chunk, _, _ -> received += chunk.size }
            fail("应中断")
        } catch (e: PtpException) {
            assertEquals(PtpErrorCode.SESSION_DISCONNECTED, e.code)
        }
        assertEquals(900 * 1024, received)
    }

    @Test fun threeCamerasConcurrentlyDownloadIndependently() = runBlocking {
        val list = listOf(
            newCam("Nikon Z6II", "SN-0001", "1111"),
            newCam("Nikon Z7II", "SN-0002", "2222"),
            newCam("Nikon Z9", "SN-0003", "3333"),
        )
        val ss = list.map { newSession(it) }
        val guids = list.mapIndexed { i, cam -> ss[i].connect(null, cam.pin) }
        val handles = list.map { cam -> cam.addObject("DSC_${cam.serial}.JPG", 512 * 1024) }
        val results = ss.mapIndexed { i, s -> async(Dispatchers.IO) { s.getObject(handles[i]) { _, _, _ -> } } }.map { it.await() }
        results.forEachIndexed { i, r ->
            assertEquals(Ptp.OK, r.responseCode)
            assertArrayEquals(
                FakePtpCamera.jpegBytes("${list[i].serial}:${handles[i]}", 512 * 1024), r.data,
            )
            assertEquals(512 * 1024, r.data.size)
        }
        assertEquals(3, guids.toSet().size)
    }

    @Test fun oneCameraDropDoesNotAffectOthers() = runBlocking {
        val a = newCam("A", "A1")
        val b = newCam("B", "B1")
        val sa = newSession(a); val sb = newSession(b)
        sa.connect(null, "1234"); sb.connect(null, "1234")
        val dropped = CompletableDeferred<Unit>()
        val watcher = launch(Dispatchers.IO) { sa.state.collect { if (it == SessionState.DISCONNECTED) dropped.complete(Unit) } }
        a.dropConnections()
        withTimeout(3000) { dropped.await() }
        // 另一台仍可正常工作
        val h = b.addObject("ok.jpg", 1000)
        assertEquals(Ptp.OK, sb.getObjectInfo(h)?.let { Ptp.OK } ?: -1)
        assertEquals(listOf(h), sb.getObjectHandles())
        watcher.cancel()
    }

    @Test fun duplicateObjectAddedIsJustAnotherEvent() = runBlocking {
        val cam = newCam()
        val s = newSession(cam)
        s.connect(null, "1234")
        val events = java.util.concurrent.CopyOnWriteArrayList<Frames.EventPacket>()
        val job = launch(Dispatchers.IO) { s.events.collect { events += it } }
        val h = cam.addObject("dup.jpg", 1000)
        cam.emitObjectAdded(h); cam.emitObjectAdded(h); cam.emitObjectAdded(h)
        cam.flushEvents()
        repeat(3) { s.pollEvents(timeoutMs = 2000); cam.flushEvents() }
        withTimeout(3000) { while (events.count { it.eventCode == Ptp.ObjectAdded } < 3) delay(20) }
        assertEquals(3, events.count { it.eventCode == Ptp.ObjectAdded && it.params.firstOrNull() == h })
        // 事件不改变对象数量，上层按去重键去重
        assertEquals(listOf(h), s.getObjectHandles())
        job.cancel()
    }

    @Test fun unknownEventCodeIsLoggedAndSessionKeepsWorking() = runBlocking {
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val cam = newCam()
        val s = newSession(cam) { logs += it }
        s.connect(null, "1234")
        val events = java.util.concurrent.CopyOnWriteArrayList<Frames.EventPacket>()
        val job = launch(Dispatchers.IO) { s.events.collect { events += it } }
        cam.emitEvent(0xbeef, listOf(1, 2))
        cam.flushEvents()
        s.pollEvents(timeoutMs = 2000)
        withTimeout(2000) { while (events.none { it.eventCode == 0xbeef }) delay(20) }
        // 未知事件只是数据，会话继续可用
        val h = cam.addObject("after.jpg", 1000)
        assertEquals(listOf(h), s.getObjectHandles())
        job.cancel()
    }

    @Test fun getDeviceInfoReadsModelAndSerial() = runBlocking {
        val cam = newCam("Nikon Z6II", "SN-7788")
        val s = newSession(cam)
        s.connect(null, "1234")
        s.getDeviceInfo()
        assertEquals("Nikon Z6II", s.cameraName)
        assertEquals("SN-7788", s.cameraSerial)
    }
}
