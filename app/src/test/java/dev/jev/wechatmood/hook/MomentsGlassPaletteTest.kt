package dev.jev.wechatmood.hook

import dev.jev.wechatmood.glass.GlassMaterial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MomentsGlassPaletteTest {
    @Test fun theWholeMenuUsesTheAppIceMintPaletteRatherThanSamplingWeChatsBlueGray() {
        assertEquals(0xFFF8FFFC.toInt(), MomentsGlassPalette.LIGHT_FILL)
        assertEquals(0xFF182B24.toInt(), MomentsGlassPalette.LIGHT_INK)
        assertEquals(0xFF20685C.toInt(), MomentsGlassPalette.LIGHT_ACCENT)
        assertEquals(0xFF192A24.toInt(), MomentsGlassPalette.DARK_FILL)
        assertEquals(0xFFE1EEE6.toInt(), MomentsGlassPalette.DARK_INK)
        assertEquals(0xFF8CD7C0.toInt(), MomentsGlassPalette.DARK_ACCENT)
        val colors = File("src/main/res/values/colors.xml").readText()
        val night = File("src/main/res/values-night/colors.xml").readText()
        assertTrue(colors.contains("name=\"brand_primary\">#20685C"))
        assertTrue(colors.contains("name=\"panel_surface\">#FCFEFC"))
        assertTrue(colors.contains("name=\"outline_subtle\">#D1DDD5"))
        assertTrue(night.contains("name=\"brand_primary\">#8CD7C0"))
        assertTrue(night.contains("name=\"panel_surface\">#19251F"))
    }

    @Test fun allFourMenuActionsKeepFourGlyphsInsideTheirCellsOnBothWidths() {
        for (width in listOf(658, 320)) {
            val actionWidths = MomentsGlassBarLayout.actionWidths(width, dividerWidth = 2)
            assertEquals(2, actionWidths.size)
            for (density in listOf(1f, 2f, 3f)) actionWidths.forEach { cellWidth ->
                val layout = MomentsGlassBarLayout.actionContent(cellWidth, 137, 4, density)
                assertTrue("width=$width density=$density icon=${layout.iconWidth}", layout.iconWidth > 0)
                assertTrue("width=$width density=$density label=${layout.labelWidth}", layout.labelWidth > 0)
                assertTrue("width=$width density=$density", layout.textSizePx * 4 <= layout.labelWidth + .01f)
            }
        }
    }

    @Test fun nativeDividerCoordinatesCannotChangeTheEvenActionSplit() {
        val expected = MomentsGlassBarLayout.actionWidths(658, dividerWidth = 3)
        for (nativeCenter in listOf(0, 1, 657, 658, -1)) {
            val actual = MomentsGlassBarLayout.actionWidths(658, 3, nativeCenter)
            assertEquals(expected, actual)
            assertTrue(actual.all { it > 1 })
            assertTrue(kotlin.math.abs(actual[0] - actual[1]) <= 1)
        }
        assertEquals(listOf(159, 158), MomentsGlassBarLayout.actionWidths(320, 3, 1))
    }

    @Test fun lightAndDarkGlassKeepInkAboveFourPointFiveOverBackdropExtremesIncludingInnerShadow() {
        assertEquals(.45f, MomentsGlassPalette.GLASS_TINT_ALPHA, 0f)
        assertEquals(600L, MomentsGlassPalette.LIVE_BACKDROP_INTERVAL_MS)
        val palette = File("src/main/java/dev/jev/wechatmood/hook/MomentsGlassPalette.kt").readText()
        assertFalse(palette.contains("WINDOW_" + "BLUR_" + "RADIUS_DP"))
        for (dark in listOf(false, true)) {
            val fill = MomentsGlassPalette.fill(dark)
            val tintAlpha = MomentsGlassPalette.GLASS_TINT_ALPHA
            val ink = MomentsGlassPalette.ink(dark)
            val surfaces = listOf(
                GlassMaterial.mix(fill, -1, if (dark) .08f else .18f) to
                    (MomentsGlassPalette.frostTop(dark) ushr 24) / 255f,
                GlassMaterial.mix(fill, -1, if (dark) .03f else .06f) to
                    (MomentsGlassPalette.frostBottom(dark) ushr 24) / 255f,
            )
            for ((surface, frostAlpha) in surfaces) for (backdrop in listOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())) {
                val frosted = MomentsGlassPalette.composite(
                    if (dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt(), backdrop, frostAlpha)
                val rendered = MomentsGlassPalette.composite(surface, frosted, tintAlpha)
                // The liquid lens's top inner shadow overlays about 15% black at the worst point.
                val shadowed = MomentsGlassPalette.composite(0xFF000000.toInt(), rendered, .15f)
                assertTrue("dark=$dark surface=${Integer.toHexString(surface)} " +
                    "backdrop=${Integer.toHexString(backdrop)} ink contrast after inner shadow",
                    MomentsGlassPalette.contrastRatio(ink, shadowed) >= 4.5)
            }
        }
    }

    @Test fun nativeNeutralIconTintRestoresOnlyWhenOurTintIsStillInstalled() {
        val original = "native-white"
        val installed = "app-ink"
        assertTrue(MomentsNativeForeground.shouldRestore(installed, installed))
        assertFalse(MomentsNativeForeground.shouldRestore("host-updated", installed))
        assertEquals(original, MomentsNativeForeground.restoreValue(installed, installed, original))
        assertEquals("host-updated", MomentsNativeForeground.restoreValue("host-updated", installed, original))
    }

    @Test fun nativeIconTintUsesLightAndDarkInkButPreservesAColoredLikedHeart() {
        val whiteHeart = listOf(0xFFFFFFFF.toInt(), 0xFFEEEEEE.toInt(), 0x00000000)
        val lightTint = MomentsNativeIconTintPolicy.choose(whiteHeart, null, MomentsGlassPalette.LIGHT_INK)
        val darkTint = MomentsNativeIconTintPolicy.choose(whiteHeart, null, MomentsGlassPalette.DARK_INK)
        val semanticRed = MomentsNativeIconTintPolicy.choose(listOf(0xFFE53935.toInt()), null,
            MomentsGlassPalette.LIGHT_INK)
        val redStateTint = MomentsNativeIconTintPolicy.choose(whiteHeart, 0xFFE53935.toInt(),
            MomentsGlassPalette.LIGHT_INK)

        assertEquals(MomentsGlassPalette.LIGHT_INK, lightTint)
        assertEquals(MomentsGlassPalette.DARK_INK, darkTint)
        assertEquals(null, semanticRed)
        assertEquals(null, redStateTint)
        assertEquals(null, MomentsNativeIconTintPolicy.choose(emptyList(), null, MomentsGlassPalette.LIGHT_INK))
    }

    @Test fun weImageViewInternalIconColorUsesGlassInkAndKeepsTheLikedRedState() {
        assertEquals(MomentsGlassPalette.LIGHT_INK,
            MomentsNativeIconTintPolicy.chooseWeImageIconColor(0xFFFFFFFF.toInt(), null, MomentsGlassPalette.LIGHT_INK))
        assertEquals(MomentsGlassPalette.DARK_INK,
            MomentsNativeIconTintPolicy.chooseWeImageIconColor(0xFFFFFFFF.toInt(), null, MomentsGlassPalette.DARK_INK))
        assertEquals(null, MomentsNativeIconTintPolicy.chooseWeImageIconColor(
            0xFFFA5151.toInt(), null, MomentsGlassPalette.LIGHT_INK))
        assertEquals(null, MomentsNativeIconTintPolicy.chooseWeImageIconColor(
            0xFFFFFFFF.toInt(), 0xFFFA5151.toInt(), MomentsGlassPalette.LIGHT_INK))
    }
}
