package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PanelStyleSettingsTest {
    @Test fun defaultsAndSurfaceOpacityEndpointsMatchTheSettingsContract() {
        val value = PanelStyleSettings.DEFAULT
        assertEquals(20, value.transparency)
        assertEquals(30, value.blur)
        assertEquals(.8f, value.surfaceAlpha, 0f)
        assertEquals(1f, PanelStyleSettings(0, 0).surfaceAlpha, 0f)
        assertEquals(0f, PanelStyleSettings(100, 0).surfaceAlpha, 0f)
        assertEquals(.8f, PanelStyleSettings(20, 30).surfaceAlpha, 0f)
    }

    @Test fun normalizationClampsBothSettingsAndDerivedBlurSigma() {
        assertEquals(PanelStyleSettings(0, 100), PanelStyleSettings(-10, 140).normalized)
        assertEquals(PanelStyleSettings(100, 0), PanelStyleSettings(120, -1).normalized)
        assertEquals(0f, PanelStyleSettings(0, 0).blurSigmaDp, 0f)
        assertEquals(12f, PanelStyleSettings(0, 100).blurSigmaDp, 0f)
        assertEquals(3.6f, PanelStyleSettings(0, 30).blurSigmaDp, .0001f)
    }

    @Test fun preferenceAndBundleWritersShareTheSameNormalizedWireValues() {
        val settings = PanelStyleSettings(123, -20)
        val preferenceValues = linkedMapOf<String, Any?>()
        settings.writeTo { key, value -> preferenceValues[key] = value }
        val bundleValues = linkedMapOf<String, Any?>()
        settings.writeTo { key, value -> bundleValues[key] = value }
        assertEquals(mapOf(PanelStyleSettings.KEY_TRANSPARENCY to 100, PanelStyleSettings.KEY_BLUR to 0),
            preferenceValues)
        assertEquals(preferenceValues, bundleValues)
        assertEquals(settings.normalized, PanelStyleSettings.read(preferenceValues::get))
    }

    @Test fun missingLegacySnapshotFieldsFallBackToDefaults() {
        assertEquals(PanelStyleSettings.DEFAULT, PanelStyleSettings.read { null })
        val sync = File("src/main/java/dev/jev/wechatmood/core/SettingsSync.kt").readText()
        assertTrue(sync.contains("panelStyle = PanelStyleSettings.read { bundle.get(it) }"))
    }
}
