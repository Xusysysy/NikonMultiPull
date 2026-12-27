package dev.nikonmultipull.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/** 发现结果：mDNS（NsdManager）、TCP 扫描或手动 IP */
data class DiscoveredCamera(
    val host: String,
    val port: Int = 15740,
    val name: String,
    val serial: String? = null,
    val model: String? = null,
    val source: Source = Source.MDNS,
    val online: Boolean = true,
) {
    enum class Source { MDNS, MANUAL, TCP }
    val key: String get() = "$host:$port"
}

/**
 * 局域网发现：NsdManager mDNS（服务类型 `_ptp._tcp`，尼康 PTP/IP 实际广播以此为准），
 * 并提供手动 IP 兜底（tcpProbe 探活后加入）。
 */
class CameraDiscovery(private val context: Context) {
    private val nsd: NsdManager? by lazy { context.getSystemService(Context.NSD_SERVICE) as? NsdManager }
    private val _found = MutableStateFlow<List<DiscoveredCamera>>(emptyList())
    val found: StateFlow<List<DiscoveredCamera>> = _found
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    /** 开始扫描；结果通过 found 流累积；stop() 结束 */
    @Suppress("DEPRECATION")
    fun startScan(serviceType: String = "_ptp._tcp.") {
        val manager = nsd ?: return
        stopScan()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                // 解析服务（resolveService 一次只允许一个未完成，用串行队列由系统内部处理；失败忽略）
                try {
                    manager.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(info: NsdServiceInfo) { addResolved(info) }
                    })
                } catch (_: Exception) { }
            }
            override fun onServiceLost(service: NsdServiceInfo) {
                _found.value = _found.value.filterNot { it.name == service.serviceName }
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        runCatching { manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stopScan() {
        val l = discoveryListener ?: return
        discoveryListener = null
        runCatching { nsd?.stopServiceDiscovery(l) }
    }

    @Suppress("DEPRECATION")
    private fun addResolved(info: NsdServiceInfo) {
        val host = info.host?.hostAddress ?: return
        val txt = txtAttributes(info)
        val cam = DiscoveredCamera(
            host = host, port = info.port.takeIf { it > 0 } ?: 15740,
            name = info.serviceName,
            serial = txt["serial"] ?: txt["serialnumber"],
            model = txt["model"] ?: txt["modelname"],
            source = DiscoveredCamera.Source.MDNS,
        )
        upsert(cam)
    }

    /** 合并一条发现结果（同 host:port 覆盖） */
    fun upsert(cam: DiscoveredCamera) {
        val cur = _found.value.filterNot { it.key == cam.key } + cam
        _found.value = cur.sortedBy { it.key }
    }

    /** 手动输入 IP（兜底）：返回探活结果，成功则加入列表 */
    fun addManual(host: String, port: Int = 15740, name: String? = null): DiscoveredCamera {
        val h = host.trim()
        val cam = DiscoveredCamera(host = h, port = port, name = name?.ifBlank { h } ?: h, source = DiscoveredCamera.Source.MANUAL)
        upsert(cam)
        return cam
    }

    fun clear() { _found.value = emptyList() }

    /**
     * TCP 端口扫描发现相机（与 tools/nikon_pull.py 同策略；Z6III「连接到计算机」界面不广播 mDNS，
     * 该界面下 15740 端口开放，所以扫本机各网卡所在 /24 的 15740 即可）。
     * 第一轮超时 1s/并发 48；没扫到自动补扫一轮（1.6s/并发 24，应对 Wi-Fi 冷启动高延迟）。
     */
    suspend fun scanTcp(port: Int = 15740, timeoutMs: Int = 1000, concurrency: Int = 48): List<DiscoveredCamera> = withContext(Dispatchers.IO) {
        val own = localIpv4Addresses()
        val targets = LinkedHashSet<String>()
        for (ip in own) {
            val base = ip.substringBeforeLast('.')
            for (i in 1..254) targets.add("$base.$i")
        }
        if (targets.isEmpty()) return@withContext emptyList()
        var open = probeAll(targets, port, timeoutMs, concurrency)
        if (open.isEmpty()) open = probeAll(targets, port, maxOf(1600, timeoutMs * 16 / 10), maxOf(16, concurrency / 2))
        open.map { DiscoveredCamera(host = it, port = port, name = it, source = DiscoveredCamera.Source.TCP) }
    }

    private suspend fun probeAll(targets: Set<String>, port: Int, timeoutMs: Int, concurrency: Int): List<String> = coroutineScope {
        val sem = Semaphore(concurrency)
        val found = Collections.synchronizedList(ArrayList<String>())
        targets.map { h ->
            async {
                sem.withPermit {
                    if (tcpProbe(h, port, timeoutMs)) found.add(h)
                }
            }
        }.awaitAll()
        found.sortedBy { ip -> ip.split('.').fold(0) { acc, s -> acc * 256 + (s.toIntOrNull() ?: 0) } }
    }

    companion object {
        /** NsdServiceInfo.attributes（API 21+，key 为字节数组）→ Map */
        @Suppress("DEPRECATION")
        fun txtAttributes(info: NsdServiceInfo): Map<String, String> {
            val out = HashMap<String, String>()
            runCatching {
                val attrs = info.attributes
                for ((k, v) in attrs) {
                    val key = if (k is ByteArray) String(k) else k.toString()
                    val value = if (v is ByteArray) String(v) else v.toString()
                    out[key.lowercase()] = value
                }
            }
            return out
        }

        /** TCP 探活：host:port 是否有 PTP/IP 服务（阻塞，调用方放在 IO 线程） */
        fun tcpProbe(host: String, port: Int = 15740, timeoutMs: Int = 800): Boolean {
            return try {
                java.net.Socket().use { s -> s.connect(java.net.InetSocketAddress(host, port), timeoutMs); true }
            } catch (e: Exception) { false }
        }

        /** 本机所有网卡的 IPv4 地址（排除 loopback / link-local） */
        fun localIpv4Addresses(): List<String> {
            val out = LinkedHashSet<String>()
            runCatching {
                val ifs = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                for (ni in Collections.list(ifs)) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (addr in Collections.list(ni.inetAddresses)) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            addr.hostAddress?.let { out.add(it) }
                        }
                    }
                }
            }
            return out.toList()
        }
    }
}
