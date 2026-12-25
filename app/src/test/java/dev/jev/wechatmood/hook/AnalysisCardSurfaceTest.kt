package dev.jev.wechatmood.hook

import android.content.res.Configuration
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.PanelStyleSettings
import dev.jev.wechatmood.support.RenderBitmap
import dev.jev.wechatmood.support.RenderCanvas
import dev.jev.wechatmood.support.RenderGradient
import dev.jev.wechatmood.support.RenderRect
import dev.jev.wechatmood.support.RendererHarness
import dev.jev.wechatmood.support.RenderClock
import dev.jev.wechatmood.support.RenderShader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AnalysisCardSurfaceTest {
    private val content = AnalysisCardMotion.Content(listOf(AnalysisCardContent.Line("呈现内容")), emptyList())
    private fun RenderCanvas.fills() = events.filterIsInstance<RenderCanvas.Fill>()
    private fun RenderCanvas.gradient() = fills().last().ink.shader as RenderGradient
    private fun RenderCanvas.sampled() = fills().firstOrNull()?.ink?.shader as? dev.jev.wechatmood.support.RenderBitmapShader

    private fun RendererHarness.backdrop() {
        backdrop(RenderBitmap(240, 160), RenderRect(-24f, -24f, 336f, 216f))
    }

    @Test fun transparencyControlsSurfaceAlphaWithOrWithoutASnapshot() {
        for (dark in listOf(false, true)) RendererHarness(dark).use { harness ->
            val palette = if (dark) CardPalette.DARK else CardPalette.LIGHT
            harness.show(content, cached = true)
            harness.attach()
            for (transparency in 0..100) {
                harness.style(PanelStyleSettings(transparency, 0), palette)
                harness.backdrop()
                val canvas = harness.draw()
                val expectedAlpha = ((100 - transparency) * 255 + 50) / 100
                assertEquals(expectedAlpha, canvas.gradient().top ushr 24)
                assertEquals(expectedAlpha, canvas.gradient().bottom ushr 24)
                assertNull(canvas.sampled())
                assertEquals("呈现内容", canvas.events.filterIsInstance<RenderCanvas.Text>().single().text)
            }
        }
    }

    @Test fun blurControlsSnapshotDrawingIndependentlyFromTransparency() {
        RendererHarness().use { harness ->
            harness.style(PanelStyleSettings(100, 30))
            harness.show(content, cached = true)
            harness.attach()
            harness.backdrop()
            val transparent = harness.draw()
            assertNotNull(transparent.sampled())
            assertEquals(0, transparent.gradient().top ushr 24)
            assertEquals(0, transparent.gradient().bottom ushr 24)
            assertTrue(transparent.events.filterIsInstance<RenderCanvas.Border>().single().ink.color ushr 24 > 0)
            val text = transparent.events.filterIsInstance<RenderCanvas.Text>().single()
            assertEquals("呈现内容", text.text)
            assertEquals(255, text.alpha)

            harness.style(PanelStyleSettings(0, 30))
            val opaque = harness.draw()
            assertNotNull(opaque.sampled())
            assertEquals(255, opaque.gradient().top ushr 24)

            harness.style(PanelStyleSettings(20, 0))
            val unblurred = harness.draw()
            assertNull(unblurred.sampled())
            assertEquals(204, unblurred.gradient().top ushr 24)
        }
    }

    @Test fun rendererClipsAndMapsThePublishedSharedFrameBeforeSurfaceAndText() {
        RendererHarness().use { harness ->
            harness.style(PanelStyleSettings(20, 30))
            harness.show(content, cached = true)
            harness.attach()
            val image = RenderBitmap(240, 160)
            harness.backdrop(image, RenderRect(-24f, -24f, 336f, 216f))
            repeat(20) {
                val canvas = harness.draw()
                val clip = canvas.events.filterIsInstance<RenderCanvas.Clip>().single()
                val fills = canvas.fills()
                val sampled = requireNotNull(canvas.sampled())
                val border = canvas.events.filterIsInstance<RenderCanvas.Border>().single()
                assertEquals(RenderRect(0f, 0f, harness.view.width.toFloat(), harness.view.height.toFloat()), fills.last().bounds)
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

    @Test fun equalFramesReuseTheirShaderAndReplacementSwapsAtomically() {
        RendererHarness().use { harness ->
            harness.style(PanelStyleSettings(20, 30))
            harness.show(content, cached = true)
            harness.attach()
            val firstImage = RenderBitmap(240, 160)
            harness.backdrop(firstImage, RenderRect(-24f, -24f, 336f, 216f))
            val firstShader = requireNotNull(harness.draw().sampled())
            repeat(39) { assertSame(firstShader, harness.draw().sampled()) }
            val refreshedImage = RenderBitmap(240, 160)
            harness.backdrop(refreshedImage, RenderRect(-24f, -24f, 336f, 216f))
            val refreshedShader = requireNotNull(harness.draw().sampled())
            assertNotSame(firstShader, refreshedShader)
            assertSame(refreshedImage, refreshedShader.image)
            assertEquals(1, harness.view.attachments)
        }
    }

    @Test fun surfacePaletteAndTextFadeRemainIndependent() {
        for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val palette = ReplyPalette(mode)
            listOf(palette.surface, palette.card, palette.soft).forEach { assertEquals(255, it ushr 24) }
        }
        RendererHarness().use { harness ->
            harness.attach()
            harness.show(content)
            RenderClock.advance(0.4f)
            harness.finish()
            harness.show(content.copy(lines = listOf(AnalysisCardContent.Line("更新"))))
            RenderClock.advance(0.5f)
            val fading = harness.draw()
            assertTrue(fading.events.filterIsInstance<RenderCanvas.Text>().single().alpha in 1..254)
            harness.detach()
            assertEquals(255, harness.draw().events.filterIsInstance<RenderCanvas.Text>().single().alpha)
        }
    }

    @Test fun rendererUsesCpuPreparedFramesAndKeepsFailedSnapshotsFromClearingPublishedOnes() {
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        val draw = view.substringAfter("override fun draw(canvas: Canvas)").substringBefore("private data class Snapshot")
        assertTrue(draw.contains("BitmapShader(frame.image"))
        assertTrue(draw.contains("AnalysisCardBackdrop.drawsBackdrop(true, style.blur)"))
        assertFalse(draw.contains("RuntimeShader"))
        assertFalse(draw.contains("RenderNode"))
        val accept = view.substringAfter("internal fun acceptSharedBackdrop(").substringBefore("internal fun acceptBackdrop(")
        assertTrue(accept.contains("val previous = snapshot"))
        assertTrue(accept.indexOf("snapshot = Snapshot") < accept.indexOf("previous?.release?.invoke()"))
        assertFalse(view.contains("visibility = View.INVISIBLE"))
    }
}
