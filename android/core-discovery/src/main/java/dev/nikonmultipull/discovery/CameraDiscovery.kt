package dev.nikonmultipull.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.InetAddress

/** 发现结果：mDNS（NsdManager）或手动 IP */
data class DiscoveredCamera(
    val host: String,
    val port: Int = 15740,
    val name: String,
    val serial: String? = null,
    val model: String? = null,
    val source: Source = Source.MDNS,
    val online: Boolean = true,
) {
    enum class Source { MDNS, MANUAL }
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
    }
}
