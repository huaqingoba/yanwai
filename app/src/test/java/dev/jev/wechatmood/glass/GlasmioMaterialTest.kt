package dev.jev.wechatmood.glass

import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.glass.glasmio.GlasmioMaterial
import dev.jev.wechatmood.glass.glasmio.GlasmioMaterialGeometry
import dev.jev.wechatmood.glass.glasmio.GlasmioNavigationFills
import dev.jev.wechatmood.glass.glasmio.GlasmioBackendPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlasmioMaterialTest {
    @Test fun softwareCanvasAndPre31DevicesAlwaysUseTheBoundedCpuFallback() {
        assertTrue(GlasmioBackendPolicy.useGpu(33, true))
        assertTrue(GlasmioBackendPolicy.useGpu(31, true))
        assertEquals(false, GlasmioBackendPolicy.useGpu(33, false))
        assertEquals(false, GlasmioBackendPolicy.useGpu(32, false))
        assertEquals(false, GlasmioBackendPolicy.useGpu(30, true))
    }

    @Test fun navigationGlassDefaultsAndClearControlUseGlasmioMeasuredValues() {
        val regular = GlasmioMaterialGeometry.optics(100f, GlasmioMaterial.RegularSmall)
        assertEquals(5f, regular.blurDp, 0f)
        assertEquals(20f, regular.heightDp, 0f)
        assertEquals(50f, regular.amountDp, 0f)
        assertEquals(20f, regular.outerHeightDp, 0f)
        assertEquals(25f, regular.outerAmountDp, 0f)
        val clear = GlasmioMaterialGeometry.optics(48f, GlasmioMaterial.Clear)
        assertEquals(.75f, clear.blurDp, 0f)
        assertEquals(18f, clear.heightDp, 0f)
        assertEquals(32.5f, clear.amountDp, 0f)
        assertEquals(6.25f, clear.outerHeightDp, 0f)
        assertEquals(10f, clear.outerAmountDp, 0f)
        assertEquals(.6f, clear.refractionOpacity, 0f)
    }

    @Test fun userMaterialAdjustmentsAndPressBlurAreLiveInputsToTheGlasmioProfile() {
        val changed = GlasmioMaterialGeometry.optics(100f, GlasmioMaterial.RegularSmall,
            GlassMaterialSettings(blur = 180, refraction = 50, thickness = 75))
        assertEquals(9f, changed.blurDp, 0f)
        assertEquals(15f, changed.heightDp, 0f)
        assertEquals(25f, changed.amountDp, 0f)
        assertEquals(8f, GlasmioMaterialGeometry.pressBlurDp(0f), 0f)
        assertEquals(5f, GlasmioMaterialGeometry.pressBlurDp(.5f), 0f)
        assertEquals(2f, GlasmioMaterialGeometry.pressBlurDp(1f), 0f)
        assertTrue(GlasmioMaterialGeometry.captureBleedPx(changed, 3f) >= 9f * 3f + 25f * 3f)
    }

    @Test fun regularSmallAndClearKeepTheSourceFillRecipes() {
        val light = GlasmioNavigationFills.fills(GlasmioMaterial.RegularSmall, dark = false)
        assertEquals(listOf(.25f, .25f, .6f, .2f), light.map { it.alpha })
        val dark = GlasmioNavigationFills.fills(GlasmioMaterial.RegularSmall, dark = true)
        assertEquals(listOf(.17f), dark.map { it.alpha })
        val clear = GlasmioNavigationFills.fills(GlasmioMaterial.Clear, dark = false)
        assertEquals(listOf(1f, .04f), clear.map { it.alpha })
    }
}
