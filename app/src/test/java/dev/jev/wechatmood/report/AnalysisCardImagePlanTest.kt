package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.Mood
import org.junit.Assert.*
import org.junit.Test

class AnalysisCardImagePlanTest {
    @Test fun contentHasThreeInterpretationSectionsAndCapsContextAndOriginalTextByCodePoint() {
        val mood = Mood("平静", 0.0, 0, "", "意图解析：询问安排\n可能在意：需要明确时间\n情绪倾向：平和")
        val data = AnalysisCardImagePlan.content(mood, AnalysisExportContent(text = "😀".repeat(3200),
            context = (0..13).map { ExportEntry("合成发言方", "上下文 $it") }))
        assertEquals(listOf("意图解析", "可能在意", "情绪倾向"), data.sections.map { it.title })
        assertEquals("询问安排", data.sections.first().text)
        assertEquals(3000, data.original!!.codePointCount(0, data.original.length))
        assertTrue(data.original.endsWith(ExportText.MARKER))
        assertEquals(12, data.context.size)
        assertEquals("另有 2 条未展示", data.contextNote)
    }

    @Test fun mediaFitKeepsAspectRatioAndHonorsWidthAndHeightCaps() {
        assertEquals(AnalysisCardImagePlan.Size(920, 460), AnalysisCardImagePlan.fitMedia(2000, 1000))
        assertEquals(AnalysisCardImagePlan.Size(120, 1200), AnalysisCardImagePlan.fitMedia(300, 3000))
        assertEquals(AnalysisCardImagePlan.Size(0, 0), AnalysisCardImagePlan.fitMedia(0, 200))
        assertTrue(AnalysisCardImagePlan.fitMedia(4, 7).width <= AnalysisCardImagePlan.MEDIA_WIDTH)
    }

    @Test fun rendererUsesNativeCanvasStaticLayoutAndBitmapFactoryWithoutWebView() {
        val renderer = java.io.File("src/main/java/dev/jev/wechatmood/report/AnalysisCardImage.kt").readText()
        assertTrue(renderer.contains("Canvas("))
        assertTrue(renderer.contains("StaticLayout"))
        assertTrue(renderer.contains("BitmapFactory.decodeByteArray"))
        assertFalse(renderer.contains("WebView"))
        val export = java.io.File("src/main/java/dev/jev/wechatmood/report/AnalysisCardExport.kt").readText()
        assertTrue(export.contains("AnalysisCardImage.render"))
        assertTrue(export.contains("ReportImages.saveAnalysis"))
    }

    @Test fun allocationAttemptsRespectMemoryAndHeightAndUseWholePageFallbackScales() {
        assertEquals(listOf(1080, 810, 540), AnalysisCardImagePlan.attempts(14000, Long.MAX_VALUE).map { it.width })
        assertTrue(AnalysisCardImagePlan.attempts(30000, 64L * 1024 * 1024).all { it.height <= AnalysisCardImagePlan.MAX_HEIGHT })
        assertTrue(AnalysisCardImagePlan.attempts(20000, 0).isEmpty())
        assertEquals(64L * 1024 * 1024, AnalysisCardImagePlan.memoryBudget(1024L * 1024 * 1024, 0))
        assertEquals(0L, AnalysisCardImagePlan.memoryBudget(100, 101))
    }
}
