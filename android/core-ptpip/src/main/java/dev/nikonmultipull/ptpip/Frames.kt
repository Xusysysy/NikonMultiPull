package dev.nikonmultipull.ptpip

/**
 * Nikon PTP/IP 帧编解码（小端 little-endian）。
 *
 * 实测结论（Z6III "连接到计算机" 模式）：
 *  - 帧头 length(u32 LE) + type(u32 LE)；opcode 为 u16 LE，transactionId 为 u32 LE。
 *  - InitCommandRequest = GUID(16) + 名称(UTF-16LE, 0x0000 结尾) + u32(0x00010000)。
 *  - InitCommandAck = connId(u32) + 相机 GUID(16) + 相机名(UTF-16LE, NUL 结尾) + u32 版本。
 *  - 事件载荷 = code(u16 LE) + tx(u32 LE) + params(u32 LE...)。
 *  - StartData = tx(u32) + total(u32) + u32(0)（12 字节）；Data/EndData = tx(u32) + 数据。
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
    const val ProbeRequest = 0x0000000d
    const val ProbeResponse = 0x0000000e
}

object Ptp {
    const val GetDeviceInfo = 0x1001
    const val OpenSession = 0x1002
    const val CloseSession = 0x1003
    const val GetStorageIDs = 0x1004
    const val GetObjectHandles = 0x1007
    const val GetObjectInfo = 0x1008
    const val GetObject = 0x1009
    const val GetPartialObject = 0x101b

    // 尼康厂商操作码（实测）
    const val NextTransfer = 0x9010
    const val GetEvent = 0x90c7
    const val PairRequest = 0x952b
    const val PairConfirm = 0x935a

    const val OK = 0x2001
    const val GeneralError = 0x2002
    const val SessionNotOpen = 0x2003
    const val InvalidTransactionId = 0x2004
    const val OperationNotSupported = 0x2005
    const val ParameterNotSupported = 0x2006
    const val IncompleteTransfer = 0x2007
    const val InvalidStorageId = 0x2008
    const val InvalidObjectHandle = 0x2009
    const val DeviceBusy = 0x2019
    const val AccessDenied = 0x200f

    const val ObjectAdded = 0x4002
    const val ObjectRemoved = 0x4003
    const val StoreAdded = 0x4004
    const val StoreRemoved = 0x4005
    const val DevicePropChanged = 0x4006
    const val DeviceInfoChanged = 0x4008
    const val CaptureComplete = 0x400d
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

class Frame(val type: Int, val payload: ByteArray)

/** 帧读取器：累积字节流并切出完整帧（小端） */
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
            out += Frame(type, buf.copyOfRange(pos + 8, pos + len))
            pos += len
        }
        buf = if (pos == 0) buf else buf.copyOfRange(pos, buf.size)
        return out
    }
}

/** 小端读写与 PTP 字符串 */
object Buf {
    fun readU16(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)
    fun readU32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or ((b[off + 3].toInt() and 0xff) shl 24)

    fun readU64(b: ByteArray, off: Int): Long =
        (readU32(b, off).toLong() and 0xffffffffL) or (readU32(b, off + 4).toLong() shl 32)

    fun u16(v: Int): ByteArray = byteArrayOf((v and 0xff).toByte(), (v shr 8 and 0xff).toByte())
    fun u32(v: Int): ByteArray = byteArrayOf((v and 0xff).toByte(), (v shr 8 and 0xff).toByte(), (v shr 16 and 0xff).toByte(), (v shr 24 and 0xff).toByte())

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
            val c = readU16(b, off)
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

/** 帧编码（小端） */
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

    /** InitCommandRequest：GUID(16) + UTF-16LE 名称 + NUL + u32 0x00010000 */
    fun initCommandRequest(guid: ByteArray, friendlyName: String): ByteArray {
        require(guid.size == 16) { "GUID 必须 16 字节" }
        val name = Buf.concat(friendlyName.toByteArray(Charsets.UTF_16LE), byteArrayOf(0, 0))
        return wrap(PtpIp.InitCommandRequest, Buf.concat(guid, name, Buf.u32(0x00010000)))
    }

    fun initCommandAck(connectionNumber: Int, guid: ByteArray, friendlyName: String): ByteArray {
        val name = Buf.concat(friendlyName.toByteArray(Charsets.UTF_16LE), byteArrayOf(0, 0))
        return wrap(PtpIp.InitCommandAck, Buf.concat(Buf.u32(connectionNumber), guid, name, Buf.u32(0x00010000)))
    }

    data class InitCommandAck(val connectionNumber: Int, val guid: ByteArray, val friendlyName: String, val version: Int)

    fun decodeInitCommandAck(payload: ByteArray): InitCommandAck {
        val conn = Buf.readU32(payload, 0)
        val guid = payload.copyOfRange(4, 20)
        val nameEnd = payload.size - 4
        var end = 20
        while (end + 1 < nameEnd && !(payload[end].toInt() == 0 && payload[end + 1].toInt() == 0)) end += 2
        val name = if (end > 20) String(payload, 20, end - 20, Charsets.UTF_16LE) else ""
        val version = if (payload.size >= 4) Buf.readU32(payload, payload.size - 4) else 0
        return InitCommandAck(conn, guid, name, version)
    }

    fun initEventRequest(connectionNumber: Int): ByteArray = wrap(PtpIp.InitEventRequest, Buf.u32(connectionNumber))
    fun initEventAck(): ByteArray = wrap(PtpIp.InitEventAck, ByteArray(0))
    fun initFail(reason: Int): ByteArray = wrap(PtpIp.InitFail, Buf.u32(reason))
    fun decodeInitFail(payload: ByteArray): Int = if (payload.size >= 4) Buf.readU32(payload, 0) else 0
    fun probeRequest(): ByteArray = wrap(PtpIp.ProbeRequest, ByteArray(0))
    fun probeResponse(): ByteArray = wrap(PtpIp.ProbeResponse, ByteArray(0))

    fun operationRequest(opcode: Int, transactionId: Int, params: List<Int> = emptyList(), dataPhase: Boolean = false): ByteArray {
        var payload = Buf.concat(Buf.u32(if (dataPhase) 2 else 1), Buf.u16(opcode), Buf.u32(transactionId))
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

    /** Event：code(u16) + tx(u32) + params(u32...) */
    fun event(eventCode: Int, transactionId: Int, params: List<Int> = emptyList()): ByteArray {
        var payload = Buf.concat(Buf.u16(eventCode), Buf.u32(transactionId))
        for (p in params) payload = Buf.concat(payload, Buf.u32(p))
        return wrap(PtpIp.Event, payload)
    }

    data class EventPacket(val eventCode: Int, val transactionId: Int, val params: List<Int>)

    fun decodeEvent(payload: ByteArray): EventPacket {
        val code = Buf.readU16(payload, 0)
        val tx = Buf.readU32(payload, 2)
        val params = ArrayList<Int>()
        var off = 6
        while (off + 4 <= payload.size) { params += Buf.readU32(payload, off); off += 4 }
        return EventPacket(code, tx, params)
    }

    /** StartData（相机→电脑）：tx(u32) + total(u32) + u32(0) */
    fun startData(totalLength: Int, transactionId: Int): ByteArray =
        wrap(PtpIp.StartData, Buf.concat(Buf.u32(transactionId), Buf.u32(totalLength), Buf.u32(0)))

    fun decodeStartData(payload: ByteArray): Pair<Int, Int> =
        if (payload.size >= 12) (Buf.readU32(payload, 0) to Buf.readU32(payload, 4))
        else (Buf.readU32(payload, 0) to Buf.readU32(payload, 4))

    fun data(data: ByteArray, transactionId: Int): ByteArray = wrap(PtpIp.Data, Buf.concat(Buf.u32(transactionId), data))
    fun decodeData(payload: ByteArray): Pair<Int, ByteArray> = Buf.readU32(payload, 0) to payload.copyOfRange(4, payload.size)
    fun endData(transactionId: Int): ByteArray = wrap(PtpIp.EndData, Buf.u32(transactionId))
    fun decodeEndData(payload: ByteArray): Pair<Int, ByteArray> = Buf.readU32(payload, 0) to payload.copyOfRange(4, payload.size)
    fun cancel(transactionId: Int): ByteArray = wrap(PtpIp.Cancel, Buf.u32(transactionId))
}

/** ObjectInfo（小端字段） */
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
    Buf.encodePtpString(info.filename), Buf.encodePtpString("20261225T120000"),
    Buf.encodePtpString("20261225T120000"), Buf.encodePtpString(""),
)

/**
 * 0x9010 NEXT_TRANSFER 记录：
 *  u8 flag | u32 handle | u8 pathLen | path（UTF-16LE, pathLen 字符含 NUL）| u32 size | PTP 日期串...
 */
data class NextTransferRecord(val flag: Int, val handle: Int, val path: String, val filename: String, val size: Long)

fun parseNextTransferRecord(d: ByteArray): NextTransferRecord? {
    if (d.size < 10) return null
    val flag = d[0].toInt() and 0xff
    val handle = Buf.readU32(d, 1)
    val pathLen = d[5].toInt() and 0xff
    val pathEnd = 6 + pathLen * 2
    if (pathEnd + 4 > d.size) return null
    val path = String(d, 6, pathLen * 2, Charsets.UTF_16LE).trimEnd('\u0000')
    val size = Buf.readU32(d, pathEnd).toLong() and 0xffffffffL
    var next = pathEnd + 4
    runCatching { next = Buf.decodePtpString(d, next).second }
    val name = path.substringAfterLast('/').ifEmpty { path }
    return NextTransferRecord(flag, handle, path, name, size)
}

/** 0x90C7 GetEvent 数据：u16 count + count × { u16 code, u32 param } */
data class EventItem(val eventCode: Int, val param: Int)

fun parseEventList(d: ByteArray): List<EventItem> {
    val out = ArrayList<EventItem>()
    if (d.size < 2) return out
    val count = Buf.readU16(d, 0)
    for (i in 0 until count) {
        val o = 2 + i * 6
        if (o + 6 > d.size) break
        out += EventItem(Buf.readU16(d, o), Buf.readU32(d, o + 2))
    }
    return out
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
