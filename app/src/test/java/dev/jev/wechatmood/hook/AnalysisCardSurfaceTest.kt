package dev.jev.wechatmood.hook

import android.content.res.Configuration
import dev.jev.wechatmood.core.CardOpacity
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.support.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Production draw commands and lifecycle, with recording Android boundaries on the JVM. */
class AnalysisCardSurfaceTest {
    private val content = AnalysisCardMotion.Content(listOf(AnalysisCardContent.Line("呈现内容")), emptyList())
    private fun RenderCanvas.fills() = events.filterIsInstance<RenderCanvas.Fill>()
    private fun RenderCanvas.gradient() = fills().last().ink.shader as RenderGradient
    private fun RenderCanvas.sampled() = fills().firstOrNull()?.ink?.shader as? RenderBitmapShader

    private fun RendererHarness.sample() {
        backdrop(RenderBitmap(240, 160), RenderRect(-24f, -24f, 336f, 216f))
    }

    @Test fun `default chat tint remains 88 percent and light ink contrast survives opacity changes`() {
        assertEquals(88, CardOpacity.DEFAULT)
        for (dark in listOf(false, true)) RendererHarness(dark).use { h ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            h.opacity(CardOpacity.DEFAULT, palette)
            h.show(content, cached = true); h.attach(); h.sample()
            val gradient = h.draw().gradient()
            assertEquals(CardOpacity.alpha(88), gradient.top ushr 24)
            assertEquals(CardOpacity.alpha(88), gradient.bottom ushr 24)
            assertEquals(AnalysisCardBackdrop.colors(true, 88, dark), gradient.top to gradient.bottom)
            for (opacity in CardOpacity.MIN..CardOpacity.MAX) {
                h.opacity(opacity, palette)
                val next = h.draw().gradient()
                assertNotEquals(0xFFFFFF, next.top and 0xFFFFFF)
                assertNotEquals(0xFFFFFF, next.bottom and 0xFFFFFF)
            }
        }
    }

    @Test fun `missing or failed capture retains readable fallback and visible content`() {
        for (dark in listOf(false, true)) RendererHarness(dark).use { h ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            h.opacity(88, palette); h.show(content, cached = true); h.attach()
            for (opacity in CardOpacity.MIN..CardOpacity.MAX) {
                h.opacity(opacity, palette)
                val canvas = h.draw()
                assertEquals(AnalysisCardBackdrop.colors(false, opacity, dark),
                    canvas.gradient().let { it.top to it.bottom })
                assertEquals(if (opacity == 0) 0 else 255, canvas.gradient().top ushr 24)
                assertNull(canvas.sampled())
                assertEquals("呈现内容", canvas.events.filterIsInstance<RenderCanvas.Text>().single().text)
            }
        }
        val capture = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(capture.contains("catch (_: Exception) { null }"))
        assertTrue(capture.contains("catch (_: OutOfMemoryError) { null }"))
        assertTrue(capture.contains("else frame?.recycle()"))
    }

    @Test fun `zero opacity leaves only the live backdrop while 100 percent selects opaque palette`() {
        for (dark in listOf(false, true)) RendererHarness(dark).use { h ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            h.opacity(0, palette); h.show(content, cached = true); h.sample()
            repeat(3) {
                val canvas = h.draw()
                assertEquals(0, canvas.gradient().top ushr 24)
                assertEquals(0, canvas.gradient().bottom ushr 24)
                assertEquals(0, canvas.events.filterIsInstance<RenderCanvas.Border>().single().ink.alpha)
                assertTrue(canvas.events.filterIsInstance<RenderCanvas.Edge>().isEmpty())
                assertNotNull(canvas.sampled())
                assertEquals("呈现内容", canvas.events.filterIsInstance<RenderCanvas.Text>().single().text)
            }
            h.opacity(100, palette)
            val opaque = h.draw()
            assertNull(opaque.sampled())
            assertEquals(255, opaque.gradient().top ushr 24)
        }
        for (dark in listOf(false, true)) for (moments in listOf(false, true)) {
            val cache = AnalysisCardDrawingCache { _: Float, top: Int, bottom: Int -> top to bottom }
            val gradient = cache.gradient(80f, false, 0, dark, moments)
            assertEquals(0, gradient.first ushr 24)
            assertEquals(0, gradient.second ushr 24)
        }
    }

    @Test fun `loading opacity zero clears decoration but keeps the loading label`() {
        RendererHarness().use { h ->
            h.opacity(0)
            h.show(content.copy(loading = true), cached = true)
            val canvas = h.draw()
            assertEquals(0, canvas.gradient().top ushr 24)
            assertTrue(canvas.events.filterIsInstance<RenderCanvas.Border>().all { it.ink.alpha == 0 })
            assertTrue(canvas.events.none { it is RenderCanvas.Edge })
            assertEquals(255, canvas.events.filterIsInstance<RenderCanvas.Text>().single().alpha)
        }
    }

    @Test fun `renderer clips the local sampled frame then tints it before rim and text`() {
        RendererHarness().use { h ->
            h.show(content, cached = true); h.attach()
            val image = RenderBitmap(240, 160)
            h.backdrop(image, RenderRect(-24f, -24f, 336f, 216f))
            repeat(20) {
                val canvas = h.draw()
                val clip = canvas.events.filterIsInstance<RenderCanvas.Clip>().single()
                val fills = canvas.fills()
                val sampled = requireNotNull(canvas.sampled())
                val border = canvas.events.filterIsInstance<RenderCanvas.Border>().single()
                assertEquals(RenderRect(0f, 0f, h.view.width.toFloat(), h.view.height.toFloat()), fills.last().bounds)
                assertEquals(fills.last().bounds, clip.bounds)
                assertTrue(clip.radius > 0f)
                assertEquals(clip.radius, border.radius, 0f)
                assertSame(image, sampled.image)
                assertSame(sampled, fills.first().ink.shader)
                assertTrue(canvas.events.indexOf(clip) < canvas.events.indexOf(fills.first()))
                assertTrue(canvas.events.indexOf(fills.first()) < canvas.events.indexOf(fills.last()))
                assertTrue(canvas.events.indexOf(fills.last()) < canvas.events.indexOf(border))
                assertEquals(0f, canvas.gradient().x0, 0f)
                assertEquals(canvas.gradient().x0, canvas.gradient().x1, 0f)
                assertEquals(fills.last().bounds.height(), canvas.gradient().y1, 0f)
                assertEquals(RenderShader.TileMode.CLAMP, canvas.gradient().tileMode)
                assertEquals(1.5f, requireNotNull(sampled.matrix).sx, 0f)
                assertEquals(-24f, requireNotNull(sampled.matrix).tx, 0f)
            }
        }
    }

    @Test fun `equal frames reuse the bitmap shader and a ready replacement swaps it atomically`() {
        RendererHarness().use { h ->
            h.show(content, cached = true); h.attach()
            val firstImage = RenderBitmap(240, 160)
            h.backdrop(firstImage, RenderRect(-24f, -24f, 336f, 216f))
            val firstShader = requireNotNull(h.draw().sampled())
            repeat(39) { assertSame(firstShader, h.draw().sampled()) }
            val refreshedImage = RenderBitmap(240, 160)
            h.backdrop(refreshedImage, RenderRect(-24f, -24f, 336f, 216f))
            val refreshedShader = requireNotNull(h.draw().sampled())
            assertNotSame(firstShader, refreshedShader)
            assertSame(refreshedImage, refreshedShader.image)
            assertEquals(1, h.view.attachments)
        }
    }

    @Test fun `drawing and opacity changes do not blur on the UI path or alter Moments rendering`() {
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        val draw = view.substringAfter("override fun draw(canvas: Canvas)").substringBefore("private data class Snapshot")
        assertFalse(draw.contains("GlassBlur"))
        assertFalse(draw.contains("GlassBackdrop.snapshot"))
        assertTrue(draw.contains("lensShader.draw(canvas, bounds, paint, texture"))
        assertTrue(draw.contains("canvas.drawRect(bounds, paint)"))
        assertTrue(view.contains("if (momentsSurface) return"))
        assertTrue(view.contains("?.takeUnless { momentsSurface }"))
    }

    @Test fun `entry cancellation and content fade continue to leave surface drawing independent`() {
        RendererHarness().use { h ->
            h.attach(); h.show(content)
            RenderClock.advance(0.4f)
            assertTrue(h.view.alpha > 0f && h.view.alpha < 1f)
            h.finish()
            assertEquals(1f, h.view.alpha, 0f)
            assertEquals(1f, h.view.scaleX, 0f)
            assertEquals(0f, h.view.translationY, 0f)
            h.show(content.copy(lines = listOf(AnalysisCardContent.Line("更新"))))
            RenderClock.advance(0.5f)
            val fading = h.draw()
            assertEquals(255, fading.gradient().let { fading.fills().last().ink.alpha })
            assertTrue(fading.events.filterIsInstance<RenderCanvas.Text>().single().alpha in 1..254)
            h.detach()
            assertEquals(1f, h.view.alpha, 0f)
            assertEquals(255, h.draw().events.filterIsInstance<RenderCanvas.Text>().single().alpha)
            assertEquals("更新", h.view.text.toString())
        }
    }

    @Test fun `reply palette stays opaque in both themes`() {
        for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val palette = ReplyPalette(mode)
            listOf(palette.surface, palette.card, palette.soft).forEach { assertEquals(255, it ushr 24) }
        }
    }
}
