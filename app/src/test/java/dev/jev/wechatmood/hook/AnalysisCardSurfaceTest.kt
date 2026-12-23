package dev.jev.wechatmood.hook

import android.content.res.Configuration
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.glass.GlassTintPolicy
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

    @Test fun defaultMaterialKeepsAReadableTranslucentCardTintInEitherTheme() {
        assertEquals(80, GlassMaterialSettings.DEFAULT.backgroundOpacityPercent())
        val defaultSurfaceOpacity = (80 * GlassTintPolicy.glassVeilScale(
            GlassMaterialSettings.DEFAULT.transparencyAmount())).toInt()
        assertEquals(47, defaultSurfaceOpacity)
        for (dark in listOf(false, true)) RendererHarness(dark).use { h ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            h.material(GlassMaterialSettings.DEFAULT, palette)
            h.show(content, cached = true); h.attach(); h.sample()
            val gradient = h.draw().gradient()
            assertEquals(120, gradient.top ushr 24)
            assertEquals(120, gradient.bottom ushr 24)
            assertEquals(AnalysisCardBackdrop.colors(true, defaultSurfaceOpacity, dark), gradient.top to gradient.bottom)
            for (opacity in 0..250 step 5) {
                val material = GlassMaterialSettings(backgroundOpacity = opacity)
                h.material(material, palette)
                val next = h.draw().gradient()
                val basePercent = material.backgroundOpacityPercent()
                val surfacePercent = (basePercent * GlassTintPolicy.glassVeilScale(material.transparencyAmount())).toInt()
                val expectedAlpha = surfacePercent
                    .let { (it * 255 + 50) / 100 }
                assertEquals(expectedAlpha, next.top ushr 24)
                assertNotEquals(0xFFFFFF, next.top and 0xFFFFFF)
                assertNotEquals(0xFFFFFF, next.bottom and 0xFFFFFF)
            }
        }
    }

    @Test fun missingCaptureKeepsReadableFallbackExceptAtTheExplicitTransparentEndpoint() {
        for (dark in listOf(false, true)) RendererHarness(dark).use { h ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            h.show(content, cached = true)
            for (opacity in listOf(0, 1, 80, 249, 250)) {
                val material = GlassMaterialSettings(backgroundOpacity = opacity)
                h.material(material, palette)
                val canvas = h.draw()
                val percent = (material.backgroundOpacityPercent() *
                    GlassTintPolicy.glassVeilScale(material.transparencyAmount())).toInt()
                assertEquals(AnalysisCardBackdrop.colors(false, percent, dark),
                    canvas.gradient().let { it.top to it.bottom })
                assertEquals(if (percent == 0) 0 else 255, canvas.gradient().top ushr 24)
                assertNull(canvas.sampled())
                assertEquals("呈现内容", canvas.events.filterIsInstance<RenderCanvas.Text>().single().text)
            }
        }
        val capture = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(capture.contains("catch (_: Exception) { null }"))
        assertTrue(capture.contains("catch (_: OutOfMemoryError) { null }"))
        assertTrue(capture.contains("frame?.recycle()"))
    }

    @Test fun zeroOpacityShowsTheLiveImageAndFullOpacitySelectsTheSolidPalette() {
        for (dark in listOf(false, true)) RendererHarness(dark).use { h ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            h.material(GlassMaterialSettings(backgroundOpacity = 0), palette)
            h.show(content, cached = true); h.sample()
            repeat(3) {
                val canvas = h.draw()
                assertEquals(0, canvas.gradient().top ushr 24)
                assertEquals(0, canvas.gradient().bottom ushr 24)
                assertEquals(0, canvas.events.filterIsInstance<RenderCanvas.Border>().single().ink.alpha)
                assertTrue(canvas.events.filterIsInstance<RenderCanvas.Edge>().isEmpty())
                assertNotNull(canvas.sampled())
                assertEquals("呈现内容", canvas.events.filterIsInstance<RenderCanvas.Text>().single().text)
            }
            h.material(GlassMaterialSettings(backgroundOpacity = 250, transparency = 0), palette)
            val opaque = h.draw()
            assertNull(opaque.sampled())
            assertEquals(255, opaque.gradient().top ushr 24)
        }
    }

    @Test fun loadingOpacityZeroClearsDecorationButKeepsTheLoadingLabel() {
        RendererHarness().use { h ->
            h.material(GlassMaterialSettings(backgroundOpacity = 0))
            h.show(content.copy(loading = true), cached = true)
            val canvas = h.draw()
            assertEquals(0, canvas.gradient().top ushr 24)
            assertTrue(canvas.events.filterIsInstance<RenderCanvas.Border>().all { it.ink.alpha == 0 })
            assertTrue(canvas.events.none { it is RenderCanvas.Edge })
            assertEquals(255, canvas.events.filterIsInstance<RenderCanvas.Text>().single().alpha)
        }
    }

    @Test fun rendererClipsTheLocalSharedFrameThenTintsItBeforeRimAndText() {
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

    @Test fun equalFramesReuseTheBitmapShaderAndReadyReplacementSwapsAtomically() {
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

    @Test fun drawingUsesCachedPreparedFramesAndLeavesMomentsRenderingIndependent() {
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        val draw = view.substringAfter("override fun draw(canvas: Canvas)").substringBefore("private data class Snapshot")
        assertFalse(draw.contains("GlassBlur"))
        assertFalse(draw.contains("GlassBackdrop.snapshot"))
        assertTrue(draw.contains("lensShader.draw(canvas, bounds, paint, texture"))
        assertTrue(draw.contains("canvas.drawRect(bounds, paint)"))
        assertTrue(view.contains("if (momentsSurface) return"))
        assertTrue(view.contains("?.takeUnless { momentsSurface }"))
    }

    @Test fun entryCancellationAndContentFadeKeepTheSurfaceIndependent() {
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

    @Test fun replyPaletteStaysOpaqueInBothThemes() {
        for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val palette = ReplyPalette(mode)
            listOf(palette.surface, palette.card, palette.soft).forEach { assertEquals(255, it ushr 24) }
        }
    }
}
