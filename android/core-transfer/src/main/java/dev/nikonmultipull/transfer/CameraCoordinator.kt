package dev.nikonmultipull.transfer

import dev.nikonmultipull.data.AppSettings
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.data.TransferRepository
import dev.nikonmultipull.ptpip.PtpIpSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * 多相机编排器：每台相机一个 CameraActor（独立协程/连接/队列/重连），互不影响。
 * 任何一台相机断开或出错不影响其他相机；相机重新上线后由该 Actor 自动重连并继续拉取。
 */
class CameraCoordinator(
    private val scope: CoroutineScope,
    private val settingsProvider: suspend () -> AppSettings,
    private val repository: TransferRepository,
    private val storage: TransferStorage,
    private val sessionFactory: (String, Int, Int) -> PtpIpSession,
    private val onProfilesChanged: (CameraProfile) -> Unit = {},
    private val log: (String, String) -> Unit = { _, _ -> },
) {
    private val actors = ConcurrentHashMap<String, CameraActor>()
    private val _statuses = MutableStateFlow<Map<String, CameraStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, CameraStatus>> = _statuses
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs

    data class LogEntry(val at: Long, val level: String, val cameraId: String?, val message: String)

    private fun log(level: String, cameraId: String?, msg: String) {
        val e = LogEntry(System.currentTimeMillis(), level, cameraId, msg)
        _logs.value = (_logs.value + e).takeLast(1000)
        log@ run { this@CameraCoordinator.log(level, msg) }
    }

    /** 兼容旧调用（并发/轮询配置已不需要：每台相机独立串行拉取） */
    fun applySettings(@Suppress("UNUSED_PARAMETER") s: AppSettings) {}

    /** 从持久化的相机列表恢复（App 重启后调用）：已配对相机自动重连 */
    fun restore(profiles: List<CameraProfile>) {
        for (p in profiles) {
            val actor = actors.getOrPut(p.id) { newActor(p) }
            actor.start(scope)
        }
    }

    /** 添加/更新相机（发现或手动 IP） */
    fun addOrUpdate(profile: CameraProfile) {
        val existing = actors[profile.id]
        if (existing != null) {
            existing.stop()
            actors.remove(profile.id)
        }
        val actor = newActor(profile)
        actors[profile.id] = actor
        actor.start(scope)
        publish(actor.status.value)
        onProfilesChanged(profile)
    }

    /** 手动添加 IP */
    fun addManual(host: String, port: Int, name: String? = null): CameraProfile {
        val profile = CameraProfile(
            id = "manual-$host:$port", displayName = name?.ifBlank { host } ?: host, host = host, port = port,
            autoPull = true,
        )
        addOrUpdate(profile)
        return profile
    }

    /** 配对（相机需停留在「连接到计算机」配对界面）：0x952B→0x935A，成功后持久化 GUID 并进入连接循环 */
    suspend fun pair(cameraId: String): String {
        val actor = actors[cameraId] ?: throw IllegalStateException("相机不存在: $cameraId")
        val guid = actor.pair()
        onProfilesChanged(actor.profile)
        publish(actor.status.value)
        return guid
    }

    fun remove(cameraId: String) {
        actors.remove(cameraId)?.stop()
        _statuses.value = _statuses.value - cameraId
    }

    /** 丢弃某台相机队列中尚未保存的照片（相机自动发送队列 + 本地未完成记录） */
    fun discardQueue(cameraId: String): Boolean = actors[cameraId]?.discardQueue() ?: false

    /** 供 UI/服务追加一条日志 */
    fun addLog(level: String, msg: String) = log(level, null, msg)

    fun stopAll() {
        actors.values.forEach { it.stop() }
        actors.clear()
        _statuses.value = emptyMap()
    }

    private fun newActor(profile: CameraProfile): CameraActor = CameraActor(
        initialProfile = profile,
        settingsProvider = settingsProvider,
        repository = repository,
        storage = storage,
        sessionFactory = sessionFactory,
        notifier = { publish(it) },
        log = { level, msg -> log(level, profile.id, msg) },
    )

    private fun publish(status: CameraStatus) {
        _statuses.value = _statuses.value + (status.profile.id to status)
    }
}
