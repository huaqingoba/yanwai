package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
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

    @Test fun everyTransparencyStepUsesTheFullAlphaRangeIndependentlyOfBlur() {
        for (blur in 0..100) {
            val alphas = (0..100).map { transparency ->
                val alpha = PanelStyleSettings(transparency, blur).surfaceAlpha
                assertEquals((100 - transparency) / 100f, alpha, 0f)
                assertTrue(alpha in 0f..1f)
                alpha
            }
            assertEquals(1f, alphas.first(), 0f)
            assertEquals(0f, alphas.last(), 0f)
            assertEquals(.2f, alphas[80], 0f)
            assertTrue(alphas.zipWithNext().all { (before, after) -> after < before })
        }
    }

    @Test fun normalizationClampsBothSettingsAndDerivedBlurSigma() {
        assertEquals(PanelStyleSettings(0, 100), PanelStyleSettings(-10, 140).normalized)
        assertEquals(PanelStyleSettings(100, 0), PanelStyleSettings(120, -1).normalized)
        assertEquals(1f, PanelStyleSettings(Int.MIN_VALUE, 0).surfaceAlpha, 0f)
        assertEquals(0f, PanelStyleSettings(Int.MAX_VALUE, 0).surfaceAlpha, 0f)
        assertEquals(0f, PanelStyleSettings(0, 0).blurSigmaDp, 0f)
        assertEquals(12f, PanelStyleSettings(0, 100).blurSigmaDp, 0f)
        assertEquals(3.6f, PanelStyleSettings(0, 30).blurSigmaDp, .0001f)
    }

    @Test fun windowBlurIsDisabledAtZeroAndNormalizesOutOfRangeStrength() {
        assertEquals(0, PanelStyleSettings(blur = 0).windowBlurRadiusPx(3.5f))
        assertEquals(0, PanelStyleSettings(blur = -20).windowBlurRadiusPx(3.5f, 80))
        assertEquals(420, PanelStyleSettings(blur = 140).windowBlurRadiusPx(3.5f))
    }

    @Test fun defaultWindowBlurIsFourTimesTheLegacyRadius() {
        val density = 3.5f
        val legacy = (PanelStyleSettings.DEFAULT_BLUR / 100f * 30f * density).toInt()
        val radius = PanelStyleSettings.DEFAULT.windowBlurRadiusPx(density)
        assertEquals(126, radius)
        assertTrue(radius >= legacy * 4)
        assertEquals(listOf(42, 126, 252, 420), listOf(10, 30, 60, 100).map {
            PanelStyleSettings(blur = it).windowBlurRadiusPx(density)
        })
    }

    @Test fun fullWindowBlurReachesOneHundredTwentyDpWithoutChangingCardSigma() {
        val settings = PanelStyleSettings(blur = 100)
        assertEquals(120, settings.windowBlurRadiusPx(1f))
        assertEquals(360, settings.windowBlurRadiusPx(3f))
        assertEquals(420, settings.windowBlurRadiusPx(3.5f))
        assertEquals(12f, settings.blurSigmaDp, 0f)
    }

    @Test fun windowBlurIsMonotonicAcrossTheSliderAndUnderPlatformCaps() {
        for (density in listOf(1f, 2f, 3.5f)) for (maximum in listOf(0, 80, Int.MAX_VALUE)) {
            val radii = (0..100).map { PanelStyleSettings(blur = it).windowBlurRadiusPx(density, maximum) }
            assertEquals(0, radii.first())
            assertTrue(radii.all { it in 0..maximum })
            assertTrue(radii.zipWithNext().all { (before, after) -> after >= before })
        }
    }

    @Test fun windowBlurRadiusScalesWithDisplayDensity() {
        for (blur in listOf(0, 10, 30, 60, 100)) {
            val settings = PanelStyleSettings(blur = blur)
            val radiusAtOne = settings.windowBlurRadiusPx(1f)
            for (density in listOf(1.5f, 2f, 3f, 3.5f)) {
                assertEquals((radiusAtOne * density).toInt(), settings.windowBlurRadiusPx(density))
            }
        }
    }

    @Test fun windowBlurHonorsEvenSmallOrInvalidPlatformMaximums() {
        val settings = PanelStyleSettings.DEFAULT
        assertEquals(80, settings.windowBlurRadiusPx(3.5f, 80))
        assertEquals(8, settings.windowBlurRadiusPx(3.5f, 8))
        assertEquals(0, settings.windowBlurRadiusPx(3.5f, 0))
        assertEquals(0, settings.windowBlurRadiusPx(3.5f, -1))
        assertEquals(80, PanelStyleSettings(blur = 100).windowBlurRadiusPx(3.5f, 80))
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
