package dev.nikonmultipull.ptpip

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketOption
import java.util.concurrent.atomic.AtomicBoolean

enum class SessionState { DISCONNECTED, CONNECTING, INIT, PAIRING, OPENING_SESSION, READY }

/**
 * 一台相机的 PTP/IP 会话（实测 Z6III "连接到计算机" 模式，小端协议）。
 *
 * 连接：InitCommandRequest(持久化 GUID) → InitCommandAck → 事件通道 InitEventRequest → InitEventAck
 *       → OpenSession(1)。事件通道必须应答相机的 ProbeRequest（回 ProbeResponse），并每 8s 发 ProbeRequest 保活。
 * 配对：InitCommandRequest(新 GUID) → GetDeviceInfo → OpenSession → 0x952B → 0x935A(0x2001) → CloseSession
 *       （PIN 只在相机屏幕显示，不经网络传输；成功后相机记住该 GUID）
 * 下载："连接到计算机" 模式卡片对象不可浏览（0x200F AccessDenied）；
 *       ObjectAdded 事件 → 0x9010 NEXT_TRANSFER(0x2001) 取队列 → 0x1008 GetObjectInfo →
 *       0x101B GetPartialObject(handle, offset, size) 按偏移分块读取。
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
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val opMutex = Mutex()
    private var tx = 1

    private var cmdSock: Socket? = null
    private var evtSock: Socket? = null
    private var cmdStream: FrameStream? = null
    private var evtStream: FrameStream? = null
    private var eventJob: Job? = null
    private var probeJob: Job? = null
    private val closed = AtomicBoolean(true)

    private val _state = MutableStateFlow(SessionState.DISCONNECTED)
    val state: StateFlow<SessionState> = _state

    private val _events = MutableSharedFlow<Frames.EventPacket>(replay = 64, extraBufferCapacity = 64)
    val events: SharedFlow<Frames.EventPacket> = _events

    @Volatile var connectionNumber: Int = 0; private set
    @Volatile var cameraName: String = ""; private set
    @Volatile var cameraGuid: ByteArray? = null; private set

    data class ResponseResult(val responseCode: Int, val params: List<Int>, val data: ByteArray, val startTotal: Int)

    /** 单条 TCP 通道：后台读循环 + 超时取帧 */
    private inner class FrameStream(private val socket: Socket) {
        private val frames = Channel<Frame>(Channel.UNLIMITED)
        private val input = BufferedInputStream(socket.getInputStream())
        private val output = BufferedOutputStream(socket.getOutputStream())
        private val reader = scope.launch {
            try {
                val header = ByteArray(8)
                while (isActive) {
                    readFully(header)
                    val len = Buf.readU32(header, 0)
                    val type = Buf.readU32(header, 4)
                    if (len < 8 || len > 64 * 1024 * 1024) throw IOException("非法帧长度 $len")
                    val payload = ByteArray(len - 8)
                    readFully(payload)
                    frames.trySend(Frame(type, payload))
                }
            } catch (e: Throwable) {
                frames.close(e)
            } finally {
                // 任一通道断开：整个会话失效（状态置 DISCONNECTED，上层据此重连）
                if (!closed.get()) disconnectFromPeer()
            }
        }
        private fun readFully(buf: ByteArray) {
            var got = 0
            while (got < buf.size) {
                val n = input.read(buf, got, buf.size - got)
                if (n < 0) throw IOException("对端关闭连接")
                got += n
            }
        }
        suspend fun next(timeoutMs: Long): Frame {
            val r = withTimeoutOrNull(timeoutMs) { frames.receiveCatching() }
                ?: throw PtpException(PtpErrorCode.OPERATION_TIMEOUT, "读取超时(${timeoutMs}ms)")
            val f = r.getOrNull()
            if (f != null) return f
            throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "连接已关闭: ${r.exceptionOrNull()?.message}")
        }
        fun send(bytes: ByteArray) {
            try {
                synchronized(output) { output.write(bytes); output.flush() }
            } catch (e: IOException) {
                throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "写入失败: ${e.message}", e)
            }
        }
        fun close() {
            runCatching { reader.cancel() }
            runCatching { socket.close() }
        }
    }

    private fun setState(s: SessionState) { _state.value = s }

    private suspend fun connectSocket(): Socket {
        val s = Socket()
        s.tcpNoDelay = true
        try {
            s.connect(InetSocketAddress(host, port), connectTimeoutMs)
        } catch (e: Exception) {
            runCatching { s.close() }
            throw PtpException(
                if (e is java.net.SocketTimeoutException) PtpErrorCode.CONNECT_TIMEOUT else PtpErrorCode.CONNECT_FAILED,
                "连接 $host:$port 失败: ${e.message ?: e.javaClass.simpleName}", e,
            )
        }
        enableKeepAlive(s)
        return s
    }

    /**
     * TCP keepalive：相机掉电/休眠（无 FIN 的半开连接）时约 10s 内发现并触发重连。
     * 默认 keepalive 空闲 2 小时，所以尽量用 jdk.net.ExtendedSocketOptions 把空闲时间缩到 4s
     * （Android 13+ / 桌面 JVM 支持；不支持的平台忽略，仍保留 SO_KEEPALIVE）。
     */
    private fun enableKeepAlive(s: Socket) {
        runCatching { s.keepAlive = true }
        runCatching {
            val opts = Class.forName("jdk.net.ExtendedSocketOptions")
            @Suppress("UNCHECKED_CAST")
            fun opt(name: String): SocketOption<Int> = opts.getField(name).get(null) as SocketOption<Int>
            s.setOption(opt("TCP_KEEPIDLE"), 4)
            s.setOption(opt("TCP_KEEPINTVL"), 1)
            s.setOption(opt("TCP_KEEPCNT"), 5)
        }
    }

    /** 建立命令通道 + 事件通道（并启动事件读循环与 Probe 保活） */
    private suspend fun openChannels(guidHex: String, name: String) {
        setState(SessionState.CONNECTING)
        val cs = connectSocket()
        cmdSock = cs
        val cmd = FrameStream(cs)
        cmdStream = cmd
        setState(SessionState.INIT)
        cmd.send(Frames.initCommandRequest(hexToBytes(guidHex), name))
        val f = cmd.next(6000)
        if (f.type == PtpIp.InitFail) {
            destroy()
            throw PtpException(PtpErrorCode.PAIRING_REQUIRED, "相机拒绝连接(InitFail 0x${Frames.decodeInitFail(f.payload).toString(16)})：未配对或相机不在配对界面")
        }
        if (f.type != PtpIp.InitCommandAck) {
            destroy()
            throw PtpException(PtpErrorCode.PROTOCOL_ERROR, "握手收到意外帧 0x${f.type.toString(16)}")
        }
        val ack = Frames.decodeInitCommandAck(f.payload)
        connectionNumber = ack.connectionNumber
        cameraName = ack.friendlyName
        cameraGuid = ack.guid

        // 事件通道（必须在 OpenSession 前建立）
        val es = connectSocket()
        evtSock = es
        val evt = FrameStream(es)
        evtStream = evt
        evt.send(Frames.initEventRequest(connectionNumber))
        val ef = evt.next(3000)
        if (ef.type != PtpIp.InitEventAck) {
            destroy()
            throw PtpException(PtpErrorCode.PROTOCOL_ERROR, "事件通道握手失败 0x${ef.type.toString(16)}")
        }
        startEventLoop(evt)
        startProbeLoop(evt)
    }

    private fun startEventLoop(evt: FrameStream) {
        eventJob?.cancel()
        eventJob = scope.launch {
            try {
                while (isActive && !closed.get()) {
                    val f = try { evt.next(30 * 60 * 1000L) } catch (e: PtpException) { break }
                    when (f.type) {
                        PtpIp.ProbeRequest -> runCatching { evt.send(Frames.probeResponse()) }
                        PtpIp.Event -> _events.tryEmit(Frames.decodeEvent(f.payload))
                        PtpIp.ProbeResponse, PtpIp.Cancel -> { /* ignore */ }
                        else -> log("事件通道未知帧 0x${f.type.toString(16)} len=${f.payload.size}")
                    }
                }
            } finally {
                if (!closed.get()) disconnectFromPeer()
            }
        }
    }

    private fun startProbeLoop(evt: FrameStream) {
        probeJob?.cancel()
        probeJob = scope.launch {
            while (isActive && !closed.get()) {
                delay(8000)
                runCatching { evt.send(Frames.probeRequest()) }
            }
        }
    }

    private fun disconnectFromPeer() {
        if (closed.get()) return
        if (_state.value == SessionState.DISCONNECTED) return
        destroy()
        setState(SessionState.DISCONNECTED)
    }

    private fun destroy() {
        closed.set(true)
        runCatching { eventJob?.cancel() }
        runCatching { probeJob?.cancel() }
        eventJob = null; probeJob = null
        runCatching { cmdStream?.close() }
        runCatching { evtStream?.close() }
        runCatching { cmdSock?.close() }
        runCatching { evtSock?.close() }
        cmdStream = null; evtStream = null; cmdSock = null; evtSock = null
    }

    /** 用已配对 GUID 建立会话（READY） */
    suspend fun connect(guidHex: String): String = withContext(ioDispatcher) {
        try {
            closed.set(false)
            openChannels(guidHex, friendlyName)
            setState(SessionState.OPENING_SESSION)
            val r = op(Ptp.OpenSession, listOf(1), timeoutMs = 8000)
            if (r.responseCode != Ptp.OK) throw PtpException(PtpErrorCode.SESSION_OPEN_FAILED, "OpenSession 失败 0x${r.responseCode.toString(16)}")
            setState(SessionState.READY)
            log("会话就绪 camera=$cameraName conn=$connectionNumber")
            guidHex
        } catch (e: Exception) {
            destroy()
            setState(SessionState.DISCONNECTED)
            throw if (e is PtpException) e else PtpException(PtpErrorCode.UNKNOWN, e.message ?: e.javaClass.simpleName, e)
        }
    }

    /** 首次配对（相机需处于「连接到计算机」配对界面），返回相机记住的 GUID */
    suspend fun pair(guidHex: String): String = withContext(ioDispatcher) {
        try {
            closed.set(false)
            setState(SessionState.PAIRING)
            openChannels(guidHex, friendlyName)
            runCatching { op(Ptp.GetDeviceInfo, emptyList(), timeoutMs = 5000) }
            val r = op(Ptp.OpenSession, listOf(1), timeoutMs = 8000)
            if (r.responseCode != Ptp.OK) throw PtpException(PtpErrorCode.PAIRING_FAILED, "OpenSession 失败 0x${r.responseCode.toString(16)}")
            op(Ptp.PairRequest, emptyList(), timeoutMs = 10000)          // 0x952B：相机屏幕显示 PIN
            val confirm = op(Ptp.PairConfirm, listOf(Ptp.OK), timeoutMs = 10000) // 0x935A(0x2001)：相机记住 GUID
            if (confirm.responseCode != Ptp.OK) throw PtpException(PtpErrorCode.PAIRING_FAILED, "相机拒绝配对 0x${confirm.responseCode.toString(16)}")
            runCatching { op(Ptp.CloseSession, emptyList(), timeoutMs = 2000) }
            destroy()
            setState(SessionState.DISCONNECTED)
            guidHex
        } catch (e: Exception) {
            destroy()
            setState(SessionState.DISCONNECTED)
            if (e is PtpException) throw e
            throw PtpException(PtpErrorCode.PAIRING_FAILED, e.message ?: e.javaClass.simpleName, e)
        }
    }

    /** 发送一条命令并等待最终响应（命令通道串行） */
    suspend fun op(
        opcode: Int,
        params: List<Int> = emptyList(),
        timeoutMs: Int = operationTimeoutMs,
        onData: ((ByteArray, Int, Int) -> Unit)? = null,
    ): ResponseResult {
        opMutex.lock()
        try {
            val cmd = cmdStream ?: throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "未连接")
            val myTx = tx++
            cmd.send(Frames.operationRequest(opcode, myTx, params))
            var data = java.io.ByteArrayOutputStream()
            var startTotal = -1
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(200)
                val f = try {
                    cmd.next(remain)
                } catch (e: PtpException) {
                    if (e.code == PtpErrorCode.OPERATION_TIMEOUT) throw PtpException(PtpErrorCode.OPERATION_TIMEOUT, "操作 0x${opcode.toString(16)} 超时(${timeoutMs}ms)")
                    throw e
                }
                when (f.type) {
                    PtpIp.StartData -> {
                        val (t, total) = Frames.decodeStartData(f.payload)
                        if (t == myTx) startTotal = total
                    }
                    PtpIp.Data, PtpIp.EndData -> {
                        val (t, d) = if (f.type == PtpIp.Data) Frames.decodeData(f.payload) else Frames.decodeEndData(f.payload)
                        if (t == myTx && d.isNotEmpty()) {
                            data.write(d)
                            onData?.invoke(d, data.size(), startTotal)
                        }
                    }
                    PtpIp.OperationResponse -> {
                        val r = Frames.decodeOperationResponse(f.payload)
                        if (r.transactionId != myTx) continue
                        return ResponseResult(r.responseCode, r.params, data.toByteArray(), startTotal)
                    }
                    PtpIp.ProbeRequest -> runCatching { cmd.send(Frames.probeResponse()) }
                    PtpIp.ProbeResponse, PtpIp.Cancel -> { /* ignore */ }
                    else -> log("命令通道未知帧 0x${f.type.toString(16)} len=${f.payload.size}")
                }
            }
        } finally {
            opMutex.unlock()
        }
    }

    suspend fun close() {
        try {
            if (state.value == SessionState.READY) {
                withTimeoutOrNull(1500) { op(Ptp.CloseSession, emptyList(), timeoutMs = 1500) }
            }
        } catch (_: Exception) {
        } finally {
            destroy()
            setState(SessionState.DISCONNECTED)
        }
    }

    // ---------- 高层操作 ----------
    /** GetObjectInfo：仅对已解锁（0x9010 交出）的对象有效；失败/未就绪返回 null（连接断开/命令超时抛出→上层重连） */
    suspend fun getObjectInfo(handle: Int): ObjectInfo? {
        return try {
            val r = op(Ptp.GetObjectInfo, listOf(handle))
            if (r.responseCode != Ptp.OK || r.data.size < 54) null
            else parseObjectInfo(r.data).let { if (it.size <= 0) null else it }
        } catch (e: PtpException) {
            if (e.code == PtpErrorCode.SESSION_DISCONNECTED || e.code == PtpErrorCode.OPERATION_TIMEOUT) throw e
            null
        }
    }

    /** 0x9010 NEXT_TRANSFER：取自动发送队列最早一项（阻塞直到有文件入队或超时）；队列空/忙返回 null */
    suspend fun nextTransfer(timeoutMs: Int = 60000): NextTransferRecord? {
        val r = op(Ptp.NextTransfer, listOf(Ptp.OK), timeoutMs = timeoutMs)
        if (r.responseCode != Ptp.OK) return null
        return parseNextTransferRecord(r.data)
    }

    /** 0x101B GetPartialObject：按偏移读取已解锁对象的字节 */
    suspend fun getPartialObject(handle: Int, offset: Int, size: Int, timeoutMs: Int = 30000): ByteArray {
        val r = op(Ptp.GetPartialObject, listOf(handle, offset, size), timeoutMs = timeoutMs)
        if (r.responseCode != Ptp.OK) throw PtpException(PtpErrorCode.PTP_ERROR, "GetPartialObject 失败 0x${r.responseCode.toString(16)}")
        return r.data
    }

    /** 0x90C7 GetEvent 轮询：返回事件列表（事件也会走事件通道，上层按 handle 去重） */
    suspend fun pollEvents(): List<EventItem> {
        return try {
            val r = op(Ptp.GetEvent, emptyList(), timeoutMs = 3000)
            if (r.responseCode != Ptp.OK) emptyList() else parseEventList(r.data)
        } catch (e: PtpException) {
            if (e.code == PtpErrorCode.SESSION_DISCONNECTED) throw e
            emptyList()
        }
    }

    companion object {
        fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "hex 长度必须为偶数" }
            return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        fun bytesToHex(b: ByteArray): String = b.toHex()
        fun randomGuidHex(): String {
            val r = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
            return Frames.newGuid(r).toHex()
        }
    }
}
