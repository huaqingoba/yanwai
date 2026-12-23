package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassMaterialSettingsTest {
    @Test fun defaultsMatchAuraStyleRanges() {
        val value = GlassMaterialSettings.DEFAULT
        assertEquals(82, value.transparency)
        assertEquals(80, value.blur)
        assertEquals(200, value.backgroundOpacity)
        assertEquals(0..300, GlassMaterialSettings.BLUR_RANGE)
        assertEquals(0..250, GlassMaterialSettings.BACKGROUND_OPACITY_RANGE)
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
    }
}
