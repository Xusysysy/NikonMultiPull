package dev.nikonmultipull.storage

import java.util.Locale

/**
 * 去重键、文件命名、冲突处理（纯逻辑，可单元测试）。
 * 目标相对路径：`Pictures/NikonMultiPull/<cameraName>/<yyyy-MM-dd>/<originalName>_<cameraId>.<ext>`
 * 实际写入使用 MediaStore RELATIVE_PATH `Pictures/NikonMultiPull/<cameraName>/<yyyy-MM-dd>/`，
 * 显示名 `<originalName>_<cameraId>.<ext>`（同名追加 `_1`、`_2`，绝不覆盖）。
 */
object Naming {
    fun dedupeKey(cameraId: String, handle: Int, filename: String, size: Long): String =
        "$cameraId|$handle|$filename|$size"

    fun sanitize(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim()
        return cleaned.ifEmpty { "unnamed" }
    }

    fun splitExt(filename: String): Pair<String, String> {
        val clean = sanitize(filename)
        val idx = clean.lastIndexOf('.')
        return if (idx <= 0) clean to "" else clean.substring(0, idx) to clean.substring(idx)
    }

    fun cameraDirName(cameraName: String, serial: String?): String {
        val base = sanitize(cameraName.ifBlank { serial ?: "camera" })
        val sn = sanitize(serial ?: "unknown")
        return "${base}_$sn".replace(Regex("\\s+"), "_")
    }

    /** 日期目录 yyyy-MM-dd（本地时区） */
    fun dateDir(epochMs: Long = System.currentTimeMillis()): String {
        val d = java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneId.systemDefault())
        return String.format(Locale.US, "%04d-%02d-%02d", d.year, d.monthValue, d.dayOfMonth)
    }

    /** 显示名：<原文件名去扩展>_<cameraId>.<ext>（cameraId 插到扩展名之前；cameraId 可能含 ':' 如 host:port，需清洗） */
    fun buildBaseName(originalName: String, cameraId: String): String {
        val (stem, ext) = splitExt(originalName)
        return "${stem}_${sanitize(cameraId)}$ext"
    }

    /** 冲突解决：exists(displayName) 为真时依次尝试 _1、_2 … 返回 (name, suffix) */
    fun resolveConflict(displayDirKey: String, baseName: String, exists: (String) -> Boolean): Pair<String, Int> {
        val (stem, ext) = splitExt(baseName)
        if (!exists(baseName)) return baseName to 0
        var n = 1
        while (true) {
            val candidate = "${stem}_$n$ext"
            if (!exists(candidate)) return candidate to n
            n++
        }
    }

    /** 单文件夹模式的相对目录（所有相机、所有日期都平铺到这里） */
    const val SINGLE_FOLDER_PATH = "Pictures/NikonMultiPull/"

    /**
     * MediaStore 相对目录（以 / 结尾）。
     * singleFolder=true 时忽略机器与日期差异，统一返回 SINGLE_FOLDER_PATH。
     */
    fun relativePath(cameraName: String, serial: String?, epochMs: Long = System.currentTimeMillis(), singleFolder: Boolean = false): String =
        if (singleFolder) SINGLE_FOLDER_PATH
        else "Pictures/NikonMultiPull/${cameraDirName(cameraName, serial)}/${dateDir(epochMs)}/"

    fun mimeType(filename: String): String {
        val ext = splitExt(filename).second.lowercase(Locale.US)
        return when (ext) {
            ".jpg", ".jpeg" -> "image/jpeg"
            ".png" -> "image/png"
            ".heic", ".heif" -> "image/heif"
            ".nef", ".nrw" -> "image/x-nikon-nef"
            ".tif", ".tiff" -> "image/tiff"
            ".mov" -> "video/quicktime"
            ".mp4" -> "video/mp4"
            ".avi" -> "video/x-msvideo"
            ".cr3" -> "image/x-canon-cr3"
            else -> "application/octet-stream"
        }
    }
}
