package dev.nikonmultipull.ptpip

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 集成测试：FakePtpCamera（小端 + 0x952B/0x935A 配对 + 0x9010/0x101B 队列下载）+ PtpIpSession。
 * 对应真机（Z6III）实测协议。
 */
class SessionIntegrationTest {
    private val cams = mutableListOf<FakePtpCamera>()
    private val sessions = mutableListOf<PtpIpSession>()

    private fun newCam(pairingMode: Boolean = true): FakePtpCamera =
        FakePtpCamera().also { it.pairingMode = pairingMode; cams += it; it.start() }

    private fun newSession(cam: FakePtpCamera): PtpIpSession =
        PtpIpSession("127.0.0.1", cam.port, Dispatchers.IO).also { sessions += it }

    private suspend fun waitUntil(timeoutMs: Long = 6000, cond: suspend () -> Boolean) {
        withTimeout(timeoutMs) { while (!cond()) delay(20) }
    }

    @After fun tearDown() = runBlocking {
        sessions.forEach { runCatching { it.close() } }
        sessions.clear()
        cams.forEach { it.stop() }
        cams.clear()
    }

    @Test fun pairThenConnectWithSavedGuid() = runBlocking {
        val cam = newCam()
        val s = newSession(cam)
        val guid = PtpIpSession.randomGuidHex()
        assertEquals(guid, s.pair(guid))
        assertTrue("相机应记住配对 GUID", cam.pairedGuids.contains(guid))
        assertTrue(cam.stats.initRequests.get() >= 1)

        val s2 = newSession(cam)
        assertEquals(guid, s2.connect(guid))
        assertEquals(SessionState.READY, s2.state.value)
        assertEquals(cam.name, s2.cameraName)
    }

    @Test fun unknownGuidWithoutPairingModeRequiresPairing() = runBlocking {
        val cam = newCam(pairingMode = false)
        val s = newSession(cam)
        try {
            s.connect("ab".repeat(16))
            fail("应失败")
        } catch (e: PtpException) {
            assertEquals(PtpErrorCode.PAIRING_REQUIRED, e.code)
        }
    }

    @Test fun connectionRefusedIsClassified() = runBlocking {
        val s = PtpIpSession("127.0.0.1", 1, Dispatchers.IO).also { sessions += it }
        try {
            s.connect("00".repeat(16))
            fail("应失败")
        } catch (e: PtpException) {
            assertEquals(PtpErrorCode.CONNECT_FAILED, e.code)
        }
    }

    @Test fun nonQueuedObjectIsAccessDenied() = runBlocking {
        val cam = newCam()
        val guid = PtpIpSession.randomGuidHex()
        cam.pairedGuids.add(guid)
        val s = newSession(cam)
        s.connect(guid)
        val h = cam.addObject("locked.jpg", 4096, queued = false)
        assertNull("未解锁对象应不可读（0x200F）", s.getObjectInfo(h))
        try {
            s.getPartialObject(h, 0, 1024)
            fail("应抛 PTP_ERROR")
        } catch (e: PtpException) {
            assertEquals(PtpErrorCode.PTP_ERROR, e.code)
        }
    }

    @Test fun objectAddedThenNextTransferAndPartialDownload() = runBlocking {
        val cam = newCam()
        val guid = PtpIpSession.randomGuidHex()
        cam.pairedGuids.add(guid)
        val s = newSession(cam)
        val events = CopyOnWriteArrayList<Frames.EventPacket>()
        val job = launch(Dispatchers.IO) { s.events.collect { events += it } }
        s.connect(guid)
        val h = cam.addObject("DSC_0001.NEF", 2 * 1024 * 1024 + 123)
        cam.emitObjectAdded(h, 20)
        waitUntil(3000) { events.any { it.eventCode == Ptp.ObjectAdded && it.params.firstOrNull() == h } }
        val rec = s.nextTransfer(timeoutMs = 4000)
        assertNotNull(rec)
        assertEquals(h, rec!!.handle)
        assertEquals("DSC_0001.NEF", rec.filename)
        assertEquals(2 * 1024 * 1024 + 123, rec.size.toInt())
        assertEquals("DCIM/100NMP/DSC_0001.NEF", rec.path)

        val info = s.getObjectInfo(h)
        assertNotNull(info)
        assertEquals("DSC_0001.NEF", info!!.filename)
        assertEquals(rec.size.toInt(), info.size)

        var off = 0
        val out = java.io.ByteArrayOutputStream()
        while (off < rec.size) {
            val want = minOf(512 * 1024, (rec.size - off).toInt())
            val chunk = s.getPartialObject(h, off, want)
            assertTrue(chunk.isNotEmpty())
            out.write(chunk)
            off += chunk.size
        }
        assertArrayEquals(cam.contentOf(h), out.toByteArray())
        job.cancel()
    }

    @Test fun objectNotReadyThenAvailable() = runBlocking {
        val cam = newCam()
        val guid = PtpIpSession.randomGuidHex()
        cam.pairedGuids.add(guid)
        val s = newSession(cam)
        s.connect(guid)
        val h = cam.addObject("slow.jpg", 32 * 1024, readyAfterMs = 350)
        val rec = s.nextTransfer(timeoutMs = 3000)
        assertEquals(h, rec!!.handle)
        assertNull("未就绪应为 null", s.getObjectInfo(h))
        waitUntil(2000) { s.getObjectInfo(h) != null }
        assertEquals("slow.jpg", s.getObjectInfo(h)!!.filename)
    }

    @Test fun interruptedDownloadThenRequeueResume() = runBlocking {
        val cam = newCam()
        val guid = PtpIpSession.randomGuidHex()
        cam.pairedGuids.add(guid)
        val s1 = newSession(cam)
        s1.connect(guid)
        val h = cam.addObject("big.jpg", 2 * 1024 * 1024)
        val original = cam.contentOf(h)
        val rec = s1.nextTransfer(timeoutMs = 3000)!!
        assertEquals(h, rec.handle)
        cam.failDownloadAfterBytes = 700 * 1024
        // 第一次下载到 700KB 处被相机断开
        val part = java.io.ByteArrayOutputStream()
        var broken = false
        try {
            var off = 0
            while (off < original.size) {
                val want = minOf(512 * 1024, original.size - off)
                val chunk = s1.getPartialObject(h, off, want)
                part.write(chunk)
                off += chunk.size
                if (off >= 700 * 1024 && off < original.size) {
                    try {
                        s1.getPartialObject(h, off, minOf(512 * 1024, original.size - off))
                        fail("应因连接断开而失败")
                    } catch (e: PtpException) {
                        assertEquals(PtpErrorCode.SESSION_DISCONNECTED, e.code)
                        broken = true
                    }
                    break
                }
            }
        } finally {
            runCatching { s1.close() }
        }
        assertTrue("应发生下载中断", broken)
        val partSize = part.size()
        assertTrue(partSize in 700 * 1024 until original.size)

        // 相机恢复：重连 → 队列重新给出 handle（测试用相机把未下完的队首对象放回队列）→ 按偏移续传
        cam.failDownloadAfterBytes = null
        val s2 = newSession(cam)
        s2.connect(guid)
        val rec2 = s2.nextTransfer(timeoutMs = 3000)
        assertNotNull("重连后应重新取到未完成对象", rec2)
        var off = partSize
        val out = java.io.ByteArrayOutputStream()
        out.write(part.toByteArray())
        while (off < original.size) {
            val want = minOf(512 * 1024, original.size - off)
            val chunk = s2.getPartialObject(h, off, want)
            out.write(chunk)
            off += chunk.size
        }
        assertArrayEquals(original, out.toByteArray())
    }

    @Test fun threeCamerasDownloadConcurrently() = runBlocking {
        val camList = (1..3).map { newCam() }
        val guidList = camList.map { PtpIpSession.randomGuidHex().also { g -> it.pairedGuids.add(g) } }
        val ss = camList.map { newSession(it) }
        guidList.forEachIndexed { i, g -> ss[i].connect(g) }
        val handles = camList.mapIndexed { i, cam ->
            cam.addObject("DSC_100$i.JPG", 96 * 1024 + i * 7).also { cam.emitObjectAdded(it, 20) }
        }
        val workScope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO)
        val results = (0..2).map { i ->
            workScope.async {
                val rec = ss[i].nextTransfer(timeoutMs = 4000) ?: error("no record cam $i")
                assertEquals(handles[i], rec.handle)
                waitUntil(2000) { ss[i].getObjectInfo(handles[i]) != null }
                var off = 0
                val out = java.io.ByteArrayOutputStream()
                while (off < rec.size) {
                    val chunk = ss[i].getPartialObject(handles[i], off, minOf(64 * 1024, (rec.size - off).toInt()))
                    out.write(chunk)
                    off += chunk.size
                }
                out.toByteArray()
            }
        }.map { it.await() }
        results.forEachIndexed { i, bytes -> assertArrayEquals(camList[i].contentOf(handles[i]), bytes) }
    }

    @Test fun oneCameraDropDoesNotAffectOthers() = runBlocking {
        val a = newCam()
        val b = newCam()
        val ga = PtpIpSession.randomGuidHex(); a.pairedGuids.add(ga)
        val gb = PtpIpSession.randomGuidHex(); b.pairedGuids.add(gb)
        val sa = newSession(a)
        val sb = newSession(b)
        sa.connect(ga); sb.connect(gb)
        val dropped = kotlinx.coroutines.CompletableDeferred<Unit>()
        val watcher = launch(Dispatchers.IO) { sa.state.collect { if (it == SessionState.DISCONNECTED) dropped.complete(Unit) } }
        a.dropConnections()
        withTimeout(3000) { dropped.await() }
        val h = b.addObject("ok.jpg", 20 * 1024)
        val rec = sb.nextTransfer(timeoutMs = 3000)
        assertEquals(h, rec!!.handle)
        assertEquals("ok.jpg", sb.getObjectInfo(h)!!.filename)
        watcher.cancel()
    }

    @Test fun duplicateObjectAddedQueueDeliveredOnce() = runBlocking {
        val cam = newCam()
        cam.nextTransferTimeoutMs = 300
        val guid = PtpIpSession.randomGuidHex()
        cam.pairedGuids.add(guid)
        val s = newSession(cam)
        val events = CopyOnWriteArrayList<Frames.EventPacket>()
        val job = launch(Dispatchers.IO) { s.events.collect { events += it } }
        s.connect(guid)
        val h = cam.addObject("dup.jpg", 16 * 1024)
        cam.emitObjectAdded(h); cam.emitObjectAdded(h); cam.emitObjectAdded(h)
        waitUntil(2000) { events.any { it.eventCode == Ptp.ObjectAdded && it.params.firstOrNull() == h } }
        val first = s.nextTransfer(timeoutMs = 2000)
        assertEquals(h, first!!.handle)
        val second = s.nextTransfer(timeoutMs = 1500)
        assertNull("同一对象只应被 0x9010 交出一次", second)
        assertEquals(2, cam.stats.nextTransfers.get())
        job.cancel()
    }

    @Test fun unknownEventCodeDoesNotBreakSession() = runBlocking {
        val cam = newCam()
        val guid = PtpIpSession.randomGuidHex()
        cam.pairedGuids.add(guid)
        val s = newSession(cam)
        val events = CopyOnWriteArrayList<Frames.EventPacket>()
        val job = launch(Dispatchers.IO) { s.events.collect { events += it } }
        s.connect(guid)
        cam.emitEvent(0xbeef, listOf(1, 2), 20)
        waitUntil(2000) { events.any { it.eventCode == 0xbeef } }
        val h = cam.addObject("after.jpg", 8 * 1024)
        val rec = s.nextTransfer(timeoutMs = 3000)
        assertEquals(h, rec!!.handle)
        job.cancel()
    }

    @Test fun pollEventsReturnsEventList() = runBlocking {
        val cam = newCam()
        val guid = PtpIpSession.randomGuidHex()
        cam.pairedGuids.add(guid)
        val s = newSession(cam)
        s.connect(guid)
        val h = cam.addObject("p.jpg", 4096)
        cam.emitObjectAdded(h, 0)
        delay(50)
        val list = s.pollEvents()
        assertTrue(list.any { it.eventCode == Ptp.ObjectAdded && it.param == h })
    }
}
