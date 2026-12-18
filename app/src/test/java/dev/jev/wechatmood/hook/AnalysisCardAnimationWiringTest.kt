package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.EmotionIndicator
import dev.jev.wechatmood.support.*
import org.junit.Assert.*
import org.junit.Test

class AnalysisCardAnimationWiringTest {
    private fun content(percent: Int = 80) = AnalysisCardMotion.Content(
        listOf(AnalysisCardContent.Line("", emotion = true), AnalysisCardContent.Line("解读")),
        listOf(EmotionIndicator("平静", percent, 0)))

    @Test fun `MATCH_PARENT and measured inline widths reformat all emotion rings at real pixel widths`() {
        val content = AnalysisCardMotion.Content(
            listOf(AnalysisCardContent.Line("", emotion = true)),
            listOf(EmotionIndicator("开心", 55, 0), EmotionIndicator("平静", 45, 0)))
        RendererHarness(layoutWidth = -1).use { h ->
            h.attach(); h.show(content); h.measure(900)
            assertEquals(876, RenderText.widths.last())
            assertEquals(2, (h.view.text as RenderString).spans.filterIsInstance<RenderRing>().size)
        }
        RendererHarness(layoutWidth = 658).use { h ->
            h.attach(); h.show(content); h.measure(658)
            assertEquals(634, RenderText.widths.last())
            assertEquals(2, (h.view.text as RenderString).spans.filterIsInstance<RenderRing>().size)
        }
    }

    @Test fun `cached results and probability updates keep the mounted view and skip entrance`() {
        RendererHarness().use { h ->
            h.attach()
            assertEquals(AnalysisCardMotion.Change.DIRECT, h.show(content(), cached = true))
            val text = h.view.text
            val ring = (text as RenderString).spans.filterIsInstance<RenderRing>().single()
            val description = h.view.contentDescription
            repeat(20) { h.show(content(42), cached = true) }
            assertSame(text, h.view.text)
            assertEquals("42%", ring.emotion.percent)
            assertNotEquals(description, h.view.contentDescription)
            assertTrue(h.view.contentDescription.contains("42%"))
            assertEquals(1, h.view.attachments)
            assertEquals(0, h.view.animation.startsCount)
            assertEquals(1f, h.view.alpha, 0f)
        }
    }

    @Test fun `renderer decelerates entrance and fades only content before applying the latest result`() {
        RendererHarness().use { h ->
            h.attach(); h.show(content())
            RenderClock.advance(0.5f)
            assertTrue("Deceleration moves beyond the linear midpoint without overshoot", h.view.alpha > 0.5f && h.view.alpha < 1f)
            RenderClock.finish()
            assertEquals(1f, h.view.alpha, 0f)
            val updated = content().copy(lines = listOf(AnalysisCardContent.Line("新的解读")))
            h.show(updated)
            RenderClock.advance(0.5f)
            val canvas = h.draw()
            assertEquals(255, canvas.events.filterIsInstance<RenderCanvas.Fill>().single().ink.alpha)
            assertTrue(canvas.events.filterIsInstance<RenderCanvas.Text>().single().alpha in 1..254)
            RenderClock.finish()
            assertEquals("新的解读", h.view.text.toString())
            assertEquals(255, h.draw().events.filterIsInstance<RenderCanvas.Text>().single().alpha)
            assertEquals(1, h.view.attachments)
        }
    }

    @Test fun `close waits for removal without snapping a partial entrance to fully visible`() {
        RendererHarness().use { h ->
            h.attach(); h.show(content())
            RenderClock.advance(0.25f)
            val partial = h.view.alpha
            var removed = 0
            h.close { removed++ }
            assertEquals(0, removed)
            assertEquals(partial, h.view.alpha, 0f)
            RenderClock.advance(0.5f)
            assertTrue(h.view.alpha in 0f..partial)
            assertEquals(0, removed)
            RenderClock.finish()
            assertEquals(0f, h.view.alpha, 0f)
            assertEquals(1, removed)
        }
        RendererHarness().use { h ->
            var removed = false
            h.close { removed = true }
            assertTrue("An unmounted view closes synchronously", removed)
        }
    }

    @Test fun `loading reserves displayed height and completion shrinks without a zero height frame`() {
        RendererHarness(fontScale = 1.5f).use { h ->
            h.attach()
            val long = content().copy(lines = List(12) { AnalysisCardContent.Line("第 $it 行，保留完整内容") })
            h.show(long, cached = true)
            val reserved = h.view.measuredHeight
            h.show(long.copy(lines = listOf(AnalysisCardContent.Line("分析中…")), loading = true))
            RenderClock.finish(); h.measure()
            assertEquals(reserved, h.view.measuredHeight)
            h.show(long.copy(lines = listOf(AnalysisCardContent.Line("完成"))))
            RenderClock.finish(); h.measure()
            // The text transition has finished; the View now animates from its displayed height.
            assertEquals(reserved, h.view.measuredHeight)
            RenderClock.advance(0.5f); h.measure()
            assertTrue(h.view.measuredHeight in 1 until reserved)
            val intermediate = h.view.measuredHeight
            RenderClock.finish(); h.measure()
            assertTrue(h.view.measuredHeight in 1..intermediate)
            assertEquals("完成", h.view.text.toString())
        }
    }
}
