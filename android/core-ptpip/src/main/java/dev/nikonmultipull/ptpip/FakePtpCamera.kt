package dev.nikonmultipull.ptpip

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Fake PTP/IP 相机（JVM 集成测试用），模拟真实 Z6III "连接到计算机" 模式（小端协议）：
 *  - 握手 InitCommandRequest/Ack/InitFail；事件通道 InitEventRequest→InitEventAck；ProbeRequest→ProbeResponse
 *  - 配对：0x952B →（相机屏幕显示 PIN）→ 0x935A(0x2001) 确认，相机记住该 GUID
 *  - 未解锁对象：GetObjectInfo/GetObject 返回 0x200F(AccessDenied)
 *  - 自动发送队列：0x9010(NEXT_TRANSFER, 0x2001) 取出队首并解锁；随后 0x1008 可读，
 *    0x101B(GetPartialObject, handle, offset, size) 按偏移读取
 *  - 事件：ObjectAdded 推送到事件通道，同时可用 0x90C7 GetEvent 轮询（客户端按 handle 去重）
 *  - 故障注入：readyAfterMs（未就绪）、failDownloadAfterBytes（0x101B 累计读达阈值后断开连接）、dropConnections()
 */
class FakePtpCamera(
    val name: String = "Nikon Z6III",
    val serial: String = "FAKE-" + (1000..9999).random(),
    val pin: String = "1234",
    private val eventPollTimeoutMs: Int = 800,
) {
    data class FakeObject(val handle: Int, val filename: String, val data: ByteArray, val readyAt: Long, @Volatile var unlocked: Boolean = false)

    private var server: ServerSocket = ServerSocket(0)
    private var boundPort: Int = server.localPort
    val port: Int get() = boundPort
    private val objects = ConcurrentHashMap<Int, FakeObject>()
    private val nextHandle = AtomicInteger(1)
    val pairedGuids: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<Int>()
    private val nextTransferWaiters = CopyOnWriteArrayList<CountDownLatch>()
    private val eventQueue = CopyOnWriteArrayList<EventEntry>()
    private val clientSockets = CopyOnWriteArrayList<Socket>()
    private val eventSockets = ConcurrentHashMap<Int, Socket>()

    @Volatile var pairingMode: Boolean = true
    @Volatile private var pendingGuid: String? = null
    @Volatile var failDownloadAfterBytes: Int? = null
    /** 测试用：0x101B 每块延迟毫秒（模拟慢速回传，用于验证速度显示） */
    @Volatile var chunkDelayMs: Long = 0
    @Volatile private var servedForInterrupt: Int = 0
    @Volatile private var downloadInProgress: Pair<Int, Int>? = null
    @Volatile var requeueOnDisconnect: Boolean = true
    @Volatile var nextTransferTimeoutMs: Int = 1500
    @Volatile var running = true
    val stats = Stats()
    private var acceptThread: Thread? = null

    data class EventEntry(val eventCode: Int, val params: List<Int>, val at: Long, @Volatile var pushed: Boolean = false)
    class Stats {
        val initRequests = AtomicInteger()
        val commands = AtomicInteger()
        val eventPolls = AtomicInteger()
        val nextTransfers = AtomicInteger()
        val partialReads = AtomicInteger()
        val downloads = AtomicInteger()
    }

    fun start(): FakePtpCamera {
        acceptThread = thread(isDaemon = true, name = "fake-ptp-$name") {
            while (running) {
                try {
                    val s = server.accept()
                    clientSockets += s
                    thread(isDaemon = true) { handleClient(s) }
                } catch (_: Exception) { if (!running) break }
            }
        }
        return this
    }

    fun stop() {
        running = false
        boundPort = server.localPort
        runCatching { server.close() }
        clientSockets.forEach { runCatching { it.close() } }
        clientSockets.clear()
        eventSockets.clear()
        nextTransferWaiters.forEach { it.countDown() }
        nextTransferWaiters.clear()
    }

    /** 模拟关机后再开机：同端口重新监听（配对 GUID 等保留，客户端可用已保存 GUID 重连） */
    fun restart(): FakePtpCamera {
        stop()
        server = ServerSocket()
        server.reuseAddress = true
        server.bind(java.net.InetSocketAddress(boundPort))
        running = true
        return start()
    }

    /** 模拟断线：杀掉现有连接（相机仍在线，客户端可重连）；未下完的队首对象放回队列（测试续传） */
    fun dropConnections() {
        clientSockets.forEach { runCatching { it.close() } }
        clientSockets.clear()
        eventSockets.clear()
        nextTransferWaiters.forEach { it.countDown() }
        nextTransferWaiters.clear()
        requeueInProgress()
    }

    private fun requeueInProgress() {
        val p = downloadInProgress ?: return
        val obj = objects[p.first] ?: return
        if (p.second < obj.data.size) {
            obj.unlocked = false
            if (!queue.contains(obj.handle)) queue.add(obj.handle)
            emitObjectAdded(obj.handle, 0) // 模拟相机重新入队并通知（客户端重连后经 0x90C7 轮询得到）
        }
        downloadInProgress = null
        servedForInterrupt = 0
        wakeNextTransfer()
    }

    fun addObject(filename: String, size: Int, readyAfterMs: Long = 0, queued: Boolean = true, data: ByteArray? = null): Int {
        val handle = nextHandle.getAndIncrement()
        objects[handle] = FakeObject(handle, filename, data ?: jpegBytes("$serial:$handle", size), System.currentTimeMillis() + readyAfterMs)
        if (queued) {
            queue.add(handle)
            stats.downloads.incrementAndGet()
            wakeNextTransfer()
        }
        return handle
    }

    fun contentOf(handle: Int): ByteArray = objects[handle]?.data ?: ByteArray(0)

    fun emitObjectAdded(handle: Int, delayMs: Long = 0) {
        val ev = EventEntry(Ptp.ObjectAdded, listOf(handle), System.currentTimeMillis() + delayMs)
        eventQueue += ev
        thread(isDaemon = true) {
            if (delayMs > 0) Thread.sleep(delayMs)
            ev.pushed = true
            pushToEventSockets(ev.eventCode, ev.params)
        }
    }

    fun emitEvent(eventCode: Int, params: List<Int>, delayMs: Long = 0) {
        val ev = EventEntry(eventCode, params, System.currentTimeMillis() + delayMs)
        eventQueue += ev
        thread(isDaemon = true) {
            if (delayMs > 0) Thread.sleep(delayMs)
            ev.pushed = true
            pushToEventSockets(eventCode, params)
        }
    }

    private fun wakeNextTransfer() {
        val it = nextTransferWaiters.iterator()
        while (it.hasNext()) { it.next().countDown() }
    }

    private fun pushToEventSockets(code: Int, params: List<Int>) {
        for ((_, sock) in eventSockets) {
            if (sock.isClosed) continue
            runCatching {
                val out = BufferedOutputStream(sock.getOutputStream())
                out.write(Frames.event(code, 0, params)); out.flush()
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.tcpNoDelay = true
        val input = BufferedInputStream(socket.getInputStream())
        val out = BufferedOutputStream(socket.getOutputStream())
        val reader = FrameReader()
        val state = ClientState(socket, out)
        try {
            val buf = ByteArray(8192)
            while (running && !socket.isClosed) {
                val n = input.read(buf)
                if (n < 0) break
                for (f in reader.push(buf, 0, n)) onPacket(state, f)
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
            clientSockets.remove(socket)
            eventSockets.values.removeIf { it === socket }
            if (requeueOnDisconnect) requeueInProgress()
        }
    }

    private class ClientState(val socket: Socket, val out: BufferedOutputStream) {
        var connId: Int = 0
        var isEventChannel: Boolean = false
        var sessionOpen: Boolean = false
    }

    private fun send(st: ClientState, bytes: ByteArray) {
        if (st.socket.isClosed) return
        synchronized(st.out) { st.out.write(bytes); st.out.flush() }
    }

    private fun onPacket(st: ClientState, f: Frame) {
        when (f.type) {
            PtpIp.InitCommandRequest -> {
                stats.initRequests.incrementAndGet()
                val payload = f.payload
                val guid = payload.copyOfRange(0, 16)
                val hex = guid.toHex()
                val paired = pairedGuids.contains(hex)
                if (paired) {
                    st.connId = java.util.concurrent.ThreadLocalRandom.current().nextInt(Int.MAX_VALUE)
                    send(st, Frames.initCommandAck(st.connId, randomGuid16(), name))
                } else if (pairingMode) {
                    pendingGuid = hex
                    st.connId = java.util.concurrent.ThreadLocalRandom.current().nextInt(Int.MAX_VALUE)
                    send(st, Frames.initCommandAck(st.connId, randomGuid16(), name))
                } else {
                    send(st, Frames.initFail(1))
                }
            }
            PtpIp.InitEventRequest -> {
                st.isEventChannel = true
                st.connId = Buf.readU32(f.payload, 0)
                eventSockets[st.connId] = st.socket
                send(st, Frames.initEventAck())
            }
            PtpIp.ProbeRequest -> send(st, Frames.probeResponse())
            PtpIp.OperationRequest -> {
                if (st.isEventChannel) return
                stats.commands.incrementAndGet()
                handleOperation(st, Frames.decodeOperationRequest(f.payload))
            }
        }
    }

    private fun randomGuid16(): ByteArray = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }

    private fun handleOperation(st: ClientState, req: Frames.OperationRequest) {
        val tx = req.transactionId
        fun resp(code: Int, params: List<Int> = emptyList()) = send(st, Frames.operationResponse(code, tx, params))
        fun sendData(data: ByteArray) {
            send(st, Frames.startData(data.size, tx))
            send(st, Frames.data(data, tx))
            send(st, Frames.endData(tx))
        }
        when (req.opcode) {
            Ptp.OpenSession -> { st.sessionOpen = true; resp(Ptp.OK) }
            Ptp.CloseSession -> resp(Ptp.OK)
            Ptp.GetDeviceInfo -> {
                sendData(Buf.concat(Buf.u16(100), Buf.encodePtpString("Nikon"), Buf.encodePtpString(name), Buf.encodePtpString(serial)))
                resp(Ptp.OK)
            }
            Ptp.PairRequest -> {
                val pg = pendingGuid
                if (pg == null) { resp(Ptp.GeneralError); return }
                sendData(byteArrayOf(0x04, 0x00, 0x00, 0x00, 0x06, 0x02, 0x01, 0x00))
                resp(Ptp.OK)
            }
            Ptp.PairConfirm -> {
                val pg = pendingGuid
                if (pg == null || req.params.getOrNull(0) != Ptp.OK) { resp(Ptp.ParameterNotSupported); return }
                pairedGuids.add(pg)
                pendingGuid = null
                resp(Ptp.OK)
            }
            Ptp.GetObjectHandles -> {
                val hs = objects.keys.sorted()
                var data = Buf.u32(hs.size)
                for (h in hs) data = Buf.concat(data, Buf.u32(h))
                sendData(data)
                resp(Ptp.OK)
            }
            Ptp.GetObjectInfo -> {
                val obj = objects[req.params.getOrNull(0) ?: -1]
                if (obj == null) { resp(Ptp.InvalidObjectHandle); return }
                if (!obj.unlocked) { resp(Ptp.AccessDenied); return } // 未进入自动发送队列/未解锁
                if (System.currentTimeMillis() < obj.readyAt) { resp(Ptp.InvalidObjectHandle); return }
                sendData(encodeObjectInfo(ObjectInfo(0x00010001, 0x3801, obj.data.size, 4000, 3000, 0, obj.filename)))
                resp(Ptp.OK)
            }
            Ptp.GetPartialObject -> {
                val handle = req.params.getOrNull(0) ?: -1
                val offset = req.params.getOrNull(1) ?: 0
                val want = req.params.getOrNull(2) ?: 0
                val obj = objects[handle]
                if (obj == null) { resp(Ptp.InvalidObjectHandle); return }
                if (!obj.unlocked) { resp(Ptp.AccessDenied); return }
                if (System.currentTimeMillis() < obj.readyAt) { resp(Ptp.InvalidObjectHandle); return }
                val limit = failDownloadAfterBytes
                if (limit != null && servedForInterrupt >= limit) {
                    runCatching { st.socket.close() } // 已达中断阈值：断开连接
                    return
                }
                stats.partialReads.incrementAndGet()
                val delayMs = chunkDelayMs
                if (delayMs > 0) runCatching { Thread.sleep(delayMs) }
                var len = minOf(want, maxOf(0, obj.data.size - offset))
                if (limit != null) {
                    val remain = maxOf(0, limit - servedForInterrupt)
                    if (remain < len) len = remain
                }
                val chunk = obj.data.copyOfRange(offset, offset + len)
                sendData(chunk)
                servedForInterrupt += len
                downloadInProgress = handle to (offset + len)
                if (offset + len >= obj.data.size) downloadInProgress = null
                resp(Ptp.OK)
                if (limit != null && servedForInterrupt >= limit && offset + len < obj.data.size) {
                    thread(isDaemon = true) { Thread.sleep(20); runCatching { st.socket.close() } }
                }
            }
            Ptp.NextTransfer -> {
                if (req.params.getOrNull(0) != Ptp.OK) { resp(Ptp.ParameterNotSupported); return }
                stats.nextTransfers.incrementAndGet()
                if (tryTakeAndSend(st, tx)) return
                val latch = CountDownLatch(1)
                nextTransferWaiters += latch
                try { latch.await(nextTransferTimeoutMs.toLong(), TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
                nextTransferWaiters.remove(latch)
                if (!tryTakeAndSend(st, tx)) resp(Ptp.DeviceBusy)
            }
            Ptp.GetEvent -> {
                stats.eventPolls.incrementAndGet()
                val now = System.currentTimeMillis()
                val due = eventQueue.filter { it.at <= now }
                eventQueue.removeAll(due.toSet())
                val out = java.io.ByteArrayOutputStream()
                out.write(Buf.u16(due.size))
                for (e in due) { out.write(Buf.u16(e.eventCode)); out.write(Buf.u32(e.params.firstOrNull() ?: 0)) }
                sendData(out.toByteArray())
                resp(Ptp.OK)
            }
            Ptp.GetStorageIDs -> {
                sendData(Buf.concat(Buf.u32(1), Buf.u32(0x00010001)))
                resp(Ptp.OK)
            }
            else -> resp(Ptp.OperationNotSupported)
        }
    }

    private fun tryTakeAndSend(st: ClientState, tx: Int): Boolean {
        val handle = queue.poll() ?: return false
        val obj = objects[handle] ?: return tryTakeAndSend(st, tx)
        obj.unlocked = true
        val rel = "DCIM/100NMP/${obj.filename}"
        val path = (rel + "\u0000").toByteArray(Charsets.UTF_16LE)
        val pathLen = path.size / 2
        val record = Buf.concat(
            byteArrayOf(2), Buf.u32(handle), byteArrayOf(pathLen.toByte()),
            path, Buf.u32(obj.data.size),
            Buf.encodePtpString("20261225T120000"), Buf.encodePtpString("20261225T120000"), Buf.encodePtpString(""),
        )
        send(st, Frames.startData(record.size, tx))
        send(st, Frames.data(record, tx))
        send(st, Frames.endData(tx))
        send(st, Frames.operationResponse(Ptp.OK, tx))
        return true
    }

    companion object {
        fun jpegBytes(seed: String, size: Int): ByteArray {
            val head = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte())
            val body = ByteArray(maxOf(0, size - 4))
            val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
            var i = 0
            while (i < body.size) { System.arraycopy(digest, 0, body, i, minOf(digest.size, body.size - i)); i += digest.size }
            return head + body
        }
    }
}
