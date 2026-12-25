package dev.nikonmultipull.ptpip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** PTP/IP（小端）帧编解码、事件/队列记录解析、ObjectInfo 的单元测试（纯 JVM） */
class FramesTest {

    @Test fun operationRequestRoundTrip() {
        val bytes = Frames.operationRequest(Ptp.GetPartialObject, 7, listOf(42, 100, 4096))
        val frames = FrameReader().push(bytes)
        assertEquals(1, frames.size)
        assertEquals(PtpIp.OperationRequest, frames[0].type)
        // 长度字段小端
        assertEquals(bytes.size, Buf.readU32(bytes, 0))
        val r = Frames.decodeOperationRequest(frames[0].payload)
        assertEquals(1, r.dataPhase) // 无数据输出阶段：phase=1（open-tether 实测约定）
        assertEquals(Ptp.GetPartialObject, r.opcode)
        assertEquals(7, r.transactionId)
        assertEquals(listOf(42, 100, 4096), r.params)
    }

    @Test fun operationResponseEventAndDataRoundTrip() {
        var frames = FrameReader().push(Frames.operationResponse(Ptp.OK, 9, listOf(1, 2)))
        val r = Frames.decodeOperationResponse(frames[0].payload)
        assertEquals(Ptp.OK, r.responseCode); assertEquals(9, r.transactionId); assertEquals(listOf(1, 2), r.params)

        frames = FrameReader().push(Frames.event(Ptp.ObjectAdded, 3, listOf(0x09218240)))
        assertEquals(PtpIp.Event, frames[0].type)
        // 事件载荷：code u16 LE @0, tx u32 LE @2
        assertEquals(Ptp.ObjectAdded, Buf.readU16(frames[0].payload, 0))
        assertEquals(3, Buf.readU32(frames[0].payload, 2))
        val e = Frames.decodeEvent(frames[0].payload)
        assertEquals(Ptp.ObjectAdded, e.eventCode); assertEquals(3, e.transactionId); assertEquals(listOf(0x09218240), e.params)

        frames = FrameReader().push(Frames.startData(1000, 5))
        assertEquals(5 to 1000, Frames.decodeStartData(frames[0].payload))

        val payload = byteArrayOf(1, 2, 3, 4, 5)
        frames = FrameReader().push(Frames.data(payload, 5))
        val (t, d) = Frames.decodeData(frames[0].payload)
        assertEquals(5, t); assertArrayEquals(payload, d)

        frames = FrameReader().push(Frames.endData(5))
        val (et, ed) = Frames.decodeEndData(frames[0].payload)
        assertEquals(5, et); assertTrue(ed.isEmpty())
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
        // 名称 UTF-16LE，位于 GUID 之后、结尾 0x0000 之前
        val name = String(f.payload, 16, f.payload.size - 16 - 2 - 4, Charsets.UTF_16LE)
        assertEquals("NikonMultiPull", name)
        // 结尾 u32 0x00010000 (LE)
        assertEquals(0x00010000, Buf.readU32(f.payload, f.payload.size - 4))
    }

    @Test fun initCommandAckRoundTrip() {
        val guid = Frames.newGuid(ByteArray(12) { it.toByte() })
        val bytes = Frames.initCommandAck(7, guid, "Z6_3_8026851")
        val f = FrameReader().push(bytes)[0]
        assertEquals(PtpIp.InitCommandAck, f.type)
        val ack = Frames.decodeInitCommandAck(f.payload)
        assertEquals(7, ack.connectionNumber)
        assertArrayEquals(guid, ack.guid)
        assertEquals("Z6_3_8026851", ack.friendlyName)
        assertEquals(0x00010000, ack.version)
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
        val bad = Buf.concat(Buf.u32(4), Buf.u32(PtpIp.Event))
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

    @Test fun nextTransferRecordParsed() {
        val rel = "DCIM/134SH___/DSC_0576.NEF"
        val path = (rel + "\u0000").toByteArray(Charsets.UTF_16LE)
        val rec = Buf.concat(
            byteArrayOf(2), Buf.u32(0x09218240), byteArrayOf((path.size / 2).toByte()), path, Buf.u32(16589312),
            Buf.encodePtpString("20261225T120000"), Buf.encodePtpString("20261225T120000"), Buf.encodePtpString(""),
        )
        val r = parseNextTransferRecord(rec)
        assertNotNull(r)
        assertEquals(2, r!!.flag)
        assertEquals(0x09218240, r.handle)
        assertEquals(rel, r.path)
        assertEquals("DSC_0576.NEF", r.filename)
        assertEquals(16589312L, r.size)
    }

    @Test fun eventListParsed() {
        val buf = Buf.concat(
            Buf.u16(2),
            Buf.u16(0x4002), Buf.u32(0x09218240),
            Buf.u16(0x4006), Buf.u32(0x0000500f),
        )
        val list = parseEventList(buf)
        assertEquals(2, list.size)
        assertEquals(0x4002, list[0].eventCode); assertEquals(0x09218240, list[0].param)
        assertEquals(0x4006, list[1].eventCode); assertEquals(0x0000500f, list[1].param)
        assertNull(parseNextTransferRecord(ByteArray(2)))
    }
}
