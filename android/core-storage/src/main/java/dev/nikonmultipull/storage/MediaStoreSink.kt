package dev.nikonmultipull.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * MediaStore 存储后端（Android 10+ 使用 RELATIVE_PATH，无需存储权限；Android 8/9 写入 App 专用外部目录）。
 *
 * 写入流程（MediaStore）：
 *  1) 先写 App 私有缓存中的 `<cache>/<safeName>.part`（可跨进程重启续传，不依赖 MediaStore 的 pending 条目）
 *  2) 完成后在 MediaStore 插入目标条目并写入 IS_PENDING=1 的 URI，拷贝 .part 内容，置 IS_PENDING=0
 *  3) 删除 .part；重名时用 Naming.resolveConflict 在插入前检查已存在的 DISPLAY_NAME（查询 + 逐个尝试）
 */
class MediaStoreSink(
    private val context: Context,
    private val partFile: File,
    private val relativePath: String,   // 以 / 结尾，例如 Pictures/NikonMultiPull/Nikon_Z6II_SN1/2025-01-02/
    private val displayName: String,
    private val mimeType: String,
) : DownloadSink {
    @Volatile private var pendingUri: Uri? = null

    override fun partSize(): Long = if (partFile.exists()) partFile.length() else 0L
    override fun resetPart() { partFile.delete() }

    override fun openPartAppend(offset: Long): OutputStream {
        partFile.parentFile?.mkdirs()
        return FileOutputStream(partFile, offset > 0)
    }

    override fun commitPartToFinal(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Android 8/9：App 专用外部目录
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), relativePath.removePrefix("Pictures/"))
            dir.mkdirs()
            val target = File(dir, displayName)
            if (target.exists()) throw StorageFailedException("最终文件已存在，拒绝覆盖: ${target.absolutePath}")
            if (!partFile.renameTo(target)) partFile.inputStream().use { ins -> FileOutputStream(target).use { ins.copyTo(it) } }
            return target.absolutePath
        }
        val resolver = context.contentResolver
        val uri = insertPending(resolver)
        try {
            resolver.openOutputStream(uri, "w").use { out ->
                if (out == null) throw StorageFailedException("无法打开 MediaStore 输出流")
                FileInputStream(partFile).use { it.copyTo(out) }
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return uri.toString()
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw StorageFailedException("写入 MediaStore 失败: ${e.message}", e)
        }
    }

    private fun insertPending(resolver: ContentResolver): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = if (mimeType.startsWith("video/")) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        return resolver.insert(collection, values) ?: throw StorageFailedException("MediaStore 插入条目失败")
    }

    override fun cleanupPart() { partFile.delete() }

    /** 检查 MediaStore 中目标目录下是否已存在同名条目（用于冲突解决） */
    fun existsInMediaStore(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val resolver = context.contentResolver
        val collection = if (mimeType.startsWith("video/")) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        val args = arrayOf(relativePath, displayName)
        resolver.query(collection, projection, selection, args, null)?.use { c -> return c.moveToFirst() }
        return false
    }
}

/** App 私有目录（当 MediaStore 不可用时也可作为目标） */
class AppFilesSink(context: Context, partFile: File, finalFile: File) : DownloadSink by DirectorySink(partFile, finalFile)
