package dev.nikonmultipull.transfer

import dev.nikonmultipull.data.AppSettings
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.data.TransferRecord
import dev.nikonmultipull.data.TransferRepository
import dev.nikonmultipull.data.TransferStatus
import dev.nikonmultipull.ptpip.NextTransferRecord
import dev.nikonmultipull.ptpip.ObjectInfo
import dev.nikonmultipull.ptpip.PtpErrorCode
import dev.nikonmultipull.ptpip.PtpException
import dev.nikonmultipull.ptpip.PtpIpSession
import dev.nikonmultipull.storage.DirectorySink
import dev.nikonmultipull.storage.DownloadSink
import dev.nikonmultipull.storage.Naming
import dev.nikonmultipull.storage.StorageFailedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 相机运行状态（UI 展示） */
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
 * 每台相机一个 Actor 协程（与桌面端 / tools/nikon_pull.py 同一套实测模型，Z6III「连接到计算机」+ 自动发送）：
 *  - 连接：InitCommandRequest(持久化 GUID) → 事件通道 → OpenSession
 *  - 配对：0x952B → 0x935A(0x2001)（PIN 只在相机屏幕显示，不经网络传输）
 *  - 下载：连接就绪后一直挂起 `0x9010 NEXT_TRANSFER(0x2001)`（相机有文件入队才回复，与官方 WTU 一致，
 *          不依赖 ObjectAdded 事件）→ 0x1008 GetObjectInfo(未就绪退避) → 0x101B 分块 → .part 断点续传
 *  - 断线（含相机掉电/休眠）：TCP keepalive 发现失效 → 关闭旧会话 → 退避重连（无限重试）；
 *          重连后再次挂起 0x9010，相机重新入队 → 按 .part 偏移续传
 *  - 多机：每台相机独立 Actor/连接/队列；一台掉线或出错不影响其它相机
 */
class CameraActor(
    initialProfile: CameraProfile,
    private val settingsProvider: suspend () -> AppSettings,
    private val repository: TransferRepository,
    private val storage: TransferStorage,
    private val sessionFactory: (String, Int, Int) -> PtpIpSession,
    private val notifier: (CameraStatus) -> Unit = {},
    private val log: (String, String) -> Unit = { _, _ -> },
) {
    @Volatile var profile: CameraProfile = initialProfile
        private set
    @Volatile private var guidHex: String? = initialProfile.guidHex
    private val _status = MutableStateFlow(CameraStatus(initialProfile))
    val status: StateFlow<CameraStatus> = _status

    private var session: PtpIpSession? = null
    private var scope: CoroutineScope? = null
    private var loopJob: Job? = null
    @Volatile private var stopped = true
    @Volatile private var backoffIdx = 0
    @Volatile private var downloading = false
    private var downloaded = 0
    private var lastPhotoPath: String? = null
    private var lastError: String? = null
    private val pairing = AtomicBoolean(false)

    /** 启动 Actor：已配对则进入连接/重连循环；首次需 UI 调 pair() */
    fun start(parent: CoroutineScope) {
        scope = parent
        if (pairing.get()) return
        stopped = false
        if (guidHex != null && profile.paired) kickLoop() else updateState(CameraRuntimeState.UNPAIRED)
    }

    fun stop() {
        stopped = true
        loopJob?.cancel()
        val s = session
        session = null
        scope?.launch { runCatching { s?.close() } }
        updateState(CameraRuntimeState.OFFLINE)
    }

    private fun kickLoop() {
        if (stopped || loopJob?.isActive == true) return
        val sc = scope ?: return
        loopJob = sc.launch { runLoop() }
    }

    /** 首次配对（相机需停留在「连接到计算机」配对界面）：0x952B → 0x935A(0x2001)，成功后进入连接循环 */
    suspend fun pair(): String {
        pairing.set(true)
        updateState(CameraRuntimeState.PAIRING)
        val newGuid = PtpIpSession.randomGuidHex()
        val s = settingsProvider()
        val sess = sessionFactory(profile.host, profile.port, s.cameraPort)
        try {
            withContext(Dispatchers.IO) { sess.pair(newGuid) } // 网络 I/O 不放在调用方线程（Android 主线程禁止阻塞网络）
            val camName = sess.cameraName.ifBlank { profile.displayName }
            guidHex = newGuid
            profile = profile.copy(
                guidHex = newGuid, paired = true, displayName = camName,
                model = camName.ifBlank { profile.model }, lastOnlineAt = System.currentTimeMillis(),
            )
            log("INFO", "配对成功 camera=$camName guid=${newGuid.take(8)}…（请在相机屏幕按 OK 确认「配对完成」）")
            pairing.set(false)
            stopped = false
            backoffIdx = 0
            kickLoop()
            return newGuid
        } catch (e: Exception) {
            pairing.set(false)
            runCatching { sess.close() }
            lastError = e.message
            updateState(CameraRuntimeState.UNPAIRED)
            throw e
        }
    }

    /** 主循环：连接 → 挂起 0x9010 服务队列 → 断开/失败 → 退避重连（无限，直到 stop） */
    private suspend fun runLoop() {
        while (!stopped) {
            val s = settingsProvider()
            updateState(CameraRuntimeState.CONNECTING)
            val guid = guidHex
            if (guid == null) { updateState(CameraRuntimeState.UNPAIRED); return }
            val sess = sessionFactory(profile.host, profile.port, s.cameraPort)
            var connected = false
            try {
                withContext(Dispatchers.IO) { sess.connect(guid) }
                if (stopped) { runCatching { sess.close() }; return }
                connected = true
                session = sess
                profile = profile.copy(lastOnlineAt = System.currentTimeMillis())
                backoffIdx = 0
                lastError = null
                updateState(CameraRuntimeState.ONLINE)
                log("INFO", "已连接 ${sess.cameraName}（GUID ${guid.take(8)}…）")
                serve(sess, s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!stopped) { lastError = e.message ?: e.javaClass.simpleName; log("WARN", "会话结束: $lastError") }
            } finally {
                if (session === sess) session = null
                runCatching { sess.close() }
            }
            if (stopped) return
            downloading = false
            updateState(CameraRuntimeState.OFFLINE)
            val delays = listOf(1000L, 2000L, 5000L, 10000L)
            val d = delays[minOf(backoffIdx++, delays.size - 1)]
            log("INFO", "${if (connected) "会话断开" else "连接失败"}（${lastError ?: ""}），${d}ms 后重试")
            delay(d)
        }
    }

    /** 会话就绪后一直挂起 0x9010 NEXT_TRANSFER；相机给出文件就下载（会话失步/断开抛异常 → 重连） */
    private suspend fun serve(sess: PtpIpSession, s: AppSettings) {
        while (!stopped && session === sess) {
            val rec = sess.nextTransfer(timeoutMs = NEXT_TRANSFER_IDLE_MS) // 失败/超时抛 PtpException → runLoop 重连
            if (rec == null) { delay(500); continue } // DeviceBusy：队列暂空，稍后再挂起
            log("INFO", "自动发送队列：${rec.path}（handle=0x${rec.handle.toString(16)}，${rec.size} 字节）")
            downloading = true
            updateState(CameraRuntimeState.DOWNLOADING)
            try {
                download(sess, rec, s)
            } catch (e: PtpException) {
                log("WARN", "下载 ${rec.path} 失败: ${e.code} ${e.message}")
                // 会话失步/断开：不能在同一会话继续发命令（相机会复位连接），抛给 runLoop 重连后续传
                if (e.code == PtpErrorCode.SESSION_DISCONNECTED || e.code == PtpErrorCode.OPERATION_TIMEOUT || e.code == PtpErrorCode.DOWNLOAD_INTERRUPTED) throw e
            } finally {
                downloading = false
            }
            if (session === sess && !stopped) updateState(CameraRuntimeState.ONLINE)
        }
    }

    /** 按队列记录下载：GetObjectInfo(未就绪退避) → 去重 → 0x101B 分块 + .part 续传 → 提交 */
    private suspend fun download(sess: PtpIpSession, qrec: NextTransferRecord, s: AppSettings) {
        val handle = qrec.handle
        var info: ObjectInfo? = null
        var i = 0
        while (i <= s.objectNotReadyRetries) {
            if (stopped || session !== sess) throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "会话已断开")
            info = sess.getObjectInfo(handle) // SESSION_DISCONNECTED / OPERATION_TIMEOUT 直接抛出
            if (info != null) break
            if (i < s.objectNotReadyRetries) delay(minOf(8000L, s.objectNotReadyBackoffMs.toLong() shl minOf(i, 5)))
            i++
        }
        if (info == null) {
            val name = qrec.filename
            val key = Naming.dedupeKey(profile.id, handle, name, qrec.size)
            if (repository.find(key) == null) {
                repository.upsert(
                    TransferRecord(
                        dedupeKey = key, cameraId = profile.id, cameraName = profile.displayName, objectHandle = handle,
                        originalFilename = name, size = qrec.size, status = TransferStatus.FAILED, error = "OBJECT_NOT_READY",
                    ),
                )
            }
            lastError = "对象长时间未就绪"
            log("WARN", lastError!!)
            return
        }
        val filename = info.filename.ifBlank { qrec.filename }
        val size = if (info.size > 0) info.size.toLong() else qrec.size
        val cameraId = profile.id
        val key = Naming.dedupeKey(cameraId, handle, filename, size)
        val existing = repository.find(key)
        if (existing?.status == TransferStatus.DONE && !existing.finalPath.isNullOrBlank()) {
            log("DEBUG", "去重：已下载 $filename")
            return
        }
        val cameraName = sess.cameraName.ifBlank { profile.displayName }
        var rec = (existing ?: TransferRecord(
            dedupeKey = key, cameraId = cameraId, cameraName = cameraName, objectHandle = handle,
            originalFilename = filename, size = size, status = TransferStatus.QUEUED,
        )).copy(status = TransferStatus.DOWNLOADING, error = null, originalFilename = filename, size = size, updatedAt = System.currentTimeMillis())
        val objectInfo = ObjectInfo(info.storageId, info.objectFormat, size.toInt(), info.imageWidth, info.imageHeight, info.parentObject, filename)
        val sink: DownloadSink
        if (rec.finalPath.isNullOrBlank()) {
            val (sink2, finalPath) = storage.createSink(profile, cameraName, objectInfo)
            sink = sink2
            rec = rec.copy(finalPath = finalPath)
        } else {
            sink = storage.createSinkForExisting(profile, cameraName, objectInfo, rec.finalPath!!)
        }
        rec = rec.copy(tempPath = "${rec.finalPath}.part")
        repository.upsert(rec)
        updateState(CameraRuntimeState.DOWNLOADING)

        var offset = 0L
        try {
            val part = sink.partSize()
            if (part > size) { sink.resetPart(); offset = 0 } else offset = part
            if (offset < size) {
                val out = sink.openPartAppend(offset)
                try {
                    while (offset < size) {
                        if (stopped || session !== sess) throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "会话已断开")
                        val want = minOf(s.chunkBytes.toLong(), size - offset).toInt()
                        val chunk = try {
                            sess.getPartialObject(handle, offset.toInt(), want, timeoutMs = s.transferTimeoutMs)
                        } catch (e: PtpException) {
                            throw when (e.code) {
                                PtpErrorCode.SESSION_DISCONNECTED, PtpErrorCode.OPERATION_TIMEOUT -> e
                                else -> PtpException(PtpErrorCode.DOWNLOAD_INTERRUPTED, e.message ?: "GetPartialObject 失败", e)
                            }
                        }
                        if (chunk.isEmpty()) throw PtpException(PtpErrorCode.DOWNLOAD_INTERRUPTED, "GetPartialObject 返回空数据")
                        out.write(chunk)
                        out.flush()
                        offset += chunk.size
                        rec = rec.copy(bytes = offset, updatedAt = System.currentTimeMillis())
                    }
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
            }
            runCatching { sink.cleanupPart() }
            rec = rec.copy(status = TransferStatus.DONE, finalPath = committed, bytes = size, error = null, updatedAt = System.currentTimeMillis())
            repository.upsert(rec)
            downloaded++
            lastPhotoPath = committed
            lastError = null
            log("INFO", "下载完成 $cameraName/$filename -> $committed")
        } catch (e: StorageFailedException) {
            repository.upsert(rec.copy(status = TransferStatus.FAILED, bytes = offset, error = "STORAGE_FAILED: ${e.message}", attempts = rec.attempts + 1, updatedAt = System.currentTimeMillis()))
            lastError = e.message
            log("ERROR", "存储失败: ${e.message}")
        } catch (e: PtpException) {
            val broken = e.code == PtpErrorCode.SESSION_DISCONNECTED || e.code == PtpErrorCode.OPERATION_TIMEOUT || e.code == PtpErrorCode.DOWNLOAD_INTERRUPTED
            repository.upsert(rec.copy(
                status = if (broken) TransferStatus.PAUSED else TransferStatus.FAILED,
                bytes = offset, error = "${e.code}: ${e.message}", attempts = rec.attempts + 1, updatedAt = System.currentTimeMillis(),
            ))
            lastError = e.message
            throw e // serve 根据错误码决定是否重连（broken 抛出→重连；其它继续 0x9010）
        }
    }

    private fun updateState(st: CameraRuntimeState) {
        val status = CameraStatus(
            profile = profile.copy(guidHex = guidHex, paired = guidHex != null),
            state = st,
            queueLength = if (downloading) 1 else 0,
            downloaded = downloaded,
            lastPhotoPath = lastPhotoPath,
            lastError = lastError,
        )
        _status.value = status
        notifier(status)
    }

    companion object {
        /** 0x9010 挂起时长：相机有文件入队才回复（可能几分钟/几小时）；连接存活由 TCP keepalive 保障 */
        private const val NEXT_TRANSFER_IDLE_MS = 24 * 3600 * 1000 // 24h（Int 足够）
    }
}
