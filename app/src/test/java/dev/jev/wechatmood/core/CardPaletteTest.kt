package dev.jev.wechatmood.core

import dev.jev.wechatmood.hook.AnalysisCardSurfaceState
import org.junit.Assert.*
import org.junit.Test

class CardPaletteTest {
    @Test fun `missing malformed and invalid palette defaults to dark`() {
        assertEquals("card_palette", CardPalette.KEY)
        assertEquals(CardPalette.DARK, CardPalette.DEFAULT)
        for (value in listOf(null, "", "unknown", "DARK", " light ", 0, true)) {
            assertEquals(CardPalette.DARK, CardPalette.load { value })
        }
        CardPalette.entries.forEach { assertEquals(it, CardPalette.parse(it.id)) }
        assertEquals(CardPalette.DARK, RuntimeSettings(1, false, "install").cardPalette)
    }

    @Test fun `explicit palettes override uiMode and auto follows it`() {
        for (systemDark in listOf(false, true)) {
            assertTrue(CardPalette.DARK.isDark(systemDark))
            assertFalse(CardPalette.LIGHT.isDark(systemDark))
            assertEquals(systemDark, CardPalette.AUTO.isDark(systemDark))
        }
    }

    @Test fun `accepted slider and palette pushes update mounted surfaces through the session callback`() {
        var resets = 0
        var updates = 0
        val card = AnalysisCardSurfaceState()
        val session = SettingsSession { resets++ }
        session.onCardPaletteChanged = {
            val current = requireNotNull(session.current)
            card.updatePalette(current.cardPalette)
            updates++
        }
        val before = RuntimeSettings(1, false, "install")
        session.accept(before)
        val bridge = SettingsBridge(session, { it() }, { 0L }, { SettingsCandidate(before, before) }, {})
        for ((index, palette) in listOf(CardPalette.DARK, CardPalette.LIGHT,
            CardPalette.AUTO, CardPalette.DARK).withIndex()) {
            val next = RuntimeSettings(index + 2L, false, "install",
                cardPalette = palette)
            bridge.receive(SettingsCandidate(next, next))
            assertEquals(palette, card.palette)
            assertEquals(before.analysisFingerprint(), next.analysisFingerprint())
        }
        assertEquals(4, updates)
        assertEquals(1, resets)
        bridge.receive(RuntimeSettings(2, false, "install").let { SettingsCandidate(it, it) }) // stale
        bridge.receive(RuntimeSettings(6, false, "install", cardPalette = CardPalette.DARK)
            .let { SettingsCandidate(it, it) })
        assertEquals(4, updates)
    }
}
