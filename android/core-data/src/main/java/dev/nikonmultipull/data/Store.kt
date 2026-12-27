package dev.nikonmultipull.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** AppSettings：轮询间隔、全局并发、目标目录、日志级别（DataStore 持久化） */
data class AppSettings(
    val pollIntervalMs: Int = 500,
    val reconcileIntervalMs: Int = 30000,
    val downloadConcurrency: Int = 4,
    val saveDir: String = "Pictures/NikonMultiPull",
    val logLevel: String = "INFO",
    val cameraPort: Int = 15740,
    val objectNotReadyRetries: Int = 6,
    val objectNotReadyBackoffMs: Int = 400,
    val transferTimeoutMs: Int = 120000,
    val chunkBytes: Int = 1024 * 1024,
    val autoPullDefault: Boolean = true,
    /** 多机照片传到同一个文件夹：忽略机器与日期差异，全部平铺到 Pictures/NikonMultiPull/ */
    val singleFolder: Boolean = false,
)

/** CameraProfile：id、显示名、IP、序列号/型号、GUID、配对状态、最后在线时间、自动拉取开关 */
data class CameraProfile(
    val id: String,
    val displayName: String,
    val host: String,
    val port: Int = 15740,
    val serial: String? = null,
    val model: String? = null,
    val guidHex: String? = null,
    val paired: Boolean = false,
    val lastOnlineAt: Long = 0,
    val autoPull: Boolean = true,
)

enum class TransferStatus { QUEUED, DOWNLOADING, PAUSED, DONE, FAILED }

/** TransferRecord：cameraId、objectHandle、原始文件名、大小、状态、临时路径、最终路径、去重键、重试次数、错误信息 */
data class TransferRecord(
    val dedupeKey: String,
    val cameraId: String,
    val cameraName: String,
    val objectHandle: Int,
    val originalFilename: String,
    val size: Long,
    val bytes: Long = 0,
    val status: TransferStatus = TransferStatus.QUEUED,
    val tempPath: String? = null,
    val finalPath: String? = null,
    val sha256: String? = null,
    val attempts: Int = 0,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

private val Context.dataStore by preferencesDataStore(name = "nikonmultipull_settings")
private val Context.cameraStore by preferencesDataStore(name = "nikonmultipull_cameras")

object SettingsKeys {
    val poll = intPreferencesKey("poll_interval_ms")
    val reconcile = intPreferencesKey("reconcile_interval_ms")
    val concurrency = intPreferencesKey("download_concurrency")
    val saveDir = stringPreferencesKey("save_dir")
    val logLevel = stringPreferencesKey("log_level")
    val port = intPreferencesKey("camera_port")
    val retries = intPreferencesKey("object_not_ready_retries")
    val backoff = intPreferencesKey("object_not_ready_backoff_ms")
    val timeout = intPreferencesKey("transfer_timeout_ms")
    val autoPull = booleanPreferencesKey("auto_pull_default")
    val singleFolder = booleanPreferencesKey("single_folder")
}

class SettingsRepository(private val context: Context) {
    val settings: Flow<AppSettings> = context.dataStore.data.map { p ->
        val d = AppSettings()
        AppSettings(
            pollIntervalMs = p[SettingsKeys.poll] ?: d.pollIntervalMs,
            reconcileIntervalMs = p[SettingsKeys.reconcile] ?: d.reconcileIntervalMs,
            downloadConcurrency = p[SettingsKeys.concurrency] ?: d.downloadConcurrency,
            saveDir = p[SettingsKeys.saveDir] ?: d.saveDir,
            logLevel = p[SettingsKeys.logLevel] ?: d.logLevel,
            cameraPort = p[SettingsKeys.port] ?: d.cameraPort,
            objectNotReadyRetries = p[SettingsKeys.retries] ?: d.objectNotReadyRetries,
            objectNotReadyBackoffMs = p[SettingsKeys.backoff] ?: d.objectNotReadyBackoffMs,
            transferTimeoutMs = p[SettingsKeys.timeout] ?: d.transferTimeoutMs,
            autoPullDefault = p[SettingsKeys.autoPull] ?: d.autoPullDefault,
            singleFolder = p[SettingsKeys.singleFolder] ?: d.singleFolder,
        )
    }

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(t: (AppSettings) -> AppSettings) {
        val cur = current()
        val n = t(cur)
        context.dataStore.edit { p ->
            p[SettingsKeys.poll] = n.pollIntervalMs
            p[SettingsKeys.reconcile] = n.reconcileIntervalMs
            p[SettingsKeys.concurrency] = n.downloadConcurrency
            p[SettingsKeys.saveDir] = n.saveDir
            p[SettingsKeys.logLevel] = n.logLevel
            p[SettingsKeys.port] = n.cameraPort
            p[SettingsKeys.retries] = n.objectNotReadyRetries
            p[SettingsKeys.backoff] = n.objectNotReadyBackoffMs
            p[SettingsKeys.timeout] = n.transferTimeoutMs
            p[SettingsKeys.autoPull] = n.autoPullDefault
            p[SettingsKeys.singleFolder] = n.singleFolder
        }
    }
}

/**
 * 相机配置与 GUID 持久化（DataStore Preferences，JSON 编码；避免 Room 的 schema 迁移成本）。
 * GUID 一旦配对成功就保存，之后重连直接使用，不再随机生成。
 */
class CameraProfileStore(private val context: Context) {
    private val key = stringPreferencesKey("profiles_json")

    val profiles: Flow<List<CameraProfile>> = context.cameraStore.data.map { p -> decode(p[key]) }

    suspend fun all(): List<CameraProfile> = profiles.first()

    suspend fun upsert(profile: CameraProfile) {
        context.cameraStore.edit { p ->
            val list = decode(p[key]).filterNot { it.id == profile.id } + profile
            p[key] = encode(list)
        }
    }

    suspend fun remove(id: String) {
        context.cameraStore.edit { p ->
            p[key] = encode(decode(p[key]).filterNot { it.id == id })
        }
    }

    companion object {
        fun encode(list: List<CameraProfile>): String {
            val arr = kotlinx.serialization.json.JsonArray(list.map { toJson(it) })
            return arr.toString()
        }
        fun decode(s: String?): List<CameraProfile> {
            if (s.isNullOrBlank()) return emptyList()
            return runCatching {
                (kotlinx.serialization.json.Json.parseToJsonElement(s) as kotlinx.serialization.json.JsonArray).map { fromJson(it as kotlinx.serialization.json.JsonObject) }
            }.getOrDefault(emptyList())
        }
        private fun toJson(c: CameraProfile) = kotlinx.serialization.json.buildJsonObject {
            put("id", kotlinx.serialization.json.JsonPrimitive(c.id))
            put("displayName", kotlinx.serialization.json.JsonPrimitive(c.displayName))
            put("host", kotlinx.serialization.json.JsonPrimitive(c.host))
            put("port", kotlinx.serialization.json.JsonPrimitive(c.port))
            put("serial", kotlinx.serialization.json.JsonPrimitive(c.serial ?: ""))
            put("model", kotlinx.serialization.json.JsonPrimitive(c.model ?: ""))
            put("guidHex", kotlinx.serialization.json.JsonPrimitive(c.guidHex ?: ""))
            put("paired", kotlinx.serialization.json.JsonPrimitive(c.paired))
            put("lastOnlineAt", kotlinx.serialization.json.JsonPrimitive(c.lastOnlineAt))
            put("autoPull", kotlinx.serialization.json.JsonPrimitive(c.autoPull))
        }
        private fun fromJson(o: kotlinx.serialization.json.JsonObject): CameraProfile {
            fun str(k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: ""
            fun long(k: String) = str(k).toLongOrNull() ?: 0L
            fun bool(k: String) = str(k) == "true"
            return CameraProfile(
                id = str("id"), displayName = str("displayName"), host = str("host"),
                port = str("port").toIntOrNull() ?: 15740,
                serial = str("serial").ifEmpty { null }, model = str("model").ifEmpty { null },
                guidHex = str("guidHex").ifEmpty { null }, paired = bool("paired"),
                lastOnlineAt = long("lastOnlineAt"), autoPull = bool("autoPull"),
            )
        }
        private val kotlinx.serialization.json.JsonPrimitive.contentOrNull: String?
            get() = runCatching { content }.getOrNull()
    }
}
