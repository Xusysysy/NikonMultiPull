package dev.nikonmultipull.ptpip

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

enum class SessionState { DISCONNECTED, CONNECTING, INIT, PAIRING, OPENING_SESSION, READY }

/**
 * 一台相机的 PTP/IP 会话（命令通道 + 事件通道，原始 TCP Socket）。
 *
 * 线程模型：
 *  - 命令通道：调用方通过 operation() 串行发送（cmdMutex），独立读循环按 transactionId 匹配响应；
 *  - 事件通道：独立读循环，Event 帧通过 SharedFlow 发出；
 *  - 所有 socket 的建立/读写都在 ioDispatcher 上。
 *
 * 握手（尼康式配对，见 README 协议假设）：
 *  1. 有已保存 GUID：InitCommandRequest(guid, friendlyName) → InitCommandAck → 直接 OpenSession
 *  2. 无 GUID 或 GUID 被拒：InitCommandRequest(新 GUID, "pin:<PIN>") → Ack → 持久化该 GUID
 *  3. InitFail(0x2005) = 需要配对；InitFail(0x200F) = PIN 错误
 */
class PtpIpSession(
    private val host: String,
    private val port: Int = 15740,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val friendlyName: String = "NikonMultiPull",
    private val connectTimeoutMs: Int = 5000,
    private val operationTimeoutMs: Int = 8000,
    private val log: (String) -> Unit = {},
) {
    private val scope = kotlinx.coroutines.CoroutineScope(ioDispatcher)
    @Volatile private var cmdSocket: Socket? = null
    @Volatile private var evtSocket: Socket? = null
    @Volatile private var cmdInput: BufferedInputStream? = null
    @Volatile private var evtInput: BufferedInputStream? = null
    @Volatile private var cmdOut: BufferedOutputStream? = null
    @Volatile private var evtOut: BufferedOutputStream? = null

    private val writeLock = Any()
    private val cmdMutex = kotlinx.coroutines.sync.Mutex()
    private var tx = 1

    private class Pending(val transactionId: Int, val onData: ((ByteArray, Int, Int) -> Unit)?) {
        val result = Channel<Any>(Channel.UNLIMITED) // ResponseResult | Throwable
        var startTotal = -1
        var data = java.io.ByteArrayOutputStream()
    }
    @Volatile private var pending: Pending? = null

    data class ResponseResult(val responseCode: Int, val params: List<Int>, val data: ByteArray, val startTotal: Int)

    private val _state = MutableStateFlow(SessionState.DISCONNECTED)
    val state: StateFlow<SessionState> = _state

    private val _events = MutableSharedFlow<Frames.EventPacket>(extraBufferCapacity = 64, replay = 64)
    val events: SharedFlow<Frames.EventPacket> = _events

    private val closed = AtomicBoolean(true)
    private var readerJob: kotlinx.coroutines.Job? = null
    private var eventJob: kotlinx.coroutines.Job? = null

    @Volatile var connectionNumber: Int = 0; private set
    @Volatile var cameraName: String = ""; private set
    @Volatile var cameraSerial: String = ""; private set
    @Volatile var cameraModel: String = ""; private set

    private fun setState(s: SessionState) { _state.value = s }

    /**
     * 建立会话，成功后状态为 READY。返回需要持久化的 guidHex（本次配对生成或已有）。
     * 首次连接必须提供 pin；已配对相机提供 guidHex 即可。
     */
    suspend fun connect(guidHex: String?, pin: String? = null): String {
        require(guidHex != null || pin != null) { "需要 guidHex 或 pin" }
        setState(SessionState.CONNECTING)
        try {
            openCommandChannel()
            setState(SessionState.INIT)
            if (guidHex != null) {
                val accepted = try {
                    handshake(guidHex, friendlyName)
                    true
                } catch (e: PtpException) {
                    if (e.code != PtpErrorCode.INIT_REJECTED) throw e
                    log("已保存 GUID 被拒: ${e.message}")
                    false
                }
                if (accepted) {
                    finishHandshake(guidHex)
                    return guidHex
                }
                if (pin == null) throw PtpException(PtpErrorCode.PAIRING_REQUIRED, "相机不接受已保存的 GUID，需要 PIN 配对")
                closeSockets()
                return connectWithPin(pin)
            }
            closeSockets()
            return connectWithPin(pin!!)
        } catch (e: PtpException) {
            closeSockets(); setState(SessionState.DISCONNECTED); throw e
        } catch (e: Exception) {
            closeSockets(); setState(SessionState.DISCONNECTED)
            throw PtpException(PtpErrorCode.UNKNOWN, "连接失败: ${e.message}", e)
        }
    }

    private suspend fun connectWithPin(pin: String): String {
        setState(SessionState.CONNECTING)
        openCommandChannel()
        setState(SessionState.PAIRING)
        val random = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val guidHex = Frames.newGuid(random).toHex()
        try {
            handshake(guidHex, "pin:$pin")
        } catch (e: PtpException) {
            closeSockets(); setState(SessionState.DISCONNECTED)
            throw PtpException(PtpErrorCode.PAIRING_FAILED, "PIN 配对失败: ${e.message}", e)
        }
        finishHandshake(guidHex)
        return guidHex
    }

    private suspend fun openCommandChannel() {
        val sock = Socket()
        sock.tcpNoDelay = true
        try {
            withContext(ioDispatcher) { sock.connect(InetSocketAddress(host, port), connectTimeoutMs) }
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw PtpException(
                if (e is java.net.SocketTimeoutException) PtpErrorCode.CONNECT_TIMEOUT else PtpErrorCode.CONNECT_FAILED,
                "连接 $host:$port 失败: ${e.message}", e,
            )
        }
        cmdSocket = sock
        cmdInput = BufferedInputStream(sock.getInputStream())
        cmdOut = BufferedOutputStream(sock.getOutputStream())
        closed.set(false)
    }

    /** InitCommandRequest → 等 Ack / InitFail（握手期间只有本协程在读命令通道） */
    private suspend fun handshake(guidHex: String, name: String) {
        writeRaw(Frames.initCommandRequest(PtpIpSession.hexToBytes(guidHex), name), cmdOut!!)
        val frame = try {
            withTimeout(operationTimeoutMs.toLong()) { withContext(ioDispatcher) { readFrame(cmdInput!!) } }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw PtpException(PtpErrorCode.INIT_TIMEOUT, "InitCommand 超时")
        } catch (e: IOException) {
            throw PtpException(PtpErrorCode.INIT_REJECTED, "InitCommand 连接被关闭: ${e.message}", e)
        }
        when (frame.type) {
            PtpIp.InitCommandAck -> {
                val ack = Frames.decodeInitCommandAck(frame.payload)
                connectionNumber = ack.connectionNumber
                cameraName = ack.friendlyName
            }
            PtpIp.InitFail -> throw PtpException(PtpErrorCode.INIT_REJECTED, "InitFail 0x${Frames.decodeInitFail(frame.payload).toString(16)}")
            else -> throw PtpException(PtpErrorCode.PROTOCOL_ERROR, "握手收到意外帧 0x${frame.type.toString(16)}")
        }
    }

    private suspend fun finishHandshake(guidHex: String) {
        setState(SessionState.OPENING_SESSION)
        // 事件通道
        val evt = Socket()
        evt.tcpNoDelay = true
        try {
            withContext(ioDispatcher) { evt.connect(InetSocketAddress(host, port), connectTimeoutMs) }
        } catch (e: Exception) {
            runCatching { evt.close() }
            throw PtpException(PtpErrorCode.CONNECT_FAILED, "事件通道连接失败: ${e.message}", e)
        }
        evtSocket = evt
        evtInput = BufferedInputStream(evt.getInputStream())
        evtOut = BufferedOutputStream(evt.getOutputStream())
        writeRaw(Frames.initEventRequest(connectionNumber), evtOut!!)
        // 两个读循环先启动（事件读循环消费 InitEventAck；握手前再同步读一帧会与读循环竞争）
        eventJob = scope.launch { eventReadLoop() }
        readerJob = scope.launch { commandReadLoop() }
        // OpenSession
        val sid = (java.util.concurrent.ThreadLocalRandom.current().nextInt(Int.MAX_VALUE) or 1)
        val r = operation(Ptp.OpenSession, listOf(sid))
        if (r.responseCode != Ptp.OK) {
            closeSockets(); setState(SessionState.DISCONNECTED)
            throw PtpException(PtpErrorCode.SESSION_OPEN_FAILED, "OpenSession 失败 0x${r.responseCode.toString(16)}")
        }
        setState(SessionState.READY)
        log("会话就绪 camera=$cameraName conn=$connectionNumber")
    }

    private suspend fun commandReadLoop() {
        val input = cmdInput ?: return
        try {
            while (!closed.get()) {
                val f = readFrame(input)
                val p = pending
                when (f.type) {
                    PtpIp.OperationResponse -> {
                        val r = Frames.decodeOperationResponse(f.payload)
                        if (p != null && r.transactionId == p.transactionId) {
                            p.result.trySend(ResponseResult(r.responseCode, r.params, p.data.toByteArray(), p.startTotal))
                        }
                    }
                    PtpIp.StartData -> {
                        val (total, t) = Frames.decodeStartData(f.payload)
                        if (p != null && t == p.transactionId) { p.startTotal = total; p.data.reset() }
                    }
                    PtpIp.Data -> {
                        val (t, d) = Frames.decodeData(f.payload)
                        if (p != null && t == p.transactionId) {
                            p.data.write(d)
                            p.onData?.invoke(d, p.data.size(), p.startTotal)
                        }
                    }
                    PtpIp.EndData -> { /* 之后紧跟 OperationResponse 结算 */ }
                    else -> log("命令通道未知帧 0x${f.type.toString(16)} hex=${f.payload.toHex().take(64)}")
                }
            }
        } catch (e: Throwable) {
            if (!closed.get()) {
                log("命令通道读循环结束: ${e.message}")
                pending?.result?.trySend(PtpException(PtpErrorCode.SESSION_DISCONNECTED, "命令通道已关闭", e))
                setState(SessionState.DISCONNECTED)
            }
        }
    }

    private suspend fun eventReadLoop() {
        val input = evtInput ?: return
        try {
            while (!closed.get()) {
                val f = readFrame(input)
                when (f.type) {
                    PtpIp.Event -> _events.tryEmit(Frames.decodeEvent(f.payload))
                    PtpIp.InitEventAck -> { /* 已在握手阶段处理 */ }
                    else -> log("事件通道未知帧 0x${f.type.toString(16)} hex=${f.payload.toHex().take(64)}")
                }
            }
        } catch (e: Throwable) {
            if (!closed.get()) {
                log("事件通道读循环结束: ${e.message}")
                setState(SessionState.DISCONNECTED)
            }
        }
    }

    /**
     * 发送一条命令并等待最终响应；每相机命令经 cmdMutex 串行化。
     * onData 在 IO 线程回调（快速处理，不要阻塞）。
     */
    suspend fun operation(
        opcode: Int,
        params: List<Int> = emptyList(),
        timeoutMs: Int = operationTimeoutMs,
        onData: ((ByteArray, Int, Int) -> Unit)? = null,
    ): ResponseResult {
        cmdMutex.lock()
        try {
            if (cmdSocket == null) throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "未连接")
            val p = Pending(tx++, onData)
            pending = p
            try {
                writeRaw(Frames.operationRequest(opcode, p.transactionId, params), cmdOut!!)
                val res = try {
                    withTimeout(timeoutMs.toLong()) { p.result.receive() }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    throw PtpException(PtpErrorCode.OPERATION_TIMEOUT, "操作 0x${opcode.toString(16)} 超时(${timeoutMs}ms)")
                }
                if (res is Throwable) throw res
                return res as ResponseResult
            } finally {
                pending = null
            }
        } finally {
            cmdMutex.unlock()
        }
    }

    private fun writeRaw(bytes: ByteArray, out: BufferedOutputStream) {
        try {
            synchronized(writeLock) { out.write(bytes); out.flush() }
        } catch (e: IOException) {
            throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "写入失败: ${e.message}", e)
        }
    }

    private fun readFrame(input: BufferedInputStream): Frame {
        val header = ByteArray(8)
        var got = 0
        while (got < 8) {
            val n = input.read(header, got, 8 - got)
            if (n < 0) throw IOException("对端关闭连接")
            got += n
        }
        val len = Buf.readU32(header, 0)
        if (len < 8 || len > 64 * 1024 * 1024) throw IOException("非法帧长度 $len")
        val payload = ByteArray(len - 8)
        var p = 0
        while (p < payload.size) {
            val n = input.read(payload, p, payload.size - p)
            if (n < 0) throw IOException("对端关闭连接")
            p += n
        }
        return Frame(Buf.readU32(header, 4), payload)
    }

    // ---------- 高层操作 ----------
    suspend fun getObjectHandles(storageId: Int = -1, format: Int = 0, parent: Int = 0): List<Int> {
        val r = operation(Ptp.GetObjectHandles, listOf(storageId, format, parent))
        if (r.responseCode != Ptp.OK) throw PtpException(PtpErrorCode.PTP_ERROR, "GetObjectHandles 失败 0x${r.responseCode.toString(16)}")
        val out = ArrayList<Int>()
        var off = 0
        while (off + 4 <= r.data.size) { out += Buf.readU32(r.data, off); off += 4 }
        return out
    }

    /** 返回 null 表示未就绪（InvalidObjectHandle / 大小为 0） */
    suspend fun getObjectInfo(handle: Int): ObjectInfo? {
        val r = operation(Ptp.GetObjectInfo, listOf(handle))
        if (r.responseCode != Ptp.OK) return null
        val info = runCatching { parseObjectInfo(r.data) }.getOrNull() ?: return null
        return if (info.size <= 0) null else info
    }

    /** 读取设备信息（型号/序列号），填充 cameraName/cameraSerial */
    suspend fun getDeviceInfo() {
        val r = operation(Ptp.GetDeviceInfo)
        if (r.responseCode != Ptp.OK) return
        // 载荷：u16 standardVersion，PTP string vendor，PTP string model，PTP string serial（长度不足时容忍缺失）
        var off = 2
        fun next(): String { val (s, n) = Buf.decodePtpString(r.data, off); off = n; return s }
        val vendor = next()
        val model = next()
        val serial = next()
        // 兼容两种布局：vendor+model（真实相机）或只有 model（简化的 Fake）
        val isVendor = vendor.contains("nikon", ignoreCase = true) || vendor.contains("canon", ignoreCase = true) ||
            vendor.contains("sony", ignoreCase = true) || vendor.contains("fuji", ignoreCase = true)
        if (isVendor) {
            cameraModel = model
            if (model.isNotEmpty()) cameraName = model
            cameraSerial = serial
        } else {
            // vendor 字段其实是型号（例如 "Nikon Z6II"），model 字段是序列号
            cameraModel = vendor
            if (vendor.isNotEmpty()) cameraName = vendor
            cameraSerial = model
            cameraSerial = if (model.isNotEmpty()) model else serial
        }
    }

    /** 分块下载对象：数据阶段经 onData 回调，返回最终 OperationResponse */
    suspend fun getObject(handle: Int, timeoutMs: Int = 120000, onChunk: (ByteArray, Int, Int) -> Unit): ResponseResult {
        val r = operation(Ptp.GetObject, listOf(handle), timeoutMs) { chunk, received, total -> onChunk(chunk, received, total) }
        if (r.responseCode != Ptp.OK) throw PtpException(PtpErrorCode.PTP_ERROR, "GetObject 失败 0x${r.responseCode.toString(16)}")
        return r
    }

    /** Nikon GetEvent 轮询：事件经事件通道异步到达，本调用只等命令响应 */
    suspend fun pollEvents(timeoutMs: Int = 2000) {
        val r = operation(Ptp.NikonGetEvent, listOf(), timeoutMs)
        if (r.responseCode != Ptp.OK) throw PtpException(PtpErrorCode.PTP_ERROR, "GetEvent 失败 0x${r.responseCode.toString(16)}")
    }

    private fun closeSockets() {
        closed.set(true)
        runCatching { cmdSocket?.close() }
        runCatching { evtSocket?.close() }
        cmdSocket = null; evtSocket = null
        cmdInput = null; evtInput = null; cmdOut = null; evtOut = null
        readerJob?.cancel(); readerJob = null
        eventJob?.cancel(); eventJob = null
        pending?.result?.trySend(PtpException(PtpErrorCode.SESSION_DISCONNECTED, "会话关闭"))
        pending = null
    }

    /** 断开：直接销毁 socket（不发 CloseSession，避免与下一次 connect 竞争） */
    suspend fun disconnect() {
        closeSockets()
        setState(SessionState.DISCONNECTED)
    }

    companion object {
        fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "hex 长度必须为偶数" }
            return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        fun bytesToHex(b: ByteArray): String = b.toHex()
    }
}
