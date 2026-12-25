package dev.nikonmultipull.ptpip

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** PTP/IP 帧编解码、事件解析、ObjectInfo 的单元测试（纯 JVM，不依赖 Android） */
class FramesTest {

    @Test fun operationRequestRoundTrip() {
        val bytes = Frames.operationRequest(Ptp.GetObject, 7, listOf(42, -1))
        val frames = FrameReader().push(bytes)
        assertEquals(1, frames.size)
        assertEquals(PtpIp.OperationRequest, frames[0].type)
        val r = Frames.decodeOperationRequest(frames[0].payload)
        assertEquals(0, r.dataPhase)
        assertEquals(Ptp.GetObject, r.opcode)
        assertEquals(7, r.transactionId)
        assertEquals(listOf(42, -1), r.params)
    }

    @Test fun operationResponseEventAndDataRoundTrip() {
        var frames = FrameReader().push(Frames.operationResponse(Ptp.OK, 9, listOf(1, 2)))
        val r = Frames.decodeOperationResponse(frames[0].payload)
        assertEquals(Ptp.OK, r.responseCode); assertEquals(9, r.transactionId); assertEquals(listOf(1, 2), r.params)

        frames = FrameReader().push(Frames.event(Ptp.ObjectAdded, 3, listOf(123)))
        assertEquals(PtpIp.Event, frames[0].type)
        val e = Frames.decodeEvent(frames[0].payload)
        assertEquals(Ptp.ObjectAdded, e.eventCode); assertEquals(3, e.transactionId); assertEquals(listOf(123), e.params)

        frames = FrameReader().push(Frames.startData(1000, 5))
        assertEquals(1000 to 5, Frames.decodeStartData(frames[0].payload))

        val payload = byteArrayOf(1, 2, 3, 4, 5)
        frames = FrameReader().push(Frames.data(payload, 5))
        val (t, d) = Frames.decodeData(frames[0].payload)
        assertEquals(5, t); assertArrayEquals(payload, d)

        frames = FrameReader().push(Frames.endData(5))
        assertEquals(5, Frames.decodeEndData(frames[0].payload))
    }

    @Test fun ptpStringIsUtf16LeWithNul() {
        val enc = Buf.encodePtpString("尼康Z6")
        assertEquals((4 + 1).toByte(), enc[0]) // 4 字符 + NUL
        assertEquals('尼'.code and 0xff, enc[1].toInt() and 0xff); assertEquals(('尼'.code shr 8) and 0xff, enc[2].toInt() and 0xff)
        assertEquals('康'.code and 0xff, enc[3].toInt() and 0xff); assertEquals(('康'.code shr 8) and 0xff, enc[4].toInt() and 0xff)
        val (s, next) = Buf.decodePtpString(enc)
        assertEquals("尼康Z6", s); assertEquals(enc.size, next)
    }

    @Test fun initCommandRoundTrip() {
        val guid = Frames.newGuid(ByteArray(12) { it.toByte() })
        val bytes = Frames.initCommandRequest(guid, "NikonMultiPull")
        val f = FrameReader().push(bytes)[0]
        assertEquals(PtpIp.InitCommandRequest, f.type)
        val g = f.payload.copyOfRange(0, 16)
        assertArrayEquals(guid, g)
        val (name) = Buf.decodePtpString(f.payload, 16)
        assertEquals("NikonMultiPull", name)
    }

    @Test fun frameReaderHandlesPartialAndCoalescedFrames() {
        val a = Frames.initEventAck()
        val b = Frames.initEventRequest(5)
        val reader = FrameReader()
        assertTrue(reader.push(a.copyOfRange(0, 4)).isEmpty())
        val out = reader.push(a.copyOfRange(4, a.size) + b + byteArrayOf(0, 0, 1))
        assertEquals(2, out.size)
        assertEquals(PtpIp.InitEventAck, out[0].type)
        assertEquals(5, Buf.readU32(out[1].payload, 0))
    }

    @Test fun invalidFrameLengthRejected() {
        val bad = Buf.u32(4) + Buf.u32(PtpIp.Event)
        try { FrameReader().push(bad); fail("应抛出异常") } catch (e: PtpException) {
            assertEquals(PtpErrorCode.PROTOCOL_ERROR, e.code)
        }
    }

    @Test fun unknownEventIsReturnedNotDropped() {
        val e = Frames.decodeEvent(FrameReader().push(Frames.event(0xbeef, 2))[0].payload)
        assertEquals(0xbeef, e.eventCode)
        assertTrue(e.params.isEmpty())
    }

    @Test fun objectInfoOffsets() {
        val info = ObjectInfo(0x10001, 0x3801, 5555, 4000, 3000, 0, "DSC_1234.JPG")
        val bytes = encodeObjectInfo(info)
        val p = parseObjectInfo(bytes)
        assertEquals(5555, p.size)
        assertEquals("DSC_1234.JPG", p.filename)
        assertEquals(4000, p.imageWidth)
        assertEquals(3000, p.imageHeight)
        assertEquals(0x3801, p.objectFormat)
    }

    @Test fun guidHasNmpPrefix() {
        val g = Frames.newGuid(ByteArray(12))
        assertArrayEquals(byteArrayOf(0x4e, 0x4d, 0x50, 0x01), g.copyOfRange(0, 4))
        assertEquals(16, g.size)
    }
}
