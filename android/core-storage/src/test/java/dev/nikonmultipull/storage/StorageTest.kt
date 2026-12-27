package dev.nikonmultipull.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 去重键、文件命名、重名冲突、断点续传的单元测试（纯 JVM） */
class StorageTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun dedupeKeyContainsCameraHandleNameSize() {
        val k = Naming.dedupeKey("SN1", 5, "a.jpg", 10)
        assertEquals("SN1|5|a.jpg|10", k)
        assertTrue(k != Naming.dedupeKey("SN1", 6, "a.jpg", 10))
        assertTrue(k != Naming.dedupeKey("SN2", 5, "a.jpg", 10))
        assertTrue(k != Naming.dedupeKey("SN1", 5, "b.jpg", 10))
        assertTrue(k != Naming.dedupeKey("SN1", 5, "a.jpg", 11))
    }

    @Test fun relativePathHasCameraNameAndDate() {
        val ms = java.time.LocalDate.of(2025, 1, 2).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val p = Naming.relativePath("Nikon Z6II", "SN1", ms)
        assertEquals("Pictures/NikonMultiPull/Nikon_Z6II_SN1/2025-01-02/", p)
        assertEquals("DSC_0001_SN1.JPG", Naming.buildBaseName("DSC_0001.JPG", "SN1"))
    }

    @Test fun singleFolderIgnoresCameraAndDate() {
        val ms = java.time.LocalDate.of(2026, 12, 27).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(Naming.SINGLE_FOLDER_PATH, Naming.relativePath("Nikon Z6III", "SN1", ms, singleFolder = true))
        assertEquals(Naming.SINGLE_FOLDER_PATH, Naming.relativePath("Z7II", "SN2", ms + 86400000, singleFolder = true))
        assertEquals("Pictures/NikonMultiPull/", Naming.SINGLE_FOLDER_PATH)
        // 默认仍按 相机/日期 分层
        assertTrue(Naming.relativePath("Nikon Z6III", "SN1", ms).contains("2026-12-27/"))
    }

    @Test fun conflictSuffixIncrementsAndKeepsExtension() {
        val taken = mutableSetOf<String>()
        val exists: (String) -> Boolean = { !taken.add(it) }
        val base = Naming.buildBaseName("a.png", "SN1")
        assertEquals("a_SN1.png" to 0, Naming.resolveConflict("d", base, exists))
        assertEquals("a_SN1_1.png" to 1, Naming.resolveConflict("d", base, exists))
        assertEquals("a_SN1_2.png" to 2, Naming.resolveConflict("d", base, exists))
    }

    @Test fun illegalCharsSanitized() {
        assertEquals("a_b_c_d_e_f_g_h_i_j.jpg", Naming.sanitize("a/b\\c:d*e?f\"g<h>i|j.jpg"))
        assertEquals(".hidden" to "", Naming.splitExt(".hidden"))
    }

    @Test fun mimeTypeMapping() {
        assertEquals("image/jpeg", Naming.mimeType("DSC.JPG"))
        assertEquals("image/x-nikon-nef", Naming.mimeType("DSC.NEF"))
        assertEquals("video/mp4", Naming.mimeType("clip.mp4"))
    }

    private fun sink(partName: String, finalName: String): Pair<DirectorySink, File> {
        val dir = tmp.newFolder()
        val part = File(dir, "$finalName.part")
        val finalFile = File(dir, finalName)
        return DirectorySink(part, finalFile) to finalFile
    }

    @Test fun resumeContinuesFromPartOffset() {
        val (sink, finalFile) = sink("x", "x.jpg")
        val data = ByteArray(300 * 1024) { (it * 7 + 3).toByte() }
        // 第一次：只写到 120KB（模拟中断）→ finish() 抛 DownloadInterruptedException，.part 保留
        val d1 = ResumableDownloader(sink)
        d1.begin(data.size.toLong())
        d1.onChunk(data.copyOfRange(0, 120 * 1024))
        try { d1.finish(); throw AssertionError("应抛 DownloadInterruptedException") } catch (e: DownloadInterruptedException) { /* 预期 */ }
        assertFalse(finalFile.exists())
        assertEquals(120 * 1024L, sink.partSize())
        // 第二次：传完整数据，ResumableDownloader 丢弃前 120KB 并追加；落盘内容与原始一致
        val d2 = ResumableDownloader(sink)
        assertEquals(120 * 1024L, d2.begin(data.size.toLong()))
        d2.onChunk(data)
        d2.finish()
        d2.commitFinal()
        assertTrue(finalFile.exists())
        assertEquals(data.size.toLong(), finalFile.length())
        assertTrue(finalFile.readBytes().contentEquals(data))
        assertFalse(File(finalFile.parentFile, "x.jpg.part").exists())
    }

    @Test fun partAlreadyCompleteSkipsDataAndCommits() {
        val (sink, finalFile) = sink("y", "y.jpg")
        val data = ByteArray(1000) { it.toByte() }
        File(finalFile.parentFile, "y.jpg.part").writeBytes(data)
        val d = ResumableDownloader(sink)
        assertEquals(1000L, d.begin(data.size.toLong()))
        d.finish() // 无数据也成功：已完整
        d.commitFinal()
        assertTrue(finalFile.readBytes().contentEquals(data))
        assertFalse(File(finalFile.parentFile, "y.jpg.part").exists())
    }

    @Test fun commitRefusesToOverwriteExistingFinal() {
        val (sink, finalFile) = sink("z", "z.jpg")
        finalFile.writeText("existing")
        val d = ResumableDownloader(sink)
        d.begin(5)
        d.onChunk(byteArrayOf(1, 2, 3, 4, 5))
        d.finish()
        try { d.commitFinal(); throw AssertionError("应抛 StorageFailedException") } catch (e: StorageFailedException) { /* 预期 */ }
        assertEquals("existing", finalFile.readText())
    }

    @Test fun mismatchedSizeIsInterruptedAndPartKept() {
        val (sink, finalFile) = sink("w", "w.jpg")
        val d = ResumableDownloader(sink)
        d.begin(5000)
        d.onChunk(ByteArray(1000))
        try { d.finish(); throw AssertionError("应抛 DownloadInterruptedException") } catch (e: DownloadInterruptedException) { /* 预期 */ }
        assertEquals(1000L, sink.partSize())
        assertFalse(finalFile.exists())
    }
}
