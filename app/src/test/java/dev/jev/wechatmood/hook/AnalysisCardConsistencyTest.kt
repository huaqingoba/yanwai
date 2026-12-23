package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.RuntimeSettings
import dev.jev.wechatmood.core.SettingsSession
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardConsistencyTest {
    private fun settings(revision: Long, palette: CardPalette) =
        RuntimeSettings(revision, false, "install", cardPalette = palette)

    @Test fun globalPaletteChangesUpdateAllMountedCardsWithoutTouchingMaterialOrContent() {
        val session = SettingsSession()
        val cards = listOf(AnalysisCardSurfaceState(), AnalysisCardSurfaceState())
        val invalidations = IntArray(cards.size)
        val posted = mutableListOf<() -> Unit>()
        session.onCardPaletteChanged = {
            posted += {
                val current = requireNotNull(session.current)
                cards.forEachIndexed { i, card ->
                    card.updatePalette(current.cardPalette)
                    invalidations[i]++
                }
            }
        }
        session.accept(settings(1, CardPalette.DARK))
        val changes = listOf(CardPalette.LIGHT, CardPalette.AUTO, CardPalette.DARK)
        changes.forEachIndexed { index, palette ->
            session.accept(settings(index + 2L, palette), fromProvider = false)
            cards.forEach { card ->
                card.readSettings(session.current)
                assertEquals(palette, card.palette)
            }
            posted.toList().forEach { it() }; posted.clear()
            assertArrayEquals(intArrayOf(index + 2, index + 2), invalidations)
        }
    }

    @Test fun missingSettingsPreserveTheLastPalette() {
        val card = AnalysisCardSurfaceState()
        card.updatePalette(CardPalette.LIGHT)
        assertFalse(card.readSettings(null))
        assertEquals(CardPalette.LIGHT, card.palette)
        assertTrue(card.readSettings(settings(1, CardPalette.DARK)))
        assertFalse(card.readSettings(null))
        assertEquals(CardPalette.DARK, card.palette)
    }

    @Test fun rendererReadsPaletteBeforeFillAndUsesTheMaterialTintWithoutLegacyOpacity() {
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        val draw = view.substringAfter("override fun draw(canvas: Canvas)").substringBefore("private data class Snapshot")
        assertTrue(draw.contains("surface.readSettings(ModulePrefs.analysisSettings())"))
        assertTrue(draw.contains("ModulePrefs.glassMaterial.backgroundOpacityPercent()"))
        assertFalse(draw.contains("CardOpacity"))
        assertFalse(draw.contains("appearancePreview"))
        assertTrue(draw.indexOf("surface.readSettings") < draw.indexOf("canvas.clipPath(clip)"))
        assertTrue(draw.indexOf("backgroundOpacityPercent()") < draw.indexOf("drawing.gradient("))
    }
}
