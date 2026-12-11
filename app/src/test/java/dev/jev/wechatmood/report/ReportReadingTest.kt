package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.AccessDeniedException

class ReportReadingTest {
    @get:Rule val temp = TemporaryFolder()
    private fun report() = ReportResult("friend", "小林", 12345, ReportRange.fixed.first(), 1, 1, null,
        JSONObject().put("insufficient_reasons", JSONObject()), "可用消息不足")

    @Test fun existingReportReadsThroughProviderTextWithSeparateHostAndModuleDirectories() {
        val module = temp.newFolder("module")
        val host = temp.newFolder("wechat")
        val file = ReportStore.save(module, report())
        val id = ReportId(AnalysisCacheKey.digest("friend"), 12345)
        assertEquals(id.file(module, "html"), file)
        assertFalse(id.file(host, "html").exists())
        assertTrue(file.isFile && id.file(module, "json").isFile)
        assertFalse(File(file.parentFile, ".pending").exists())
        val html = ReportTextTransfer.read { offset ->
            ReportTextTransfer.page(ReportStore.forDisplay(module, id, false).second, offset)
        }
        assertTrue(html.contains("小林") && html.contains("可用消息不足"))
        assertEquals(id, ReportStore.open(module, id).id)
        assertTrue(host.listFiles()!!.isEmpty())
    }

    @Test fun missingReportHasSpecificMessageAndDoesNotCrashReader() {
        val file = File(temp.root, "missing.html")
        val error = assertThrows(ReportReadException::class.java) { ReportReading.read(file) }
        assertEquals(ReportReadProblem.MISSING, error.problem)
        assertEquals("报告读取失败：报告文件不存在或已删除。可重新生成。", ReportReading.message(error))
    }

    @Test fun permissionDeniedHasSpecificMessageWithoutLeakingPrivatePaths() {
        val file = temp.newFile("private.html").apply { writeText("报告") }
        // Tests run as root too: inject the actual OS exception instead of relying on chmod.
        for (failure in listOf(AccessDeniedException(file.path), SecurityException(file.path))) {
            val error = assertThrows(ReportReadException::class.java) { ReportReading.read(file) { throw failure } }
            assertEquals(ReportReadProblem.PERMISSION, error.problem)
            assertEquals("报告读取失败：无权限读取报告文件。可重新生成。", ReportReading.message(error))
            assertFalse(ReportReading.message(error).contains(file.path))
        }
    }

    @Test fun emptyCommittedFileIsNotTreatedAsAnOpenableReport() {
        val module = temp.newFolder()
        val html = ReportStore.save(module, report())
        val id = ReportStore.list(module).single().id
        html.writeText(" \n")
        val empty = assertThrows(ReportReadException::class.java) { ReportStore.forDisplay(module, id, false) }
        assertEquals("报告读取失败：报告内容为空。可重新生成。", ReportReading.message(empty))
        assertTrue(html.delete())
        assertEquals(ReportReadProblem.MISSING,
            assertThrows(ReportReadException::class.java) { ReportStore.open(module, id) }.problem)
    }

    @Test fun largeUnicodeReportUsesBoundedPagesAndDetectsChangedContent() {
        val html = "<html>" + "档案😀证据".repeat(30_000) + "</html>"
        val offsets = mutableListOf<Int>()
        assertEquals(html, ReportTextTransfer.read { offset ->
            offsets += offset
            ReportTextTransfer.page(html, offset).also { assertTrue(it.text.length <= 24_000) }
        })
        assertTrue(offsets.size > 2)
        assertEquals(ReportReadProblem.TRANSFER, assertThrows(ReportReadException::class.java) {
            ReportTextTransfer.read { offset -> ReportTextTransfer.page(if (offset == 0) html else "$html ", offset) }
        }.problem)
    }

    @Test fun providerTransfersTheSameStandaloneChartDocumentAsTheModuleReader() {
        val module = temp.newFolder("module")
        val statistics = ReportStatistics.Accumulator().apply { addDescending(1000, 1); addDescending(999, 0) }.finish()
        ReportStore.save(module, report().copy(statistics = statistics))
        val id = ReportStore.list(module).single().id
        for (dark in listOf(false, true)) {
            val document = ReportWebContent.embedChart(ReportStore.forDisplay(module, id, dark).second) { path ->
                File("src/main/assets/$path").readText()
            }
            var pages = 0
            val hostDocument = ReportTextTransfer.read { offset ->
                pages++
                ReportTextTransfer.page(document, offset)
            }
            assertTrue(pages > 1)
            assertEquals(document, hostDocument)
            assertTrue(hostDocument.contains("小林") && hostDocument.contains("Chart.js v4.5.1"))
            assertFalse(hostDocument.contains("file:///android_asset/") || hostDocument.contains("<script src="))
        }
    }
}
