package dev.nikonmultipull.transfer

import dev.nikonmultipull.data.AppSettings
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.data.TransferRepository
import dev.nikonmultipull.ptpip.PtpIpSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentHashMap

/**
 * 多相机编排器：每台相机一个 CameraActor（独立协程），全局 Semaphore 限制并发下载。
 * 任何一台相机断开不影响其他相机；相机重新上线后由 Actor 自动重连 + 对账补拉。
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
    private var semaphore = Semaphore(4)
    @Volatile private var concurrency = 4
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

    /** 应用设置：并发数变化时重建 Semaphore（旧的在途下载自然结束） */
    fun applySettings(s: AppSettings) {
        if (s.downloadConcurrency != concurrency) {
            concurrency = s.downloadConcurrency
            semaphore = Semaphore(concurrency)
        }
    }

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

    /** 手动添加 IP：先探活（TCP），再加入 */
    fun addManual(host: String, port: Int, name: String? = null): CameraProfile {
        val profile = CameraProfile(
            id = "manual-$host:$port", displayName = name?.ifBlank { host } ?: host, host = host, port = port,
            autoPull = true,
        )
        addOrUpdate(profile)
        return profile
    }

    /** PIN 配对：成功后持久化 GUID 并进入在线/轮询状态 */
    suspend fun pair(cameraId: String, pin: String): String {
        val actor = actors[cameraId] ?: throw IllegalStateException("相机不存在: $cameraId")
        val guid = actor.pair(pin)
        actor.resumeAfterPair()
        onProfilesChanged(actor.profile)
        publish(actor.status.value)
        return guid
    }

    fun setAutoPull(cameraId: String, enabled: Boolean) {
        val actor = actors[cameraId] ?: return
        val p = actor.profile.copy(autoPull = enabled)
        onProfilesChanged(p)
    }

    fun remove(cameraId: String) {
        actors.remove(cameraId)?.stop()
        _statuses.value = _statuses.value - cameraId
    }

    /** 手动重试一条失败/暂停记录 */
    suspend fun retryRecord(dedupeKey: String): Boolean {
        val rec = repository.find(dedupeKey) ?: return false
        repository.requeue(dedupeKey)
        val actor = actors[rec.cameraId] ?: return false
        actor.reconcileNow()
        return true
    }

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
        globalSemaphore = semaphore,
        sessionFactory = sessionFactory,
        notifier = { publish(it) },
        log = { level, msg -> log(level, profile.id, msg) },
    )

    private fun publish(status: CameraStatus) {
        _statuses.value = _statuses.value + (status.profile.id to status)
    }
}
