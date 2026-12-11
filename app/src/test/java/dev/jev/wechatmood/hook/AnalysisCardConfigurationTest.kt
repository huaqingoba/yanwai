package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.support.*
import org.junit.Assert.*
import org.junit.Test

class AnalysisCardConfigurationTest {
    private val content = AnalysisCardMotion.Content(listOf(
        AnalysisCardContent.Line("智能分析", label = "智能分析"),
        AnalysisCardContent.Line("意图解析：说明安排，确认下次见面的时间和地点。"),
        AnalysisCardContent.Line("可能在意：双方的日程和交通安排。"),
        AnalysisCardContent.Line("情绪倾向：平静，结合上下文判断。")), emptyList())

    @Test fun mountedCardFollowsLightDarkLightWithoutLosingContentOrContrast() {
        RendererHarness().use { h ->
            h.opacity(100, CardPalette.AUTO); h.show(content, cached = true)
            val original = h.view.text
            val inks = mutableListOf<Int>()
            for (dark in listOf(false, true, false)) {
                h.configuration(dark)
                val fill = h.draw().events.filterIsInstance<RenderCanvas.Fill>().single()
                val gradient = fill.ink.shader as RenderGradient
                inks += h.view.inkColor
                for (background in listOf(gradient.top, gradient.bottom)) {
                    assertTrue(PresentationContrast.ratio(h.view.inkColor, background) >= PresentationContrast.NORMAL_TEXT)
                }
                assertSame(original, h.view.text)
                (h.view.text as RenderString).spans.filterIsInstance<RenderLabel>().forEach { assertEquals(dark, it.dark) }
            }
            assertEquals(inks[0], inks[2]); assertNotEquals(inks[0], inks[1])
        }
    }

    @Test fun fontScaleOneAndAHalfIncreasesNaturalHeightAndKeepsEverySemanticLine() {
        RendererHarness(fontScale = 1f).use { h ->
            h.show(content, cached = true)
            val normal = h.view.measuredHeight
            val text = h.view.text.toString()
            val description = h.view.contentDescription
            h.context.resources.configuration.fontScale = 1.5f
            h.measure()
            assertTrue(h.view.measuredHeight > normal)
            assertEquals(text, h.view.text.toString())
            assertEquals(description, h.view.contentDescription)
            content.lines.forEach { assertTrue(h.view.contentDescription.contains(it.text)) }
            val bounds = h.draw().events.filterIsInstance<RenderCanvas.Fill>().single().bounds
            assertEquals(h.view.measuredHeight.toFloat(), bounds.height(), 0f)
        }
    }
}
