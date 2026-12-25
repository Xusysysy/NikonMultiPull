package dev.nikonmultipull.storage

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * 断点续传下载落盘：`<final>.part` 临时文件 → 校验大小 → 原子重命名。
 *
 * 相机 GetObject 总是从对象开头返回数据（PTP 标准无 Range），因此续传流程是：
 *  1) begin(size) 读取已有 .part 的字节数 offset（超过 size 则重置）；
 *  2) 调用方发起 GetObject，把每个数据块交给 onChunk（内部按 offset 丢弃前缀、追加写入 .part）；
 *  3) finish() 关闭文件并校验总大小 == size，不符抛 DownloadInterruptedException（.part 保留，可续传）；
 *  4) commitFinal() 把 .part 提交为最终文件。
 */
interface DownloadSink {
    /** 已有 .part 的字节数（0 表示从头开始） */
    fun partSize(): Long
    /** 清理 .part（大小超过期望时） */
    fun resetPart()
    /** 以追加方式打开 .part 输出流（offset>0 时从 offset 之后继续写） */
    fun openPartAppend(offset: Long): OutputStream
    /** 把 .part 提交为最终文件（原子重命名 / MediaStore 完成写入）；返回最终路径或 URI */
    fun commitPartToFinal(): String
    /** 清理 .part（提交后或失败时） */
    fun cleanupPart()
}

class DownloadInterruptedException(message: String) : Exception(message)

class StorageFailedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 下载到 .part + 续传（两阶段：begin → onChunk* → finish → commitFinal）。
 * 调用方在 begin(size) 之后发起 PTP GetObject，把每块数据（含前缀重复数据）交给 onChunk。
 */
class ResumableDownloader(private val sink: DownloadSink) {
    private var offset = 0L
    private var written = 0L
    private var drop = 0L
    private var out: OutputStream? = null
    private var expectedSize = 0L
    private var begun = false
    private var finished = false

    /** 开始（或继续）一次下载；返回 .part 已有字节数（调用方可据此丢弃前缀） */
    fun begin(size: Long): Long {
        expectedSize = size
        offset = sink.partSize()
        if (offset > size) { sink.resetPart(); offset = 0 }
        written = offset
        drop = offset
        begun = true
        finished = false
        if (offset < size) {
            out = sink.openPartAppend(offset)
        } else {
            out = null
        }
        return offset
    }

    /** 数据块回调：前 offset 字节（.part 已有）被丢弃，其余追加写入 .part */
    fun onChunk(chunk: ByteArray) {
        check(begun) { "先调用 begin()" }
        if (finished) return
        val o = out ?: return
        if (drop > 0) {
            if (chunk.size <= drop) { drop -= chunk.size; return }
            val rest = chunk.copyOfRange(drop.toInt(), chunk.size)
            drop = 0
            o.write(rest); written += rest.size
        } else if (chunk.isNotEmpty()) {
            o.write(chunk); written += chunk.size
        }
    }

    /** 结束：关闭 .part 并校验大小；不符抛 DownloadInterruptedException（.part 保留） */
    fun finish() {
        check(begun) { "先调用 begin()" }
        finished = true
        runCatching { out?.flush() }
        runCatching { out?.close() }
        out = null
        if (written != expectedSize) throw DownloadInterruptedException("数据长度不符：期望 $expectedSize，实得 $written")
    }

    /** 把 .part 提交为最终文件 */
    fun commitFinal(): String = try {
        sink.commitPartToFinal()
    } catch (e: StorageFailedException) {
        throw e
    } catch (e: Exception) {
        throw StorageFailedException("提交最终文件失败: ${e.message}", e)
    } finally {
        runCatching { sink.cleanupPart() }
    }

    /** 一步完成（测试/同步场景）：先算 offset，再通过 fetch 拉数据 */
    fun download(size: Long, fetch: (onChunk: (ByteArray) -> Unit) -> Unit): Long {
        begin(size)
        fetch { onChunk(it) }
        finish()
        return size
    }
}

/**
 * 普通目录后端：
 *  - partFile: `<finalDir>/<finalName>.part`
 *  - 提交：renameTo 原子替换（同目录 rename），失败则流拷贝后删除
 * 注：最终文件名由调用方在创建 Sink 前用 Naming.resolveConflict 决定，绝不覆盖已有文件。
 */
class DirectorySink(private val partFile: File, private val finalFile: File) : DownloadSink {
    override fun partSize(): Long = if (partFile.exists()) partFile.length() else 0L
    override fun resetPart() { partFile.delete() }
    override fun openPartAppend(offset: Long): OutputStream {
        partFile.parentFile?.mkdirs()
        return FileOutputStream(partFile, offset > 0)
    }
    override fun commitPartToFinal(): String {
        finalFile.parentFile?.mkdirs()
        if (finalFile.exists()) throw StorageFailedException("最终文件已存在，拒绝覆盖: ${finalFile.absolutePath}")
        if (partFile.renameTo(finalFile)) return finalFile.absolutePath
        partFile.inputStream().use { ins -> FileOutputStream(finalFile, false).use { ins.copyTo(it) } }
        return finalFile.absolutePath
    }
    override fun cleanupPart() { partFile.delete() }
}
