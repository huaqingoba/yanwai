package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassMaterialSettingsTest {
    @Test fun defaultsMatchAuraStyleRanges() {
        val value = GlassMaterialSettings.DEFAULT
        assertEquals(82, value.transparency)
        assertEquals(100, value.blur)
        assertEquals(100, value.backgroundOpacity)
        assertEquals(100, value.refraction)
        assertEquals(100, value.thickness)
        assertEquals(100, value.highlight)
        assertEquals(100, value.press)
        assertTrue(value.dispersion)
        assertEquals(0..300, GlassMaterialSettings.BLUR_RANGE)
        assertEquals(0..250, GlassMaterialSettings.BACKGROUND_OPACITY_RANGE)
        assertEquals(0..200, GlassMaterialSettings.REFRACTION_RANGE)
        assertEquals(0..200, GlassMaterialSettings.THICKNESS_RANGE)
        assertEquals(0..200, GlassMaterialSettings.HIGHLIGHT_RANGE)
        assertEquals(0..200, GlassMaterialSettings.PRESS_RANGE)
    }

    @Test fun auraScaleMapsTheDefaultAndEndpointsToDpPixelsAndBinaryDispersion() {
        val value = GlassMaterialSettings.DEFAULT
        assertEquals(3f, value.blurSigmaDp(), 0f)
        assertEquals(24f * 3.5f, value.refractionHeightPx(3.5f), 0f)
        assertEquals(24f * 3.5f, value.refractionAmountPx(3.5f), 0f)
        assertEquals(24f * 1.3f * 3.5f, value.refractionAmountPx(3.5f, pressProgress = 1f), 0f)
        assertEquals(24f * 1.3f * 3.5f, value.refractionHeightPx(3.5f, pressProgress = 1f), 0f)
        assertEquals(1.3f, value.pressMultiplier(1f), 0f)
        assertEquals(1f, value.chromaticAberration(), 0f)
        assertEquals(1f, value.highlightAmount(), 0f)
        assertEquals(0f, value.copy(dispersion = false).chromaticAberration(), 0f)

        val maximum = value.copy(blur = 300, backgroundOpacity = 250, refraction = 200,
            thickness = 200, highlight = 200, press = 200)
        assertEquals(9f, maximum.blurSigmaDp(), 0f)
        assertEquals(48f, maximum.refractionHeightPx(1f), 0f)
        assertEquals(48f, maximum.refractionAmountPx(1f), 0f)
        assertEquals(76.8f, maximum.refractionAmountPx(1f, pressProgress = 1f), .0001f)
        assertEquals(1f, maximum.highlightAmount(), 0f)
        assertEquals(0f, value.copy(blur = 0).blurSigmaDp(), 0f)
        assertEquals(0f, value.copy(thickness = 0).refractionHeightPx(3.5f), 0f)
        assertEquals(0f, value.copy(refraction = 0).refractionAmountPx(3.5f), 0f)
    }

    @Test fun normalizationClampsEveryNumericControl() {
        val value = GlassMaterialSettings(-1, 400, -2, 999, -3, 999, -4, true, true).normalized
        assertEquals(0, value.transparency)
        assertEquals(300, value.blur)
        assertEquals(0, value.backgroundOpacity)
        assertEquals(200, value.refraction)
        assertEquals(0, value.thickness)
        assertEquals(200, value.highlight)
        assertEquals(0, value.press)
        assertTrue(value.dispersion)
        assertTrue(value.advanced)
    }

    @Test fun dragPreviewsImmediatelyAndSavesOnlyOnReleaseWithRollback() {
        val initial = GlassMaterialSettings.DEFAULT
        val previews = mutableListOf<GlassMaterialSettings>()
        var saves = 0
        var accepted = false
        val edit = GlassMaterialEdit(initial, { saves++; accepted }, previews::add) { }
        edit.start()
        edit.change(initial.copy(refraction = 160))
        assertEquals(0, saves)
        assertEquals(160, previews.last().refraction)
        edit.finish()
        assertEquals(1, saves)
        accepted = true
        edit.change(initial.copy(refraction = 180))
        edit.finish()
        assertEquals(2, saves)
        accepted = false
        edit.change(initial.copy(refraction = 190))
        edit.finish()
        assertEquals(180, edit.value.refraction)
        assertFalse(edit.value.refraction == 190)
    }

    @Test fun backgroundOpacityMapsDirectlyToCardTintAndKeepsBothEndpoints() {
        assertEquals(80, GlassMaterialSettings.DEFAULT.backgroundOpacityPercent())
        assertEquals(0, GlassMaterialSettings(backgroundOpacity = 0).backgroundOpacityPercent())
        assertEquals(100, GlassMaterialSettings(backgroundOpacity = 250).backgroundOpacityPercent())
        assertEquals(100, GlassMaterialSettings(backgroundOpacity = 999).backgroundOpacityPercent())
        assertEquals(45, GlassMaterialSettings(backgroundOpacity = 100).backgroundOpacityPercent(.45f))
        assertEquals(100, GlassMaterialSettings(backgroundOpacity = 250).backgroundOpacityPercent(.45f))
    }
}
