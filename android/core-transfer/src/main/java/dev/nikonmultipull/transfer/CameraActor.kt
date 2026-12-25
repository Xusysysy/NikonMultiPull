package dev.nikonmultipull.transfer

import dev.nikonmultipull.data.AppSettings
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.data.TransferRecord
import dev.nikonmultipull.data.TransferRepository
import dev.nikonmultipull.data.TransferStatus
import dev.nikonmultipull.ptpip.NextTransferRecord
import dev.nikonmultipull.ptpip.ObjectInfo
import dev.nikonmultipull.ptpip.Ptp
import dev.nikonmultipull.ptpip.PtpErrorCode
import dev.nikonmultipull.ptpip.PtpException
import dev.nikonmultipull.ptpip.PtpIpSession
import dev.nikonmultipull.ptpip.SessionState
import dev.nikonmultipull.storage.DirectorySink
import dev.nikonmultipull.storage.DownloadSink
import dev.nikonmultipull.storage.Naming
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

/** 存储抽象：目录后端（测试/App 外部目录）或 MediaStore 后端（app 模块实现） */
interface TransferStorage {
    /** 新下载：内部做文件名冲突解析，返回 Sink + 最终路径标识（MediaStore 相对路径或文件绝对路径） */
    fun createSink(profile: CameraProfile, cameraName: String, info: ObjectInfo): Pair<DownloadSink, String>

    /** 续传：沿用已有最终路径，.part 必须与上次一致 */
    fun createSinkForExisting(profile: CameraProfile, cameraName: String, info: ObjectInfo, finalPath: String): DownloadSink
}

/** 目录后端：<root>/Pictures/NikonMultiPull/<相机名>_<序列号>/<yyyy-MM-dd>/<原文件名>_<cameraId>.<ext> */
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

/**
 * 每台相机一个 Actor 协程（适配实测 Z6III "连接到计算机" + 自动发送 协议）：
 *  - 连接：InitCommandRequest(持久化 GUID) → 事件通道 → OpenSession
 *  - 配对：0x952B → 0x935A(0x2001)（PIN 只在相机屏幕显示，不经网络传输）
 *  - 下载：ObjectAdded(0x4002) 事件 / 0x90C7 轮询 → 0x9010 NEXT_TRANSFER(0x2001) 取队列 →
 *          0x1008 GetObjectInfo(未就绪退避重试) → 0x101B GetPartialObject 按偏移分块 → .part 续传 → 提交
 *  - 同一相机命令串行（Session.op 内部串行）、不同相机独立协程；全局 Semaphore 限制并发下载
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
    private val pendingHints = java.util.concurrent.atomic.AtomicInteger(0)
    private val retryHandles = ConcurrentLinkedQueue<Int>()
    private val seenHandles = ConcurrentHashMap.newKeySet<Int>()
    private var scope: CoroutineScope? = null
    private var eventJob: Job? = null
    private var pollJob: Job? = null
    private var connectJob: Job? = null
    private var workerJob: Job? = null
    @Volatile private var stopped = true
    private val kickLock = Any()
    @Volatile private var workerRunning = false
    private var downloaded = 0
    private var lastPhotoPath: String? = null
    private var lastError: String? = null

    /** 启动 Actor：已配对则自动连接（App 重启恢复走这里）；首次需 UI 调 pair() */
    fun start(parent: CoroutineScope) {
        scope = parent
        stopped = false
        if (guidHex != null && profile.paired) scheduleConnect(0, 0) else updateState(CameraRuntimeState.UNPAIRED)
    }

    fun stop() {
        stopped = true
        connectJob?.cancel(); pollJob?.cancel(); eventJob?.cancel(); workerJob?.cancel()
        val s = session
        session = null
        scope?.launch { runCatching { s?.close() } }
        updateState(CameraRuntimeState.OFFLINE)
    }

    /**
     * 首次配对（相机需停留在「连接到计算机」配对界面）：
     * 新 GUID → 0x952B → 0x935A(0x2001) → 相机记住 GUID → 立即用该 GUID 连接。
     */
    suspend fun pair(): String {
        val s = settingsProvider()
        updateState(CameraRuntimeState.PAIRING)
        val newGuid = PtpIpSession.randomGuidHex()
        val sess = sessionFactory(profile.host, profile.port, s.cameraPort)
        try {
            sess.pair(newGuid)
            val camName = sess.cameraName.ifBlank { profile.displayName }
            guidHex = newGuid
            profile = profile.copy(
                guidHex = newGuid, paired = true, displayName = camName,
                model = camName.ifBlank { profile.model }, lastOnlineAt = System.currentTimeMillis(),
            )
            log("INFO", "配对成功 camera=$camName guid=${newGuid.take(8)}…")
            // 配对完成后相机可能短暂拒绝连接，稍等再连
            delay(500)
            connectSaved()
            return newGuid
        } catch (e: PtpException) {
            runCatching { sess.close() }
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
            onReady(sess)
        } catch (e: PtpException) {
            runCatching { sess.close() }
            lastError = e.message
            log("WARN", "连接失败 ${e.code}: ${e.message}")
            updateState(CameraRuntimeState.OFFLINE)
            throw e
        }
    }

    private suspend fun onReady(sess: PtpIpSession) {
        session = sess
        lastError = null
        updateState(CameraRuntimeState.ONLINE)
        log("INFO", "会话就绪 camera=${sess.cameraName} conn=${sess.connectionNumber}")
        val sc = scope ?: return
        eventJob?.cancel()
        eventJob = sc.launch {
            sess.events.collect { ev ->
                if (ev.eventCode == Ptp.ObjectAdded) {
                    val h = ev.params.firstOrNull()
                    if (h != null) enqueueHandle(h)
                } else {
                    log("DEBUG", "事件 0x${ev.eventCode.toString(16)} params=${ev.params}")
                }
            }
        }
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
        // 断线恢复补拉：若存在未完成（PAUSED/DOWNLOADING）记录，重连后主动取一次自动发送队列
        // （相机重连后不一定重发 ObjectAdded；队列里若仍有未完成项，0x9010 会直接返回）
        val hasPending = runCatching {
            repository.all().any { it.cameraId == profile.id && (it.status == TransferStatus.PAUSED || it.status == TransferStatus.DOWNLOADING) }
        }.getOrDefault(false)
        if (hasPending) {
            log("INFO", "检测到未完成下载记录，重连后主动查询相机自动发送队列")
            pendingHints.incrementAndGet()
            updateState(_status.value.state)
        }
        kickWorker()
    }

    /** 0x90C7 GetEvent 轮询（事件也可能只从该通道到达；与事件通道重复时按 handle 去重） */
    private fun startPolling(sess: PtpIpSession) {
        pollJob?.cancel()
        val sc = scope ?: return
        pollJob = sc.launch {
            while (!stopped && session === sess) {
                val s = settingsProvider()
                try {
                    for (ev in sess.pollEvents()) {
                        if (ev.eventCode == Ptp.ObjectAdded) enqueueHandle(ev.param)
                        else log("DEBUG", "轮询事件 0x${ev.eventCode.toString(16)} param=${ev.param}")
                    }
                } catch (_: Exception) { /* 断线由 state 流处理 */ }
                if (session !== sess) break
                delay(s.pollIntervalMs.toLong())
            }
        }
    }

    private fun enqueueHandle(handle: Int) {
        if (!seenHandles.add(handle)) return
        pendingHints.incrementAndGet()
        updateState(_status.value.state)
        kickWorker()
    }

    fun reconcileNow() { kickWorker() }

    private fun kickWorker() {
        val sc = scope ?: return
        synchronized(kickLock) {
            if (workerRunning) return
            workerRunning = true
        }
        workerJob = sc.launch {
            try {
                drainQueue()
            } finally {
                synchronized(kickLock) { workerRunning = false }
                // 防止丢失唤醒：worker 退出瞬间若又有新提示/重试，立即重新拉起
                if (!stopped && session != null && (pendingHints.get() > 0 || retryHandles.isNotEmpty())) kickWorker()
            }
        }
    }

    /** 下载 worker：按 ObjectAdded 提示调用 0x9010 取队列项；或处理手动重试 */
    private suspend fun drainQueue() {
        while (!stopped && session != null) {
            val sess = session ?: break
            if (retryHandles.isNotEmpty()) {
                val h = retryHandles.poll()
                globalSemaphore.acquire()
                try { processHandle(h, null) } catch (e: Exception) {
                    lastError = e.message
                    log("WARN", "重试 handle 0x${h.toString(16)} 失败: ${e.message}")
                } finally { globalSemaphore.release() }
                continue
            }
            if (pendingHints.get() <= 0) break
            pendingHints.decrementAndGet()
            updateState(_status.value.state)
            val rec: NextTransferRecord? = try {
                sess.nextTransfer(timeoutMs = 60000)
            } catch (e: PtpException) {
                log("WARN", "0x9010 失败: ${e.message}")
                if (e.code == PtpErrorCode.SESSION_DISCONNECTED) break
                continue
            }
            if (rec == null) { log("DEBUG", "0x9010 未取到队列项（相机忙/空）"); continue }
            log("INFO", "自动发送队列: ${rec.path} (handle=0x${rec.handle.toString(16)}, ${rec.size}B)")
            globalSemaphore.acquire()
            try {
                processHandle(rec.handle, rec)
            } catch (e: Exception) {
                lastError = e.message
                log("WARN", "下载 ${rec.path} 失败: ${e.message}")
                if (session !== sess) break
            } finally { globalSemaphore.release() }
        }
        if (session != null && !stopped) updateState(CameraRuntimeState.ONLINE)
    }

    /** 手动重试：在当前会话仍可读该 handle 时重新下载（失败/暂停的记录） */
    fun retryHandle(handle: Int) {
        if (session == null) return
        seenHandles.remove(handle)
        if (!retryHandles.contains(handle)) retryHandles.add(handle)
        kickWorker()
    }

    /** 处理一个已解锁的 handle：GetObjectInfo(重试) → 去重 → 0x101B 分块 + .part 续传 → 提交 */
    private suspend fun processHandle(handle: Int, queueRec: NextTransferRecord?) {
        val sess = session ?: return
        val s = settingsProvider()
        // 1) GetObjectInfo（未就绪退避重试）
        val info = waitObjectReady(sess, handle, s)
        if (info == null) {
            lastError = "对象 $handle 长时间未就绪"
            log("WARN", lastError!!)
            val name = queueRec?.filename ?: "handle-$handle"
            val key = Naming.dedupeKey(profile.id, handle, name, queueRec?.size ?: 0)
            if (repository.find(key) == null) {
                repository.upsert(
                    TransferRecord(
                        dedupeKey = key, cameraId = profile.id, cameraName = profile.displayName, objectHandle = handle,
                        originalFilename = name, size = queueRec?.size ?: 0, status = TransferStatus.FAILED, error = "OBJECT_NOT_READY",
                    ),
                )
            }
            return
        }
        val filename = info.filename.ifBlank { queueRec?.filename ?: "handle-$handle" }
        val size = if (info.size > 0) info.size.toLong() else (queueRec?.size ?: 0L)
        val cameraId = profile.id
        val key = Naming.dedupeKey(cameraId, handle, filename, size)
        val existing = repository.find(key)
        if (existing?.status == TransferStatus.DONE && !existing.finalPath.isNullOrBlank()) return // 去重：已下载
        val cameraName = sess.cameraName.ifBlank { profile.displayName }
        var rec = (existing ?: TransferRecord(
            dedupeKey = key, cameraId = cameraId, cameraName = cameraName, objectHandle = handle,
            originalFilename = filename, size = size, status = TransferStatus.QUEUED,
        )).copy(status = TransferStatus.DOWNLOADING, error = null, updatedAt = System.currentTimeMillis())
        val objectInfo = ObjectInfo(info.storageId, info.objectFormat, size.toInt(), info.imageWidth, info.imageHeight, info.parentObject, filename)
        val sink: DownloadSink
        if (rec.finalPath.isNullOrBlank()) {
            val (sink2, finalPath) = storage.createSink(profile, cameraName, objectInfo)
            sink = sink2
            rec = rec.copy(finalPath = finalPath)
        } else {
            sink = storage.createSinkForExisting(profile, cameraName, objectInfo, rec.finalPath!!)
        }
        rec = rec.copy(tempPath = "${rec.finalPath}.part", size = size)
        repository.upsert(rec)
        updateState(CameraRuntimeState.DOWNLOADING)

        try {
            val existingBytes = sink.partSize().coerceIn(0L, size)
            if (sink.partSize() > size) sink.resetPart()
            var offset = if (sink.partSize() > size) 0L else existingBytes
            if (offset < size) {
                val out: OutputStream = sink.openPartAppend(offset)
                try {
                    while (offset < size) {
                        if (stopped || session !== sess) throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "会话已断开")
                        val want = minOf(s.chunkBytes.toLong(), size - offset).toInt()
                        val chunk = sess.getPartialObject(handle, offset.toInt(), want, timeoutMs = s.transferTimeoutMs)
                        if (chunk.isEmpty()) throw PtpException(PtpErrorCode.DOWNLOAD_INTERRUPTED, "GetPartialObject 返回空数据")
                        out.write(chunk)
                        offset += chunk.size
                        rec = rec.copy(bytes = offset, updatedAt = System.currentTimeMillis())
                        updateProgress(rec)
                    }
                    out.flush()
                } finally {
                    runCatching { out.close() }
                }
            }
            if (offset != size) throw PtpException(PtpErrorCode.DOWNLOAD_INTERRUPTED, "数据长度不符：期望 $size 实得 $offset")
            val committed = try {
                sink.commitPartToFinal()
            } catch (e: StorageFailedException) {
                throw e
            } catch (e: Exception) {
                throw StorageFailedException("提交最终文件失败: ${e.message}", e)
            } finally {
                runCatching { sink.cleanupPart() }
            }
            rec = rec.copy(status = TransferStatus.DONE, finalPath = committed, bytes = size, error = null, updatedAt = System.currentTimeMillis())
            repository.upsert(rec)
            downloaded++
            lastPhotoPath = committed
            lastError = null
            log("INFO", "下载完成 $cameraName/$filename -> $committed")
            updateState(CameraRuntimeState.ONLINE)
        } catch (e: StorageFailedException) {
            rec = rec.copy(status = TransferStatus.FAILED, error = "STORAGE_FAILED: ${e.message}", attempts = rec.attempts + 1, updatedAt = System.currentTimeMillis())
            repository.upsert(rec)
            lastError = rec.error
            log("ERROR", lastError!!)
            updateState(CameraRuntimeState.ERROR)
        } catch (e: PtpException) {
            val st = when (e.code) {
                PtpErrorCode.SESSION_DISCONNECTED, PtpErrorCode.OPERATION_TIMEOUT, PtpErrorCode.DOWNLOAD_INTERRUPTED -> TransferStatus.PAUSED
                else -> TransferStatus.FAILED
            }
            rec = rec.copy(status = st, error = "${e.code}: ${e.message}", attempts = rec.attempts + 1, updatedAt = System.currentTimeMillis())
            repository.upsert(rec)
            lastError = rec.error
            log("WARN", "下载失败 $filename: ${rec.error}")
            seenHandles.remove(handle) // 允许后续再次入队重试
            updateState(if (session != null) CameraRuntimeState.ONLINE else CameraRuntimeState.OFFLINE)
        }
    }

    private fun updateProgress(rec: TransferRecord) { /* Room 更新由上层按需节流；此处保持简单 */ }

    /** GetObjectInfo 未就绪退避重试 */
    private suspend fun waitObjectReady(sess: PtpIpSession, handle: Int, s: AppSettings): ObjectInfo? {
        val max = s.objectNotReadyRetries
        var i = 0
        while (i <= max) {
            if (stopped || session !== sess) return null
            val info = runCatching { sess.getObjectInfo(handle) }.getOrNull()
            if (info != null) return info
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
            state = st, queueLength = pendingHints.get() + retryHandles.size, downloaded = downloaded,
            lastPhotoPath = lastPhotoPath, lastError = lastError,
        )
        _status.value = status
        notifier(status)
    }
}
