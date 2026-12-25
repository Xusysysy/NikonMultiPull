package dev.nikonmultipull.ptpip

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Fake PTP/IP 多相机测试服务器（JVM 端，用于单元/集成测试）。
 *
 * 模拟行为（与桌面端 Node FakeCamera 同一协议契约）：
 *  - 握手：InitCommandRequest → InitCommandAck；未配对且无 PIN → InitFail(0x2005)；PIN 错 → InitFail(0x200F)
 *    friendlyName == "pin:<PIN>" 时校验 PIN 并记住该 GUID（持久化配对）
 *  - 命令：OpenSession / CloseSession / GetDeviceInfo / GetObjectHandles / GetObjectInfo(未就绪→InvalidObjectHandle) /
 *          GetObject（StartData/Data/EndData，512KB 分块）、Nikon GetEvent(0x90C7)
 *  - 事件：ObjectAdded 经事件通道（InitEventRequest 登记的 socket）下发；GetEvent 轮询时下发到期事件
 *  - 故障注入：readyAfterMs（对象未就绪）、failDownloadAfterBytes（下载中断，断开连接）、
 *             dropConnections()（断线）、setObjectAddedDelay 由调用方控制 emitObjectAdded(handle, delayMs)
 */
class FakePtpCamera(
    val name: String = "Nikon Z6II",
    val serial: String = "FAKE-" + (1000..9999).random(),
    val pin: String = "1234",
    private val eventPollTimeoutMs: Int = 1200,
) {
    data class FakeObject(val handle: Int, val filename: String, val data: ByteArray, val readyAt: Long)

    private val server = ServerSocket(0)
    val port: Int get() = server.localPort
    private val objects = ConcurrentHashMap<Int, FakeObject>()
    private val nextHandle = AtomicInteger(1)
    private val pairedByGuid = ConcurrentHashMap<String, String>() // guidHex -> pin
    private val eventQueue = CopyOnWriteArrayList<EventEntry>()
    private val clientSockets = CopyOnWriteArrayList<Socket>()
    private val eventSockets = ConcurrentHashMap<Int, Socket>()

    @Volatile var failDownloadAfterBytes: Int? = null
    @Volatile var running = true
    val stats = Stats()
    private var acceptThread: Thread? = null

    data class EventEntry(val eventCode: Int, val params: List<Int>, val at: Long)
    class Stats {
        val initRequests = AtomicInteger()
        val commands = AtomicInteger()
        val eventPolls = AtomicInteger()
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
        runCatching { server.close() }
        clientSockets.forEach { runCatching { it.close() } }
        clientSockets.clear()
        eventSockets.clear()
    }

    /** 模拟断线：杀掉所有连接（相机仍在线，客户端可重连） */
    fun dropConnections() {
        clientSockets.forEach { runCatching { it.close() } }
        clientSockets.clear()
        eventSockets.clear()
    }

    fun addObject(filename: String, size: Int, readyAfterMs: Long = 0, data: ByteArray? = null): Int {
        val handle = nextHandle.getAndIncrement()
        objects[handle] = FakeObject(handle, filename, data ?: jpegBytes("$serial:$handle", size), System.currentTimeMillis() + readyAfterMs)
        return handle
    }

    /** 测试辅助：取对象的期望内容 */
    fun contentOf(handle: Int): ByteArray = objects[handle]?.data ?: ByteArray(0)

    fun emitObjectAdded(handle: Int, delayMs: Long = 0) {
        eventQueue += EventEntry(Ptp.ObjectAdded, listOf(handle), System.currentTimeMillis() + delayMs)
    }

    fun emitEvent(eventCode: Int, params: List<Int>, delayMs: Long = 0) {
        eventQueue += EventEntry(eventCode, params, System.currentTimeMillis() + delayMs)
    }

    /** 立即把到期事件推到已登记的事件通道（模拟相机异步推送，不依赖 GetEvent 轮询） */
    fun flushEvents() {
        val ready = takeReady()
        if (ready.isNotEmpty()) pushToEventSockets(ready)
    }

    private fun takeReady(): List<EventEntry> {
        val now = System.currentTimeMillis()
        val ready = eventQueue.filter { it.at <= now }
        if (ready.isNotEmpty()) eventQueue.removeAll(ready.toSet())
        return ready
    }

    private fun pushToEventSockets(events: List<EventEntry>) {
        for ((_, sock) in eventSockets) {
            if (sock.isClosed) continue
            runCatching {
                val out = BufferedOutputStream(sock.getOutputStream())
                for (e in events) { out.write(Frames.event(e.eventCode, 0, e.params)); out.flush() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.tcpNoDelay = true
        val input = BufferedInputStream(socket.getInputStream())
        val out = BufferedOutputStream(socket.getOutputStream())
        var connId = 0
        var isEvent = false
        try {
            while (running && !socket.isClosed) {
                val f = readFrame(input) ?: break
                when (f.type) {
                    PtpIp.InitCommandRequest -> {
                        stats.initRequests.incrementAndGet()
                        val payload = f.payload
                        val guid = payload.copyOfRange(0, 16)
                        val (friendly) = Buf.decodePtpString(payload, 16)
                        val hex = guid.toHex()
                        val pinMatch = Regex("^pin:(.*)$").find(friendly)
                        val known = pairedByGuid.containsKey(hex)
                        if (pinMatch != null) {
                            if (pinMatch.groupValues[1] == pin) {
                                pairedByGuid[hex] = pin
                                connId = ThreadLocalRandom.current().nextInt(Int.MAX_VALUE) + 1
                                out.write(Frames.initCommandAck(connId, guid16(), name)); out.flush()
                            } else {
                                out.write(Frames.initFail(0x200f)); out.flush()
                            }
                        } else if (known) {
                            connId = ThreadLocalRandom.current().nextInt(Int.MAX_VALUE) + 1
                            out.write(Frames.initCommandAck(connId, guid16(), name)); out.flush()
                        } else {
                            out.write(Frames.initFail(0x2005)); out.flush()
                        }
                    }
                    PtpIp.InitEventRequest -> {
                        isEvent = true
                        eventSockets[Buf.readU32(f.payload, 0)] = socket
                        out.write(Frames.initEventAck()); out.flush()
                        val ready = takeReady()
                        if (ready.isNotEmpty()) pushToEventSockets(ready)
                    }
                    PtpIp.OperationRequest -> {
                        if (isEvent) continue
                        stats.commands.incrementAndGet()
                        val req = Frames.decodeOperationRequest(f.payload)
                        handleOperation(req, out, socket)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
            clientSockets.remove(socket)
            eventSockets.values.removeIf { it === socket }
        }
    }

    private fun handleOperation(req: Frames.OperationRequest, out: BufferedOutputStream, socket: Socket) {
        val tx = req.transactionId
        fun send(b: ByteArray) { out.write(b); out.flush() }
        fun resp(code: Int, params: List<Int> = emptyList()) = send(Frames.operationResponse(code, tx, params))
        fun sendData(data: ByteArray) {
            send(Frames.startData(data.size, tx)); send(Frames.data(data, tx)); send(Frames.endData(tx))
        }
        when (req.opcode) {
            Ptp.OpenSession -> resp(Ptp.OK)
            Ptp.CloseSession -> resp(Ptp.OK)
            Ptp.GetDeviceInfo -> {
                // 与 Node FakeCamera 一致：u16 + 厂商字符串 + 型号字符串 + 序列号字符串 + u16
                sendData(
                    Buf.concat(
                        Buf.u16(100), Buf.encodePtpString("Nikon"), Buf.encodePtpString(name),
                        Buf.encodePtpString(serial), Buf.u16(0),
                    ),
                )
                resp(Ptp.OK)
            }
            Ptp.GetObjectHandles -> {
                val hs = objects.keys.sorted()
                sendData(hs.fold(ByteArray(0)) { acc, h -> Buf.concat(acc, Buf.u32(h)) })
                resp(Ptp.OK)
            }
            Ptp.GetObjectInfo -> {
                val obj = objects[req.params[0]]
                if (obj == null || System.currentTimeMillis() < obj.readyAt) { resp(Ptp.InvalidObjectHandle); return }
                sendData(encodeObjectInfo(ObjectInfo(0x00010001, 0x3801, obj.data.size, 4000, 3000, 0, obj.filename)))
                resp(Ptp.OK)
            }
            Ptp.GetObject -> {
                val obj = objects[req.params[0]]
                if (obj == null || System.currentTimeMillis() < obj.readyAt) { resp(Ptp.InvalidObjectHandle); return }
                stats.downloads.incrementAndGet()
                val total = obj.data.size
                val limit = failDownloadAfterBytes?.let { minOf(it, total) } ?: total
                val dropAfter = limit < total
                send(Frames.startData(total, tx))
                val chunk = 512 * 1024
                var off = 0
                while (off < limit) {
                    if (socket.isClosed) return
                    val end = minOf(limit, off + chunk)
                    send(Frames.data(obj.data.copyOfRange(off, end), tx))
                    off = end
                }
                if (dropAfter) { runCatching { socket.close() }; return }
                send(Frames.endData(tx))
                resp(Ptp.OK)
            }
            Ptp.NikonGetEvent -> {
                stats.eventPolls.incrementAndGet()
                val ready = takeReady()
                if (ready.isNotEmpty()) { pushToEventSockets(ready); resp(Ptp.OK); return }
                val deadline = System.currentTimeMillis() + eventPollTimeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val rd = takeReady()
                    if (rd.isNotEmpty()) { pushToEventSockets(rd); break }
                    if (socket.isClosed) return
                    Thread.sleep(15)
                }
                resp(Ptp.OK)
            }
            else -> resp(Ptp.OperationNotSupported)
        }
    }

    private fun guid16(): ByteArray = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }

    companion object {
        fun jpegBytes(seed: String, size: Int): ByteArray {
            val head = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte())
            val body = ByteArray(maxOf(0, size - 4))
            val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
            var i = 0
            while (i < body.size) { System.arraycopy(digest, 0, body, i, minOf(digest.size, body.size - i)); i += digest.size }
            return head + body
        }

        private fun readFrame(input: BufferedInputStream): Frame? {
            val header = ByteArray(8)
            var got = 0
            while (got < 8) {
                val n = input.read(header, got, 8 - got)
                if (n < 0) return null
                got += n
            }
            val len = Buf.readU32(header, 0)
            if (len < 8 || len > 64 * 1024 * 1024) return null
            val payload = ByteArray(len - 8)
            var p = 0
            while (p < payload.size) {
                val n = input.read(payload, p, payload.size - p)
                if (n < 0) return null
                p += n
            }
            return Frame(Buf.readU32(header, 4), payload)
        }
    }
}
