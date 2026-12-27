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

/** 相机连接状态（与下载进度分离：下载中不会改变连接状态，避免「下载中/已连接」来回跳） */
enum class CameraRuntimeState { UNPAIRED, OFFLINE, CONNECTING, PAIRING, ONLINE, ERROR }

/** 当前正在下载/丢弃的队列项状态（UI 显示「下载中 + 下载速度」） */
data class TransferProgress(val filename: String, val bytes: Long, val size: Long, val speedBps: Long = 0) {
    val percent: Int get() = if (size > 0) ((bytes * 100) / size).toInt().coerceIn(0, 100) else 0
}

data class CameraStatus(
    val profile: CameraProfile,
    val state: CameraRuntimeState = CameraRuntimeState.OFFLINE,
    val downloaded: Int = 0,
    val transfer: TransferProgress? = null,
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

    /** 删除某条下载的本地 .part（丢弃队列/清理时用；finalPath 为 createSink/createSinkForExisting 的返回值） */
    fun discardPart(finalPath: String?)
}

/** 目录后端：<root>/Pictures/NikonMultiPull/<相机名>_<序列号>/<yyyy-MM-dd>/<原文件名>_<cameraId>.<ext> */
class DirectoryStorage(
    private val rootDir: File,
    private val singleFolder: () -> Boolean = { false },
) : TransferStorage {
    override fun createSink(profile: CameraProfile, cameraName: String, info: ObjectInfo): Pair<DownloadSink, String> {
        val relDir = Naming.relativePath(cameraName, profile.serial ?: profile.id, singleFolder = singleFolder())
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
        val dir = finalFile.parentFile ?: File(rootDir, Naming.relativePath(cameraName, profile.serial ?: profile.id, singleFolder = singleFolder()))
        dir.mkdirs()
        return DirectorySink(File(dir, "${finalFile.name}.part"), finalFile)
    }

    override fun discardPart(finalPath: String?) {
        if (finalPath.isNullOrBlank()) return
        runCatching { File(rootDir, "$finalPath.part").delete() }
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
 *  - 丢弃队列：discardQueue() 后相机当前自动发送队列里的照片会被完整读出但不落盘（相机侧「上传成功」并清空队列），
 *          同时清理本地未完成记录与 .part；队列排空后自动恢复正常下载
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
    @Volatile private var transferProgress: TransferProgress? = null
    @Volatile private var speedBps: Long = 0
    private var lastSpeedBytes: Long = 0
    private var lastSpeedTs: Long = 0
    @Volatile private var discardUntilMs: Long = 0L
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
        transferProgress = null
        updateState(CameraRuntimeState.OFFLINE)
    }

    private fun kickLoop() {
        if (stopped || loopJob?.isActive == true) return
        val sc = scope ?: return
        loopJob = sc.launch { runLoop() }
    }

    /**
     * 丢弃队列中照片（设备页按钮）：
     *  - 本地：删除该相机未完成（QUEUED/PAUSED/FAILED…）的记录与 .part；
     *  - 相机：进入丢弃窗口，窗口内相机自动发送队列里交出的照片会被完整读出但不保存（让相机完成该队列项并清空队列）；
     *    队列排空后（窗口到期）自动恢复为正常下载。
     */
    fun discardQueue(): Boolean {
        val connected = !stopped && session != null
        discardUntilMs = System.currentTimeMillis() + DISCARD_WINDOW_MS
        log("INFO", "丢弃队列中照片：相机自动发送队列里的照片将不被保存")
        scope?.launch { clearLocalPending() }
        return connected
    }

    private fun isDiscarding(): Boolean = System.currentTimeMillis() < discardUntilMs

    private suspend fun clearLocalPending() {
        runCatching {
            for (r in repository.all().filter { it.cameraId == profile.id && it.status != TransferStatus.DONE }) {
                storage.discardPart(r.finalPath)
                repository.delete(r.dedupeKey)
            }
        }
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
                transferProgress = null
                runCatching { sess.close() }
            }
            if (stopped) return
            updateState(CameraRuntimeState.OFFLINE)
            val delays = listOf(1000L, 2000L, 5000L, 10000L)
            val d = delays[minOf(backoffIdx++, delays.size - 1)]
            log("INFO", "${if (connected) "会话断开" else "连接失败"}（${lastError ?: ""}），${d}ms 后重试")
            delay(d)
        }
    }

    private enum class DlOutcome { DONE, DISCARDED, SKIPPED, FAILED }

    /** 会话就绪后一直挂起 0x9010 NEXT_TRANSFER；相机给出文件就下载（会话失步/断开抛异常 → 重连） */
    private suspend fun serve(sess: PtpIpSession, s: AppSettings) {
        var skipStreak = 0
        while (!stopped && session === sess) {
            val rec = sess.nextTransfer(timeoutMs = NEXT_TRANSFER_IDLE_MS) // 失败/超时抛 PtpException → runLoop 重连
            if (rec == null) { delay(500); continue } // DeviceBusy：队列暂空，稍后再挂起
            if (isDiscarding()) {
                // 丢弃模式：读出数据但不落盘（相机侧完成该项并清空队列），窗口内连续丢弃
                log("INFO", "丢弃队列项：${rec.path}（不保存）")
                discardLocal(rec)
                beginTransfer(rec.filename, rec.size, 0)
                try {
                    drainObject(sess, rec.handle, rec.size, s) { b -> advanceTransfer(rec.filename, b, rec.size) }
                } finally {
                    transferProgress = null
                    publishCurrent()
                    discardUntilMs = maxOf(discardUntilMs, System.currentTimeMillis() + DISCARD_EXTEND_MS)
                }
                continue
            }
            log("INFO", "自动发送队列：${rec.path}（handle=0x${rec.handle.toString(16)}，${rec.size} 字节）")
            var outcome: DlOutcome? = null
            try {
                outcome = download(sess, rec, s)
            } catch (e: PtpException) {
                log("WARN", "下载 ${rec.path} 失败: ${e.code} ${e.message}")
                // 会话失步/断开：不能在同一会话继续发命令（相机会复位连接），抛给 runLoop 重连后续传
                if (e.code == PtpErrorCode.SESSION_DISCONNECTED || e.code == PtpErrorCode.OPERATION_TIMEOUT || e.code == PtpErrorCode.DOWNLOAD_INTERRUPTED) throw e
            } finally {
                transferProgress = null
            }
            if (outcome == DlOutcome.SKIPPED) {
                skipStreak++
                if (skipStreak >= 3) {
                    // 相机反复下发同一个已下载项：断开重连重新同步（避免原地空转/一直闪烁）
                    throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "相机重复下发已下载的队列项，重连同步")
                }
            } else {
                skipStreak = 0
            }
            if (session === sess && !stopped) updateState(CameraRuntimeState.ONLINE)
        }
    }

    /** 丢弃某队列项的本地未完成记录与 .part（已 DONE 的保留） */
    private suspend fun discardLocal(rec: NextTransferRecord) {
        runCatching {
            val key = Naming.dedupeKey(profile.id, rec.handle, rec.filename, rec.size)
            val r = repository.find(key) ?: return@runCatching
            if (r.status != TransferStatus.DONE) {
                storage.discardPart(r.finalPath)
                repository.delete(key)
            }
        }
    }

    /** 完整读出对象数据并丢弃（不落盘）：用于「丢弃队列」与「已下载项的重复下发」让相机完成该队列项 */
    private suspend fun drainObject(sess: PtpIpSession, handle: Int, size: Long, s: AppSettings, onBytes: ((Long) -> Unit)? = null) {
        var offset = 0L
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
            offset += chunk.size
            onBytes?.invoke(offset)
        }
    }

    /** 按队列记录下载：GetObjectInfo(未就绪退避) → 去重 → 0x101B 分块 + .part 续传 → 提交 */
    private suspend fun download(sess: PtpIpSession, qrec: NextTransferRecord, s: AppSettings): DlOutcome {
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
            return DlOutcome.FAILED
        }
        val filename = info.filename.ifBlank { qrec.filename }
        val size = if (info.size > 0) info.size.toLong() else qrec.size
        val cameraId = profile.id
        val key = Naming.dedupeKey(cameraId, handle, filename, size)
        val existing = repository.find(key)
        if (existing?.status == TransferStatus.DONE && !existing.finalPath.isNullOrBlank()) {
            // 已下载过的项被相机重新下发：把数据读完并丢弃（让相机完成该项），不重复保存
            log("DEBUG", "去重：已下载 $filename（读出并丢弃，让相机完成队列项）")
            beginTransfer(filename, size, 0)
            try {
                drainObject(sess, handle, size, s) { b -> advanceTransfer(filename, b, size) }
            } finally {
                transferProgress = null
            }
            return DlOutcome.SKIPPED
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

        var offset = 0L
        var discarded = false
        try {
            val part = sink.partSize()
            if (part > size) { sink.resetPart(); offset = 0 } else offset = part
            beginTransfer(filename, size, offset)
            if (offset < size) {
                val out = sink.openPartAppend(offset)
                try {
                    while (offset < size) {
                        if (stopped || session !== sess) throw PtpException(PtpErrorCode.SESSION_DISCONNECTED, "会话已断开")
                        if (isDiscarding()) discarded = true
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
                        offset += chunk.size
                        if (!discarded) {
                            out.write(chunk)
                            out.flush()
                            rec = rec.copy(bytes = offset, updatedAt = System.currentTimeMillis())
                            advanceTransfer(filename, offset, size)
                        }
                    }
                } finally {
                    runCatching { out.close() }
                }
            }
            if (discarded) {
                // 下载途中用户点了「丢弃队列」：继续读完（上面循环已读完），然后丢弃本地记录与 .part
                runCatching { sink.cleanupPart() }
                runCatching { storage.discardPart(rec.finalPath) }
                repository.delete(key)
                log("INFO", "已丢弃队列项 $filename（不保存）")
                return DlOutcome.DISCARDED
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
            return DlOutcome.DONE
        } catch (e: StorageFailedException) {
            repository.upsert(rec.copy(status = TransferStatus.FAILED, bytes = offset, error = "STORAGE_FAILED: ${e.message}", attempts = rec.attempts + 1, updatedAt = System.currentTimeMillis()))
            lastError = e.message
            log("ERROR", "存储失败: ${e.message}")
            return DlOutcome.FAILED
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

    /** 开始传输（或丢弃/去重读出）：重置速度采样，并立即推给 UI（显示「下载中」） */
    private fun beginTransfer(filename: String, size: Long, bytes: Long) {
        speedBps = 0
        lastSpeedBytes = bytes
        lastSpeedTs = System.currentTimeMillis()
        transferProgress = TransferProgress(filename, bytes, size, 0)
        publishCurrent()
    }

    /** 推进传输：按 250ms 窗口算瞬时速度并做平滑（EMA 0.6/0.4），节流推给 UI */
    private fun advanceTransfer(filename: String, bytes: Long, size: Long) {
        val now = System.currentTimeMillis()
        val dt = now - lastSpeedTs
        if (dt >= 250) {
            val inst = ((bytes - lastSpeedBytes) * 1000L / dt).coerceAtLeast(0)
            speedBps = if (speedBps <= 0) inst else (speedBps * 6 + inst * 4) / 10
            lastSpeedBytes = bytes
            lastSpeedTs = now
            transferProgress = TransferProgress(filename, bytes, size, speedBps)
            publishCurrent()
        }
    }

    /** 只刷新状态流（连接状态不变，只带最新 transfer 进度/速度）——下载过程中节流调用，避免 UI 看不到「下载中」 */
    private fun publishCurrent() {
        val cur = _status.value
        val status = CameraStatus(
            profile = profile.copy(guidHex = guidHex, paired = guidHex != null),
            state = cur.state,
            downloaded = downloaded,
            transfer = transferProgress,
            lastPhotoPath = lastPhotoPath,
            lastError = lastError,
        )
        _status.value = status
        notifier(status)
    }

    private fun updateState(st: CameraRuntimeState) {
        val status = CameraStatus(
            profile = profile.copy(guidHex = guidHex, paired = guidHex != null),
            state = st,
            downloaded = downloaded,
            transfer = transferProgress,
            lastPhotoPath = lastPhotoPath,
            lastError = lastError,
        )
        _status.value = status
        notifier(status)
    }

    companion object {
        /** 0x9010 挂起时长：相机有文件入队才回复（可能几分钟/几小时）；连接存活由 TCP keepalive 保障 */
        private const val NEXT_TRANSFER_IDLE_MS = 24 * 3600 * 1000 // 24h（Int 足够）
        /** 点「丢弃队列」后进入丢弃模式的初始窗口；每丢弃一项自动延长，队列排空后自动恢复 */
        private const val DISCARD_WINDOW_MS = 4000L
        private const val DISCARD_EXTEND_MS = 2500L
    }
}
