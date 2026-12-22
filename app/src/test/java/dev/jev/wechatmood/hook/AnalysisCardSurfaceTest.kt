package dev.jev.wechatmood.hook

import android.content.res.Configuration
import dev.jev.wechatmood.core.CardOpacity
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.support.*
import org.junit.Assert.*
import org.junit.Test

/** Production drawing commands and lifecycle, with recording Android boundaries on the JVM. */
class AnalysisCardSurfaceTest {
    private val content = AnalysisCardMotion.Content(listOf(AnalysisCardContent.Line("呈现内容")), emptyList())
    private fun RenderCanvas.fill() = events.filterIsInstance<RenderCanvas.Fill>().single()
    private fun RenderCanvas.gradient() = fill().ink.shader as RenderGradient

    @Test fun `default frosted gradient is 88 percent and light never uses pure white`() {
        assertEquals(88, CardOpacity.DEFAULT)
        for (dark in listOf(false, true)) RendererHarness(dark).use { h ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            h.opacity(CardOpacity.DEFAULT, palette)
            h.show(content, cached = true); h.attach(); h.captureFrame(1)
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

    @Test fun `inline Moments surfaces stay solid and readable in dark and light themes`() {
        val cache = AnalysisCardDrawingCache { _: Float, top: Int, bottom: Int -> top to bottom }
        for (dark in listOf(false, true)) {
            val surface = cache.gradient(88f, hasSnapshot = false, opacity = 60, dark = dark,
                momentsSurface = true)
            assertEquals(CardOpacity.alpha(60), surface.first ushr 24)
            assertEquals(CardOpacity.alpha(60), surface.second ushr 24)
            val ink = if (dark) 0xFFF7FAFC.toInt() else 0xFF17232C.toInt()
            assertTrue("dark=$dark", MomentsGlassPalette.contrastRatio(ink, surface.first) >= 4.5)
            assertTrue("dark=$dark", MomentsGlassPalette.contrastRatio(ink, surface.second) >= 4.5)
        }
    }

    @Test fun `missing or failed snapshot keeps its readable fallback except at explicit zero`() {
        for (dark in listOf(false, true)) RendererHarness(dark).use { h ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            h.opacity(88, palette); h.show(content, cached = true)
            val root = RenderView(h.context).apply { failDraw = true }
            h.view.root = root; h.attach(); h.captureFrame(1)
            assertEquals(1, RenderLog.errors.size)
            for (opacity in CardOpacity.MIN..CardOpacity.MAX) {
                h.opacity(opacity, palette)
                val canvas = h.draw()
                assertEquals(AnalysisCardBackdrop.colors(false, opacity, dark), canvas.gradient().let { it.top to it.bottom })
                assertEquals(if (opacity == 0) 0 else 255, canvas.gradient().top ushr 24)
                assertFalse(canvas.events.any { it is RenderCanvas.Image })
                assertEquals("呈现内容", canvas.events.filterIsInstance<RenderCanvas.Text>().single().text)
            }
            repeat(5) { h.captureFrame(it + 2L) }
            assertEquals("Failure settles until explicit refresh", 1, root.draws)
        }
    }

    @Test fun `zero removes tint and edges while text and a captured backdrop remain available`() {
        for (dark in listOf(false, true)) RendererHarness(dark).use { h ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            h.opacity(0, palette)
            h.show(content, cached = true); h.attach(); h.captureFrame(1)
            repeat(3) {
                val canvas = h.draw()
                assertEquals(0, canvas.gradient().top ushr 24)
                assertEquals(0, canvas.gradient().bottom ushr 24)
                assertEquals(0, canvas.events.filterIsInstance<RenderCanvas.Border>().single().ink.alpha)
                assertTrue(canvas.events.filterIsInstance<RenderCanvas.Edge>().isEmpty())
                assertEquals(1, canvas.events.filterIsInstance<RenderCanvas.Image>().size)
                val text = canvas.events.filterIsInstance<RenderCanvas.Text>().single()
                assertEquals("呈现内容", text.text)
                assertEquals(255, text.alpha)
            }
            h.opacity(100, palette)
            assertTrue(h.draw().events.none { it is RenderCanvas.Image })
            assertEquals(255, h.draw().gradient().top ushr 24)
        }
        for (dark in listOf(false, true)) {
            val colors = AnalysisCardDrawingCache { _: Float, top: Int, bottom: Int -> top to bottom }
            for (snapshot in listOf(false, true)) for (moments in listOf(false, true)) {
                val gradient = colors.gradient(80f, snapshot, 0, dark, moments)
                assertEquals(0, gradient.first ushr 24)
                assertEquals(0, gradient.second ushr 24)
            }
        }
    }

    @Test fun `zero also clears loading decoration without hiding the loading label`() {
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

    @Test fun `renderer fills the whole clipped card above its snapshot and inside its border`() {
        RendererHarness().use { h ->
            h.show(content, cached = true); h.attach(); h.captureFrame(1)
            repeat(40) {
                val canvas = h.draw()
                val clip = canvas.events.filterIsInstance<RenderCanvas.Clip>().single()
                val fill = canvas.fill()
                val border = canvas.events.filterIsInstance<RenderCanvas.Border>().single()
                val image = canvas.events.filterIsInstance<RenderCanvas.Image>().single()
                assertEquals(RenderRect(0f, 0f, h.view.width.toFloat(), h.view.height.toFloat()), fill.bounds)
                assertEquals(fill.bounds, clip.bounds)
                assertTrue(clip.radius > 0f)
                assertEquals(clip.radius, border.radius, 0f)
                assertTrue(border.bounds.left > fill.bounds.left && border.bounds.right < fill.bounds.right)
                assertTrue(border.bounds.top > fill.bounds.top && border.bounds.bottom < fill.bounds.bottom)
                assertTrue(canvas.events.indexOf(clip) < canvas.events.indexOf(image))
                assertTrue(canvas.events.indexOf(image) < canvas.events.indexOf(fill))
                assertTrue(canvas.events.indexOf(fill) < canvas.events.indexOf(border))
                assertEquals(0f, canvas.gradient().x0, 0f)
                assertEquals(canvas.gradient().x0, canvas.gradient().x1, 0f)
                assertEquals(fill.bounds.height(), canvas.gradient().y1, 0f)
                assertEquals(RenderShader.TileMode.CLAMP, canvas.gradient().tileMode)
            }
        }
    }

    @Test fun `every gradient fill resets alpha left by the translucent border`() {
        RendererHarness().use { h ->
            h.show(content, cached = true)
            repeat(40) {
                val canvas = h.draw()
                assertEquals("Shared paint must be opaque before applying the shader", 255, canvas.fill().ink.alpha)
                val border = canvas.events.filterIsInstance<RenderCanvas.Border>().single()
                assertTrue(border.ink.alpha in 1..254)
                assertEquals(RenderPaint.Style.STROKE, border.ink.style)
                assertEquals(RenderPaint.Style.FILL, canvas.fill().ink.style)
            }
        }
    }

    @Test fun `routine draws reuse a center cropped snapshot and explicit refresh captures once`() {
        RendererHarness().use { h ->
            val root = object : RenderView(h.context) {
                var recordedCardEvents = -1
                override fun draw(canvas: RenderCanvas) {
                    super.draw(canvas)
                    val before = canvas.events.size
                    h.view.draw(canvas)
                    recordedCardEvents = canvas.events.size - before
                }
            }.apply { width = 900; height = 1200 }
            h.view.root = root
            h.show(content, cached = true); h.attach(); h.captureFrame(1)
            assertEquals("The card must be absent from its own snapshot", 0, root.recordedCardEvents)
            var previous: RenderBitmap? = null
            repeat(40) {
                val image = h.draw().events.filterIsInstance<RenderCanvas.Image>().single()
                if (previous != null) assertSame(previous, image.image)
                previous = image.image
                assertEquals(image.sx, image.sy, 0f)
                assertTrue(image.image.width * image.sx >= h.view.width)
                assertTrue(image.image.height * image.sy >= h.view.height)
                assertEquals((h.view.width - image.image.width * image.sx) / 2, image.tx, 0.001f)
                assertEquals((h.view.height - image.image.height * image.sy) / 2, image.ty, 0.001f)
            }
            assertEquals(1, root.draws)
            assertTrue(root.viewTreeObserver.listeners.isEmpty())
            assertTrue(RenderChoreographer.shared.callbacks.isEmpty())
            h.refresh(); h.refresh(); h.captureFrame(2)
            assertEquals(2, root.draws)
            assertNotSame(previous, h.draw().events.filterIsInstance<RenderCanvas.Image>().single().image)
        }
    }

    @Test fun `entrance and cancellation settle at full view alpha while surface ignores content fade`() {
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
            assertEquals(255, fading.fill().ink.alpha)
            assertTrue(fading.events.filterIsInstance<RenderCanvas.Text>().single().alpha in 1..254)
            h.detach()
            assertEquals(1f, h.view.alpha, 0f)
            assertEquals(255, h.draw().events.filterIsInstance<RenderCanvas.Text>().single().alpha)
            assertEquals("更新", h.view.text.toString())
        }
    }

    @Test fun `reply card and loading surfaces are opaque in both themes`() {
        for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val palette = ReplyPalette(mode)
            listOf(palette.surface, palette.card, palette.soft).forEach { assertEquals(255, it ushr 24) }
        }
    }
}
