package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardOpacityTest {
    @Test fun `100 percent skips the backdrop and fills an opaque gradient in either theme`() {
        for (dark in listOf(false, true)) {
            for (opacity in 0..99) assertTrue(AnalysisCardBackdrop.drawsBackdrop(true, opacity))
            assertFalse(AnalysisCardBackdrop.drawsBackdrop(true, 100))
            assertFalse(AnalysisCardBackdrop.drawsBackdrop(false, 96))
            val colors = AnalysisCardBackdrop.colors(true, 100, dark)
            assertEquals(255, colors.first ushr 24)
            assertEquals(255, colors.second ushr 24)
            val fallback = AnalysisCardBackdrop.colors(false, dark = dark)
            assertEquals(fallback.first and 0xFFFFFF, colors.first and 0xFFFFFF)
            assertEquals(fallback.second and 0xFFFFFF, colors.second and 0xFFFFFF)
        }
        val draw = source("hook/FrostedAnalysisView").substringAfter("override fun draw(canvas: Canvas)")
            .substringBefore("private data class Snapshot")
        assertTrue(draw.contains("backdropCapture?.drawGpu(canvas)"))
        val cpuBackdrop = draw.substringAfter("else if (!gpuMode && AnalysisCardBackdrop.drawsBackdrop(")
        assertTrue(cpuBackdrop.contains("paint.shader = texture"))
        assertTrue(cpuBackdrop.contains("lensShader.draw("))
        assertFalse(draw.contains("drawColor("))
        assertTrue(draw.indexOf("canvas.drawRoundRect(") > draw.indexOf("paint.shader = drawing.gradient("))
    }

    @Test fun `dragging updates tint without resetting live capture cadence`() {
        val surface = AnalysisCardSurfaceState()
        val refresh = AnalysisCardRefreshState()
        refresh.updateVisibility(true, true, true)
        val ticket = requireNotNull(refresh.begin(1))
        for (opacity in (0..100) + (100 downTo 0)) {
            val changed = surface.opacity != opacity
            assertEquals(changed, surface.updateOpacity(opacity))
            assertEquals(opacity, surface.opacity)
            assertTrue(refresh.running)
            assertTrue(refresh.inFlight)
        }
        assertTrue(surface.updateOpacity(-1))
        assertEquals(88, surface.opacity)
        assertTrue(refresh.complete(ticket, 1))
    }

    @Test fun `slider pushes alpha to visible cards without rendering content or requesting a new frame`() {
        val activity = source("MainActivity").substringAfter("binding.cardOpacity.setOnSeekBarChangeListener(")
            .substringBefore("binding.cardPalette.setSimpleItems(")
        assertTrue(activity.contains("override fun onProgressChanged("))
        assertTrue(activity.contains("if (!fromUser) return"))
        assertTrue(activity.contains("edit.change(progress)"))
        assertTrue(activity.contains("override fun onStopTrackingTouch(seekBar: SeekBar) = edit.finish()"))
        assertFalse(activity.substringBefore("override fun onStartTrackingTouch").contains("SettingsProvider.save("))
        assertTrue(source("MainActivity").contains("putInt(CardOpacity.KEY, value)"))
        val provider = source("core/SettingsProvider")
        assertTrue(provider.contains("putInt(CardOpacity.KEY, CardOpacity.load { prefs.all[it] })"))
        assertTrue(provider.contains("ModulePrefs.applyLocalSettings(config)"))
        assertTrue(source("core/ModulePrefs").contains("SettingsSync.candidate(bundle)?.let(bridge::receive)"))
        assertTrue(source("core/SettingsSync").contains("CardOpacity.load { bundle.getInt(it, CardOpacity.DEFAULT) }"))
        val callback = source("core/ModulePrefs").substringAfter("onCardOpacityChanged = {").substringBefore("private val bridgeWorker")
        assertTrue(callback.contains("android.os.Looper.getMainLooper()"))
        assertTrue(callback.contains("BubbleDecorator.updateOpacity("))
        val preview = source("hook/BubbleDecorator").substringAfter("fun updateOpacity(opacity: Int,")
            .substringBefore("fun prepareForBind(")
        assertTrue(preview.contains("cards.values.forEach {"))
        assertTrue(preview.contains("it.view.updateOpacity(opacity, palette)"))
        assertTrue(preview.contains("it.view.invalidate()"))
        val update = source("hook/FrostedAnalysisView").substringAfter("fun updateOpacity(opacity: Int,")
            .substringBefore("private fun updateTextPalette()")
        assertTrue(update.contains("surface.updateOpacity(opacity)"))
        assertTrue(update.contains("surface.updatePalette(palette)"))
        assertTrue(update.contains("if (opacityChanged || paletteChanged) invalidate()"))
        assertTrue(callback.contains("val settings = analysisSettings()"))
        assertTrue(callback.contains("settings?.cardPalette ?: CardPalette.DEFAULT"))
        for (block in listOf(preview, update, callback)) {
            for (forbidden in listOf("refreshBackdrop(", "snapshotState.", "request(this)", ".render(", "MessageSniffer.refresh(", "requestLayout()")) {
                assertFalse("Preview must not invoke $forbidden", block.contains(forbidden))
            }
        }
    }

    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path.kt").readText()
}
