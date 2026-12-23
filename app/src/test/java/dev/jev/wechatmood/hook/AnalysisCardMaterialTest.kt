package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.glass.GlassMaterialPreviewPolicy
import dev.jev.wechatmood.glass.GlassTintPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardMaterialTest {
    @Test fun materialTintHasVisibleZeroAndFullEndpointsAndNeverUsesACardOpacityMultiplier() {
        for (opacity in 0..250) {
            val material = GlassMaterialSettings(backgroundOpacity = opacity)
            assertEquals(minOf(100, (opacity * GlassMaterialSettings.DEFAULT_TINT_BASE_ALPHA).toInt()),
                material.backgroundOpacityPercent())
        }
        assertEquals(0f, GlassTintPolicy.alpha(.84f, 0), 0f)
        assertEquals(1f, GlassTintPolicy.alpha(.84f, 250), 0f)
        val view = source("hook/FrostedAnalysisView")
        assertTrue(view.contains("material.backgroundOpacityPercent()"))
        assertFalse(view.contains("CardOpacity"))
        assertFalse(view.contains("appearancePreview"))
    }

    @Test fun previewControlsMapToWholeCardBlendBlurTintRefractionDispersionAndHighlight() {
        val values = GlassMaterialSettings(transparency = 0, blur = 0, backgroundOpacity = 0,
            refraction = 0, thickness = 0, highlight = 0, press = 0, dispersion = false)
        val maximum = values.copy(transparency = 100, blur = 300, backgroundOpacity = 250,
            refraction = 200, thickness = 200, highlight = 200, press = 200, dispersion = true)
        assertEquals(0f, GlassMaterialPreviewPolicy.glassFraction(values), 0f)
        assertEquals(1f, GlassMaterialPreviewPolicy.glassFraction(maximum), 0f)
        assertEquals(0f, GlassMaterialPreviewPolicy.tintAlpha(maximum), 0f)
        assertTrue(GlassMaterialPreviewPolicy.tintAlpha(maximum.copy(transparency = 0)) >
            GlassMaterialPreviewPolicy.tintAlpha(values))
        assertTrue(GlassMaterialPreviewPolicy.gpuMaterial(maximum).refraction > values.refraction)
        assertTrue(GlassMaterialPreviewPolicy.gpuMaterial(maximum).thickness > values.thickness)
        assertEquals(100, GlassMaterialPreviewPolicy.gpuMaterial(maximum).transparency)

        val preview = source("glass/GlassMaterialPreviewView")
        assertTrue(preview.contains(".92f"))
        assertFalse(preview.contains("saveLayerAlpha(card,"))
        assertTrue(preview.contains("GlassMaterialPreviewPolicy.gpuMaterial(material)"))
        assertTrue(preview.contains("GlassMaterialPreviewPolicy.tintAlpha(material)"))
        assertTrue(preview.contains("AuraColorMatrix.applyInPlace(pixels)"))
        assertTrue(preview.contains("GlassLensShader.SOURCE"))
        assertTrue(preview.contains("pressProgress = if (pressed) 1f else 0f"))
        assertFalse(preview.contains("* 1.35f"))
        assertFalse(preview.contains("* 1.7f"))
        assertFalse(preview.contains("drawCardContent"))
        for (decoration in listOf("言外 · Aura 液态玻璃", "拖动下方参数", "在真实聊天背景上预览", "折射 · 色散 · 高光"))
            assertFalse(preview.contains(decoration))
    }

    @Test fun drawableDropsAllMaterialDependentCachesAndRefreshesGpuUniformsWithoutRecordingSource() {
        val cache = dev.jev.wechatmood.glass.GlassMaterialCacheState()
        val key = dev.jev.wechatmood.glass.GlassMaterialCacheState.GradientKey(0xFF123456.toInt(), true, .68f)
        assertTrue(cache.needsGradient(key))
        assertFalse(cache.needsGradient(key))
        assertTrue(cache.needsGradient(key.copy(tintAlpha = .22f)))
        cache.invalidate()
        assertTrue(cache.needsGradient(key))

        val drawable = source("glass/LiquidGlassDrawable")
        val refresh = drawable.substringAfter("internal fun refreshMaterial()").substringBefore("fun setBackdrop(")
        assertTrue(refresh.contains("invalidateMaterialCaches()"))
        assertTrue(refresh.contains("gpuBackdrop?.refreshMaterial()"))
        val invalidation = drawable.substringAfter("private fun invalidateMaterialCaches()").substringBefore("fun setBackdrop(")
        assertTrue(invalidation.contains("gradient = null"))
        assertTrue(invalidation.contains("backdropFrost = null"))
        assertTrue(invalidation.contains("innerShadow = null"))

        val gpu = source("glass/GpuGlassBackdrop")
        val update = gpu.substringAfter("fun refreshMaterial()").substringBefore("fun setPressProgress(")
        assertTrue(update.contains("lastGeometry ?: return false"))
        assertTrue(update.contains("backend?.updateEffect("))
        assertFalse(update.contains("recordSource("))
    }

    @Test fun cpuCardsRefreshTheirSharedRootAfterMaterialChangesAndDoNotSaveLegacyOpacityKeys() {
        val prefs = source("core/ModulePrefs")
        assertTrue(prefs.contains("LiquidGlass.refreshAll()"))
        assertTrue(prefs.contains("FrostedAnalysisView.refreshAttachedMaterials()"))
        val capture = source("hook/AnalysisCardBackdropCapture")
        assertTrue(capture.contains("coordinator?.refresh()"))
        val sourceCode = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        for (legacy in listOf("card_opacity", "reply_panel_opacity", "panel_opacity_put", "CardOpacity", "PanelOpacity"))
            assertFalse("obsolete setting remains: $legacy", sourceCode.contains(legacy))
    }

    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path.kt").readText()
}
