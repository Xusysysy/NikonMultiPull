package dev.nikonmultipull.ptpip

/**
 * PTP/IP 帧编解码（CIPA PTP-IP 1.0）与 PTP 常量。
 * 所有整数大端；PTP 字符串为 1 字节字符数（含 NUL）+ UTF-16LE 字符 + 0x0000。
 */
object PtpIp {
    const val InitCommandRequest = 0x00000001
    const val InitCommandAck = 0x00000002
    const val InitEventRequest = 0x00000003
    const val InitEventAck = 0x00000004
    const val InitFail = 0x00000005
    const val OperationRequest = 0x00000006
    const val OperationResponse = 0x00000007
    const val Event = 0x00000008
    const val StartData = 0x00000009
    const val Data = 0x0000000a
    const val Cancel = 0x0000000b
    const val EndData = 0x0000000c
}

/** 标准 PTP 操作码/响应码/事件码（仅用已公开部分） */
object Ptp {
    const val GetDeviceInfo = 0x1001
    const val OpenSession = 0x1002
    const val CloseSession = 0x1003
    const val GetStorageIDs = 0x1004
    const val GetObjectHandles = 0x1007
    const val GetObjectInfo = 0x1008
    const val GetObject = 0x1009
    const val GetThumb = 0x100a

    const val OK = 0x2001
    const val GeneralError = 0x2002
    const val SessionNotOpen = 0x2003
    const val InvalidTransactionId = 0x2004
    const val OperationNotSupported = 0x2005
    const val InvalidObjectHandle = 0x2009

    const val ObjectAdded = 0x4002
    const val ObjectRemoved = 0x4006
    const val StoreAdded = 0x400d

    /** Nikon GetEvent 轮询操作码 */
    const val NikonGetEvent = 0x90c7
    const val ObjectAddedEx = 0xc001
}

/** 错误分类（统一到 UI/日志/重试策略） */
enum class PtpErrorCode {
    CONNECT_FAILED,
    CONNECT_TIMEOUT,
    INIT_TIMEOUT,
    INIT_REJECTED,
    PAIRING_REQUIRED,
    PAIRING_FAILED,
    SESSION_OPEN_FAILED,
    SESSION_DISCONNECTED,
    EVENT_TIMEOUT,
    OPERATION_TIMEOUT,
    OBJECT_NOT_READY,
    DOWNLOAD_INTERRUPTED,
    STORAGE_FAILED,
    PTP_ERROR,
    PROTOCOL_ERROR,
    UNKNOWN,
}

class PtpException(val code: PtpErrorCode, message: String, cause: Throwable? = null) : Exception(message, cause)

/** 帧读取器：累积字节流并切出完整帧 */
class FrameReader {
    private var buf = ByteArray(0)

    fun push(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<Frame> {
        if (length <= 0) return emptyList()
        val next = ByteArray(buf.size + length)
        System.arraycopy(buf, 0, next, 0, buf.size)
        System.arraycopy(chunk, offset, next, buf.size, length)
        buf = next
        val out = ArrayList<Frame>(2)
        var pos = 0
        while (buf.size - pos >= 8) {
            val len = Buf.readU32(buf, pos)
            if (len < 8) throw PtpException(PtpErrorCode.PROTOCOL_ERROR, "非法包长度 $len")
            if (len > 64 * 1024 * 1024) throw PtpException(PtpErrorCode.PROTOCOL_ERROR, "包长度过大 $len")
            if (buf.size - pos < len) break
            val type = Buf.readU32(buf, pos + 4)
            val payload = buf.copyOfRange(pos + 8, pos + len)
            out += Frame(type, payload)
            pos += len
        }
        buf = if (pos == 0) buf else buf.copyOfRange(pos, buf.size)
        return out
    }
}

class Frame(val type: Int, val payload: ByteArray)

/** 小工具：大端/小端读写与 PTP 字符串 */
object Buf {
    fun readU16(b: ByteArray, off: Int): Int = ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)
    fun readU32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xff) shl 24) or ((b[off + 1].toInt() and 0xff) shl 16) or
            ((b[off + 2].toInt() and 0xff) shl 8) or (b[off + 3].toInt() and 0xff)

    fun readU16Le(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    fun u16(v: Int): ByteArray = byteArrayOf((v shr 8 and 0xff).toByte(), (v and 0xff).toByte())
    fun u32(v: Int): ByteArray = byteArrayOf((v ushr 24 and 0xff).toByte(), (v ushr 16 and 0xff).toByte(), (v ushr 8 and 0xff).toByte(), (v and 0xff).toByte())

    /** PTP 字符串：1 字节字符数（含结尾 NUL）+ UTF-16LE 字符 + 0x0000 */
    fun encodePtpString(s: String, withNul: Boolean = true): ByteArray {
        val chars = s.toCharArray()
        val count = chars.size + if (withNul) 1 else 0
        val out = ByteArray(1 + count * 2)
        out[0] = count.toByte()
        var off = 1
        for (c in chars) {
            out[off] = (c.code and 0xff).toByte()
            out[off + 1] = (c.code shr 8 and 0xff).toByte()
            off += 2
        }
        return out
    }

    /** 读取 PTP 字符串，返回 (value, nextOffset) */
    fun decodePtpString(b: ByteArray, offset: Int = 0): Pair<String, Int> {
        if (offset >= b.size) return "" to offset
        val count = b[offset].toInt() and 0xff
        if (count == 0) return "" to offset + 1
        val sb = StringBuilder()
        var off = offset + 1
        for (i in 0 until count) {
            if (off + 2 > b.size) break
            val c = readU16Le(b, off)
            off += 2
            if (c != 0) sb.append(c.toChar())
        }
        return sb.toString() to off
    }

    fun concat(vararg parts: ByteArray): ByteArray {
        var n = 0
        for (p in parts) n += p.size
        val out = ByteArray(n)
        var o = 0
        for (p in parts) { System.arraycopy(p, 0, out, o, p.size); o += p.size }
        return out
    }
}

/** 帧编码 */
object Frames {
    private fun wrap(type: Int, payload: ByteArray): ByteArray =
        Buf.concat(Buf.u32(payload.size + 8), Buf.u32(type), payload)

    /** 生成 16 字节 GUID：前缀 "NMP\1" + 12 字节随机（持久化后重复使用） */
    fun newGuid(random: ByteArray): ByteArray {
        require(random.size >= 12) { "random 需要 12 字节" }
        val g = ByteArray(16)
        g[0] = 0x4e; g[1] = 0x4d; g[2] = 0x50; g[3] = 0x01
        System.arraycopy(random, 0, g, 4, 12)
        return g
    }

    fun initCommandRequest(guid: ByteArray, friendlyName: String, major: Int = 1, minor: Int = 0): ByteArray {
        require(guid.size == 16) { "GUID 必须 16 字节" }
        return wrap(PtpIp.InitCommandRequest, Buf.concat(guid, Buf.encodePtpString(friendlyName), Buf.u32(major), Buf.u32(minor)))
    }

    fun initCommandAck(connectionNumber: Int, guid: ByteArray, friendlyName: String): ByteArray =
        wrap(PtpIp.InitCommandAck, Buf.concat(Buf.u32(connectionNumber), guid, Buf.encodePtpString(friendlyName)))

    data class InitCommandAck(val connectionNumber: Int, val guid: ByteArray, val friendlyName: String)
    fun decodeInitCommandAck(payload: ByteArray): InitCommandAck {
        val conn = Buf.readU32(payload, 0)
        val guid = payload.copyOfRange(4, 20)
        val (name) = Buf.decodePtpString(payload, 20)
        return InitCommandAck(conn, guid, name)
    }

    fun initEventRequest(connectionNumber: Int): ByteArray = wrap(PtpIp.InitEventRequest, Buf.u32(connectionNumber))
    fun initEventAck(): ByteArray = wrap(PtpIp.InitEventAck, ByteArray(0))
    fun initFail(reason: Int): ByteArray = wrap(PtpIp.InitFail, Buf.u32(reason))
    fun decodeInitFail(payload: ByteArray): Int = if (payload.size >= 4) Buf.readU32(payload, 0) else 0

    fun operationRequest(opcode: Int, transactionId: Int, params: List<Int> = emptyList(), dataPhase: Boolean = false): ByteArray {
        var payload = Buf.concat(Buf.u32(if (dataPhase) 1 else 0), Buf.u16(opcode), Buf.u32(transactionId))
        for (p in params) payload = Buf.concat(payload, Buf.u32(p))
        return wrap(PtpIp.OperationRequest, payload)
    }

    data class OperationRequest(val dataPhase: Int, val opcode: Int, val transactionId: Int, val params: List<Int>)
    fun decodeOperationRequest(payload: ByteArray): OperationRequest {
        val dp = Buf.readU32(payload, 0)
        val op = Buf.readU16(payload, 4)
        val tx = Buf.readU32(payload, 6)
        val params = ArrayList<Int>()
        var off = 10
        while (off + 4 <= payload.size) { params += Buf.readU32(payload, off); off += 4 }
        return OperationRequest(dp, op, tx, params)
    }

    fun operationResponse(responseCode: Int, transactionId: Int, params: List<Int> = emptyList()): ByteArray {
        var payload = Buf.concat(Buf.u16(responseCode), Buf.u32(transactionId))
        for (p in params) payload = Buf.concat(payload, Buf.u32(p))
        return wrap(PtpIp.OperationResponse, payload)
    }

    data class OperationResponse(val responseCode: Int, val transactionId: Int, val params: List<Int>)
    fun decodeOperationResponse(payload: ByteArray): OperationResponse {
        val code = Buf.readU16(payload, 0)
        val tx = Buf.readU32(payload, 2)
        val params = ArrayList<Int>()
        var off = 6
        while (off + 4 <= payload.size) { params += Buf.readU32(payload, off); off += 4 }
        return OperationResponse(code, tx, params)
    }

    fun event(eventCode: Int, transactionId: Int, params: List<Int> = emptyList()): ByteArray {
        var payload = Buf.concat(Buf.u32(eventCode), Buf.u32(transactionId))
        for (p in params) payload = Buf.concat(payload, Buf.u32(p))
        return wrap(PtpIp.Event, payload)
    }

    data class EventPacket(val eventCode: Int, val transactionId: Int, val params: List<Int>)
    /** 事件解析：未知事件码照常返回，由调用方降级为日志 */
    fun decodeEvent(payload: ByteArray): EventPacket {
        val code = Buf.readU32(payload, 0)
        val tx = Buf.readU32(payload, 4)
        val params = ArrayList<Int>()
        var off = 8
        while (off + 4 <= payload.size) { params += Buf.readU32(payload, off); off += 4 }
        return EventPacket(code, tx, params)
    }

    fun startData(totalLength: Int, transactionId: Int): ByteArray =
        wrap(PtpIp.StartData, Buf.concat(Buf.u32(totalLength), Buf.u32(transactionId)))
    fun decodeStartData(payload: ByteArray): Pair<Int, Int> = Buf.readU32(payload, 0) to Buf.readU32(payload, 4)

    fun data(data: ByteArray, transactionId: Int): ByteArray = wrap(PtpIp.Data, Buf.concat(Buf.u32(transactionId), data))
    fun decodeData(payload: ByteArray): Pair<Int, ByteArray> = Buf.readU32(payload, 0) to payload.copyOfRange(4, payload.size)

    fun endData(transactionId: Int): ByteArray = wrap(PtpIp.EndData, Buf.u32(transactionId))
    fun decodeEndData(payload: ByteArray): Int = Buf.readU32(payload, 0)
    fun cancel(transactionId: Int): ByteArray = wrap(PtpIp.Cancel, Buf.u32(transactionId))
}

/** ObjectInfo（CIPA PTP 1.1 表） */
data class ObjectInfo(
    val storageId: Int,
    val objectFormat: Int,
    val size: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val parentObject: Int,
    val filename: String,
)

fun parseObjectInfo(b: ByteArray): ObjectInfo {
    if (b.size < 54) throw PtpException(PtpErrorCode.PROTOCOL_ERROR, "ObjectInfo 长度不足 ${b.size}")
    val (name) = Buf.decodePtpString(b, 52)
    return ObjectInfo(
        storageId = Buf.readU32(b, 0),
        objectFormat = Buf.readU16(b, 4),
        size = Buf.readU32(b, 8),
        imageWidth = Buf.readU32(b, 26),
        imageHeight = Buf.readU32(b, 30),
        parentObject = Buf.readU32(b, 38),
        filename = name,
    )
}

fun encodeObjectInfo(info: ObjectInfo): ByteArray = Buf.concat(
    Buf.u32(info.storageId), Buf.u16(info.objectFormat), Buf.u16(0), Buf.u32(info.size),
    Buf.u16(0), Buf.u32(0), Buf.u32(0), Buf.u32(0),
    Buf.u32(info.imageWidth), Buf.u32(info.imageHeight), Buf.u32(24),
    Buf.u32(0), Buf.u16(0), Buf.u32(0), Buf.u32(0),
    Buf.encodePtpString(info.filename), Buf.encodePtpString("20250101T000000"),
    Buf.encodePtpString("20250101T000000"), Buf.encodePtpString(""),
)

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
