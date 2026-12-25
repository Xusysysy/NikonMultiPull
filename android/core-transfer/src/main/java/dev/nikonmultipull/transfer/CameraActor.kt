package dev.nikonmultipull.transfer

import dev.nikonmultipull.data.AppSettings
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.data.TransferRecord
import dev.nikonmultipull.data.TransferRepository
import dev.nikonmultipull.data.TransferStatus
import dev.nikonmultipull.ptpip.ObjectInfo
import dev.nikonmultipull.ptpip.PtpErrorCode
import dev.nikonmultipull.ptpip.PtpException
import dev.nikonmultipull.ptpip.PtpIpSession
import dev.nikonmultipull.ptpip.SessionState
import dev.nikonmultipull.storage.DirectorySink
import dev.nikonmultipull.storage.DownloadInterruptedException
import dev.nikonmultipull.storage.DownloadSink
import dev.nikonmultipull.storage.Naming
import dev.nikonmultipull.storage.ResumableDownloader
import dev.nikonmultipull.storage.StorageFailedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/** 相机状态（UI 展示） */
enum class CameraRuntimeState { UNPAIRED, OFFLINE, CONNECTING, PAIRING, ONLINE, DOWNLOADING, ERROR }

data class CameraStatus(
    val profile: CameraProfile,
    val state: CameraRuntimeState = CameraRuntimeState.OFFLINE,
    val queueLength: Int = 0,
    val downloaded: Int = 0,
    val lastPhotoPath: String? = null,
    val lastError: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

/** 存储抽象：目录后端（App 外部目录/测试）或 MediaStore 后端（app 模块实现） */
interface TransferStorage {
    /**
     * 为一次下载创建 Sink，返回 Sink + 最终路径标识（媒体库 URI 或文件绝对路径）。
     * 从未成功过的下载调用此方法（内部做文件名冲突解析）；已有 finalPath 的续传用 [createSinkForExisting]。
     */
    fun createSink(profile: CameraProfile, cameraName: String, info: ObjectInfo): Pair<DownloadSink, String>

    /** 续传：沿用已有最终路径，.part 必须与上次一致 */
    fun createSinkForExisting(profile: CameraProfile, cameraName: String, info: ObjectInfo, finalPath: String): DownloadSink
}

/** 目录后端：<root>/Pictures/NikonMultiPull/<cameraName>_<serial>/<yyyy-MM-dd>/<originalName>_<cameraId>.<ext> */
class DirectoryStorage(private val rootDir: File) : TransferStorage {
    override fun createSink(profile: CameraProfile, cameraName: String, info: ObjectInfo): Pair<DownloadSink, String> {
        val relDir = Naming.relativePath(cameraName, profile.serial ?: profile.id)
        val dir = File(rootDir, relDir)
        dir.mkdirs()
        val base = Naming.buildBaseName(info.filename, profile.id)
        val (name, _) = Naming.resolveConflict(relDir, base) { candidate -> File(dir, candidate).exists() }
        val finalFile = File(dir, name)
        val part = File(dir, "$name.part")
        return DirectorySink(part, finalFile) to (relDir + name)
    }

    override fun createSinkForExisting(profile: CameraProfile, cameraName: String, info: ObjectInfo, finalPath: String): DownloadSink {
        val finalFile = File(rootDir, finalPath)
        val dir = finalFile.parentFile ?: File(rootDir, Naming.relativePath(cameraName, profile.serial ?: profile.id))
        dir.mkdirs()
        return DirectorySink(File(dir, "${finalFile.name}.part"), finalFile)
    }
}

/** 自定义输出流 Sink（供 MediaStore 等外部后端使用）：先写 .part，提交时 openFinal 拷贝并回调 onCommit */
class StreamSink(
    private val partFile: File,
    private val openFinal: () -> OutputStream,
    private val onCommit: () -> String,
) : DownloadSink {
    override fun partSize(): Long = if (partFile.exists()) partFile.length() else 0L
    override fun resetPart() { partFile.delete() }
    override fun openPartAppend(offset: Long): OutputStream {
        partFile.parentFile?.mkdirs()
        return java.io.FileOutputStream(partFile, offset > 0)
    }
    override fun commitPartToFinal(): String {
        openFinal().use { o -> partFile.inputStream().use { it.copyTo(o) } }
        return onCommit()
    }
    override fun cleanupPart() { partFile.delete() }
}

/**
 * 每台相机一个 Actor 协程：内部串行执行 连接/配对/GetEvent/GetObjectInfo/下载命令；
 * 事件轮询循环与下载队列分离；全局 Semaphore 限制同时下载数；任何一台相机断开不影响其他相机。
 */
class CameraActor(
    initialProfile: CameraProfile,
    private val settingsProvider: suspend () -> AppSettings,
    private val repository: TransferRepository,
    private val storage: TransferStorage,
    private val globalSemaphore: Semaphore,
    private val sessionFactory: (String, Int, Int) -> PtpIpSession,
    private val notifier: (CameraStatus) -> Unit = {},
    private val log: (String, String) -> Unit = { _, _ -> },
) {
    @Volatile var profile: CameraProfile = initialProfile; private set
    @Volatile private var guidHex: String? = initialProfile.guidHex
    private val _status = MutableStateFlow(CameraStatus(initialProfile))
    val status: StateFlow<CameraStatus> = _status

    private var session: PtpIpSession? = null
    private val pending = ConcurrentLinkedQueue<Int>()
    private val queued = ConcurrentHashMap.newKeySet<Int>()
    private val seenHandles = ConcurrentHashMap.newKeySet<Int>()
    private var scope: CoroutineScope? = null
    private var pollJob: Job? = null
    private var reconcileJob: Job? = null
    private var connectJob: Job? = null
    private var downloadJob: Job? = null
    private var eventJob: Job? = null
    @Volatile private var stopped = true
    @Volatile private var downloading = false
    private var downloaded = 0
    private var lastPhotoPath: String? = null
    private var lastError: String? = null

    /** 启动 Actor：已配对则自动连接并开始轮询/对账（App 重启恢复走这里） */
    fun start(parent: CoroutineScope) {
        scope = parent
        stopped = false
        if (guidHex != null && profile.paired) scheduleConnect(0, 0) else updateState(CameraRuntimeState.UNPAIRED)
    }

    /** 启动后调用：pair() 刚建立的会话直接进入在线/轮询状态（不重新握手） */
    fun resumeAfterPair() {
        val existing = session
        if (existing != null && existing.state.value == SessionState.READY) onReady(existing)
        else if (guidHex != null && profile.paired) scheduleConnect(0, 0)
    }

    fun stop() {
        stopped = true
        connectJob?.cancel(); pollJob?.cancel(); reconcileJob?.cancel(); downloadJob?.cancel(); eventJob?.cancel()
        val s = session
        session = null
        scope?.launch { runCatching { s?.disconnect() } }
        updateState(CameraRuntimeState.OFFLINE)
    }

    /**
     * PIN 配对：成功返回该相机持久化的 GUID；失败抛 PtpException(PAIRING_FAILED)。
     * 注意：pair() 之后必须调用 start(scope) 才会进入常驻在线状态（App 里由 Service 统一 start 所有相机）。
     */
    suspend fun pair(pin: String): String {
        val s = settingsProvider()
        updateState(CameraRuntimeState.PAIRING)
        val sess = sessionFactory(profile.host, profile.port, s.cameraPort)
        try {
            sess.disconnect()
            val guid = sess.connect(null, pin)
            val camName = sess.cameraName.ifBlank { profile.displayName }
            guidHex = guid
            profile = profile.copy(guidHex = guid, paired = true, displayName = camName, model = sess.cameraModel.ifBlank { profile.model }, serial = sess.cameraSerial.ifBlank { profile.serial }, lastOnlineAt = System.currentTimeMillis())
            session = sess
            lastError = null
            updateState(CameraRuntimeState.ONLINE)
            log("INFO", "配对成功 camera=$camName guid=${guid.take(8)}…（调用 start() 后进入轮询）")
            return guid
        } catch (e: PtpException) {
            runCatching { sess.disconnect() }
            lastError = e.message
            updateState(CameraRuntimeState.UNPAIRED)
            throw e
        }
    }

    /** 用已保存的 GUID 连接（无需 PIN） */
    suspend fun connectSaved() {
        val guid = guidHex ?: throw PtpException(PtpErrorCode.PAIRING_REQUIRED, "尚未配对")
        val s = settingsProvider()
        updateState(CameraRuntimeState.CONNECTING)
        val sess = sessionFactory(profile.host, profile.port, s.cameraPort)
        try {
            sess.connect(guid)
            profile = profile.copy(lastOnlineAt = System.currentTimeMillis())
            session = sess
            onReady(sess)
        } catch (e: PtpException) {
            runCatching { sess.disconnect() }
            lastError = e.message
            log("WARN", "连接失败 ${e.code}: ${e.message}")
            updateState(CameraRuntimeState.OFFLINE)
            throw e
        }
    }

    private fun onReady(sess: PtpIpSession) {
        session = sess
        lastError = null
        updateState(CameraRuntimeState.ONLINE)
        log("INFO", "会话就绪 camera=${sess.cameraName} conn=${sess.connectionNumber}")
        val sc = scope ?: return
        eventJob?.cancel()
        eventJob = sc.launch {
            // 注意：events 是 replay=64 的 SharedFlow，重连后会重放旧事件；按事件时间戳去重
            sess.events.collect { ev ->
                // 监听标准 ObjectAdded（及尼康 ObjectAddedEx）：只入队，不盲下载；未知事件仅记录
                if (ev.eventCode == dev.nikonmultipull.ptpip.Ptp.ObjectAdded || ev.eventCode == dev.nikonmultipull.ptpip.Ptp.ObjectAddedEx) {
                    ev.params.firstOrNull()?.let { enqueue(it) }
                } else {
                    log("DEBUG", "未知事件 0x${ev.eventCode.toString(16)} params=${ev.params}")
                }
            }
        }
        // 会话断开（socket 关闭）→ 状态置 OFFLINE 并退避重连
        sc.launch {
            sess.state.collect { st ->
                if (st == SessionState.DISCONNECTED && session === sess && !stopped) {
                    session = null
                    lastError = "会话断开"
                    log("WARN", "会话断开，稍后自动重连")
                    updateState(CameraRuntimeState.OFFLINE)
                    scheduleConnect(1500, 1)
                }
            }
        }
        startPolling(sess)
        startReconcile(sess)
        // 上线立即对账一次：补拉离线期间的新照片 / 续传中断文件
        sc.launch { runCatching { reconcileOnce(sess) } }
    }

    private fun startPolling(sess: PtpIpSession) {
        pollJob?.cancel()
        val sc = scope ?: return
        pollJob = sc.launch {
            while (!stopped && session === sess) {
                val s = settingsProvider()
                try { sess.pollEvents(maxOf(1500, s.pollIntervalMs * 3)) } catch (_: Exception) { /* 断线由 state 流处理 */ }
                if (session !== sess) break
                delay(s.pollIntervalMs.toLong())
            }
        }
    }

    private fun startReconcile(sess: PtpIpSession) {
        reconcileJob?.cancel()
        val sc = scope ?: return
        reconcileJob = sc.launch {
            while (!stopped && session === sess) {
                val s = settingsProvider()
                delay(s.reconcileIntervalMs.toLong())
                if (session !== sess) break
                runCatching { reconcileOnce(sess) }
            }
        }
    }

    /** 手动重试：立刻用当前会话对账一次（失败/暂停的记录会重新入队） */
    fun reconcileNow() {
        val s = session ?: return
        val sc = scope ?: return
        sc.launch { runCatching { reconcileOnce(s) } }
    }

    /** 对账：GetObjectHandles 找出 ObjectAdded 丢失/文件未写完的对象；已下载的按去重键跳过 */
    suspend fun reconcileOnce(sess: PtpIpSession) {
        val handles = runCatching { sess.getObjectHandles() }.getOrNull() ?: return
        for (h in handles) enqueue(h)
    }

    private fun enqueue(handle: Int) {
        if (!seenHandles.add(handle)) return
        if (!queued.add(handle)) return
        pending.offer(handle)
        val sc = scope
        if (sc != null && downloadJob?.isActive != true) downloadJob = sc.launch { drainDownloads() }
    }

    /** 下载队列：全局 Semaphore 限流；每相机内部串行（一个 downloadJob） */
    private suspend fun drainDownloads() {
        while (!stopped && session != null) {
            val handle = pending.poll() ?: break
            val s = settingsProvider()
            try {
                globalSemaphore.acquire()
                downloading = true
                try {
                    processHandle(handle, s)
                } finally {
                    downloading = false
                    globalSemaphore.release()
                }
            } catch (e: PtpException) {
                // 中断/断线：句柄重新入队（会话恢复后由对账再次触发）
                if (e.code == PtpErrorCode.SESSION_DISCONNECTED || e.code == PtpErrorCode.OPERATION_TIMEOUT) {
                    seenHandles.remove(handle)
                }
            } catch (e: Exception) {
                lastError = e.message
                log("ERROR", "处理句柄 $handle 失败: ${e.message}")
            } finally {
                queued.remove(handle)
            }
        }
        if (session != null && !stopped) updateState(CameraRuntimeState.ONLINE)
    }

    private suspend fun processHandle(handle: Int, s: AppSettings) {
        val sess = session ?: return
        val info = waitObjectReady(sess, handle, s) ?: run {
            lastError = "对象 $handle 长时间未就绪"
            log("WARN", lastError!!)
            val key = Naming.dedupeKey(profile.id, handle, "handle-$handle", 0)
            val existing = repository.find(key)
            if (existing == null) {
                repository.upsert(
                    TransferRecord(
                        dedupeKey = key, cameraId = profile.id, cameraName = profile.displayName, objectHandle = handle,
                        originalFilename = "handle-$handle", size = 0, status = TransferStatus.FAILED, error = "OBJECT_NOT_READY",
                    ),
                )
            }
            return
        }
        val cameraId = profile.id
        val key = Naming.dedupeKey(cameraId, handle, info.filename, info.size.toLong())
        val existing = repository.find(key)
        if (existing?.status == TransferStatus.DONE && !existing.finalPath.isNullOrBlank()) return // 去重：已下载
        val cameraName = sess.cameraName.ifBlank { profile.displayName }
        var rec = (existing ?: TransferRecord(
            dedupeKey = key, cameraId = cameraId, cameraName = cameraName, objectHandle = handle,
            originalFilename = info.filename, size = info.size.toLong(), status = TransferStatus.QUEUED,
        )).copy(status = TransferStatus.DOWNLOADING, error = null, updatedAt = System.currentTimeMillis())
        val sink: DownloadSink
        if (rec.finalPath.isNullOrBlank()) {
            val (s2, finalPath) = storage.createSink(profile, cameraName, info)
            sink = s2
            rec = rec.copy(finalPath = finalPath)
        } else {
            sink = storage.createSinkForExisting(profile, cameraName, info, rec.finalPath!!)
        }
        rec = rec.copy(tempPath = "${rec.finalPath}.part")
        repository.upsert(rec)
        updateState(CameraRuntimeState.DOWNLOADING)

        val downloader = ResumableDownloader(sink)
        try {
            // 续传关键：begin() 会给出 .part 已有字节；GetObject 的数据块经 onChunk 由其丢弃前缀并追加写入
            val existingBytes = downloader.begin(info.size.toLong())
            log("DEBUG", "下载 ${info.filename} size=${info.size} 续传偏移=$existingBytes")
            kotlinx.coroutines.runBlocking {
                sess.getObject(handle, timeoutMs = s.transferTimeoutMs) { chunk, _, _ -> downloader.onChunk(chunk) }
            }
            downloader.finish()
            val committed = downloader.commitFinal()
            rec = rec.copy(status = TransferStatus.DONE, finalPath = committed, bytes = info.size.toLong(), error = null, updatedAt = System.currentTimeMillis())
            repository.upsert(rec)
            downloaded++
            lastPhotoPath = committed
            lastError = null
            log("INFO", "下载完成 $cameraName/${info.filename} -> $committed")
            updateState(CameraRuntimeState.ONLINE)
        } catch (e: DownloadInterruptedException) {
            rec = rec.copy(status = TransferStatus.PAUSED, error = "DOWNLOAD_INTERRUPTED: ${e.message}", attempts = rec.attempts + 1, updatedAt = System.currentTimeMillis())
            repository.upsert(rec)
            lastError = rec.error
            seenHandles.remove(handle)
            log("WARN", "下载中断 ${info.filename}: ${e.message}")
            updateState(if (session != null) CameraRuntimeState.ONLINE else CameraRuntimeState.OFFLINE)
            // 断线场景：若会话已断开（相机掉线/中断注入），由 state 流负责重连；这里不抛出
        } catch (e: StorageFailedException) {
            rec = rec.copy(status = TransferStatus.FAILED, error = "STORAGE_FAILED: ${e.message}", attempts = rec.attempts + 1, updatedAt = System.currentTimeMillis())
            repository.upsert(rec)
            lastError = rec.error
            log("ERROR", lastError!!)
            updateState(CameraRuntimeState.ERROR)
        } catch (e: PtpException) {
            // SESSION_DISCONNECTED / OPERATION_TIMEOUT → PAUSED（可续传），其他 PTP 错误 → FAILED
            val st = when (e.code) {
                PtpErrorCode.SESSION_DISCONNECTED, PtpErrorCode.OPERATION_TIMEOUT -> TransferStatus.PAUSED
                else -> TransferStatus.FAILED
            }
            rec = rec.copy(status = st, error = "${e.code}: ${e.message}", attempts = rec.attempts + 1, updatedAt = System.currentTimeMillis())
            repository.upsert(rec)
            lastError = rec.error
            log("WARN", "下载失败 ${info.filename}: ${rec.error}")
            updateState(if (session != null) CameraRuntimeState.ONLINE else CameraRuntimeState.OFFLINE)
            throw e
        }
    }

    /** 先 GetObjectInfo；未就绪则退避重试（最多 objectNotReadyRetries 次），仍失败返回 null */
    private suspend fun waitObjectReady(sess: PtpIpSession, handle: Int, s: AppSettings): ObjectInfo? {
        val max = s.objectNotReadyRetries
        var i = 0
        while (i <= max) {
            if (!stopped && session === sess) {
                val info = runCatching { sess.getObjectInfo(handle) }.getOrNull()
                if (info != null) return info
            }
            if (i < max) delay((s.objectNotReadyBackoffMs.toLong() shl minOf(i, 5)).coerceAtMost(8000))
            i++
        }
        return null
    }

    private fun scheduleConnect(delayMs: Long, attempt: Int) {
        val sc = scope ?: return
        connectJob?.cancel()
        connectJob = sc.launch {
            delay(delayMs)
            if (stopped || session != null) return@launch
            updateState(CameraRuntimeState.CONNECTING)
            try {
                connectSaved()
            } catch (e: PtpException) {
                lastError = e.message
                updateState(CameraRuntimeState.OFFLINE)
                val backoff = (1000L shl minOf(attempt, 4)).coerceAtMost(10000)
                scheduleConnect(backoff, attempt + 1)
            }
        }
    }

    private fun updateState(st: CameraRuntimeState) {
        val status = CameraStatus(
            profile = profile.copy(guidHex = guidHex, paired = guidHex != null),
            state = st, queueLength = pending.size + if (downloading) 1 else 0, downloaded = downloaded,
            lastPhotoPath = lastPhotoPath, lastError = lastError,
        )
        _status.value = status
        notifier(status)
    }
}
