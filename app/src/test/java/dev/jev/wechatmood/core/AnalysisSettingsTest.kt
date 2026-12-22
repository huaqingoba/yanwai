package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.ThinkingEffort
import org.junit.Assert.*
import org.junit.Test

class AnalysisSettingsTest {
    @Test fun defaultsAndLegacyMediaMigrationPreserve2202Behavior() {
        val defaults = AnalysisSettings.read { null }
        assertEquals(AnalysisSettings.Values(), defaults)
        assertTrue(defaults.imageEnabled)
        assertTrue(defaults.emojiEnabled)
        assertTrue(defaults.contextEnabled)
        assertTrue(defaults.locationEnabled)
        assertTrue(defaults.momentsLocationEnabled)
        assertEquals(24, defaults.contextBefore)
        assertEquals(0, defaults.contextAfter)

        val oldDisabled = AnalysisSettings.read { key -> if (key == AnalysisMedia.KEY) false else null }
        assertFalse(oldDisabled.imageEnabled)
        assertFalse(oldDisabled.emojiEnabled)
        assertTrue(oldDisabled.contextEnabled)
        assertEquals(24, oldDisabled.contextBefore)
        assertEquals(0, oldDisabled.contextAfter)
        assertTrue(oldDisabled.locationEnabled)
    }

    @Test fun eitherNewMediaKeyTakesOverTheLegacyFlagAndMissingSiblingUsesNewDefault() {
        val imageOnlyWritten = AnalysisSettings.read { key ->
            when (key) {
                AnalysisMedia.KEY -> false
                AnalysisSettings.IMAGE_KEY -> false
                else -> null
            }
        }
        assertFalse(imageOnlyWritten.imageEnabled)
        assertTrue(imageOnlyWritten.emojiEnabled)

        val emojiOnlyWritten = AnalysisSettings.read { key ->
            when (key) {
                AnalysisMedia.KEY -> true
                AnalysisSettings.EMOJI_KEY -> false
                else -> null
            }
        }
        assertTrue(emojiOnlyWritten.imageEnabled)
        assertFalse(emojiOnlyWritten.emojiEnabled)
    }

    @Test fun invalidCountsAreClampedAndEveryFieldRoundTripsThroughTheSharedReader() {
        val stored = mapOf<String, Any?>(
            AnalysisSettings.IMAGE_KEY to false,
            AnalysisSettings.EMOJI_KEY to true,
            AnalysisSettings.CONTEXT_KEY to false,
            AnalysisSettings.CONTEXT_BEFORE_KEY to 999,
            AnalysisSettings.CONTEXT_AFTER_KEY to -4,
            AnalysisSettings.LOCATION_KEY to false,
            AnalysisSettings.MOMENTS_LOCATION_KEY to false,
        )
        val restored = AnalysisSettings.read(stored::get)
        assertEquals(AnalysisSettings.Values(false, true, false, 50, 0, false, false), restored)
        assertFalse(restored.isDefault)
        assertTrue(AnalysisSettings.keyAllowed(AnalysisSettings.LOCATION_KEY))
        assertTrue(AnalysisSettings.keyAllowed(AnalysisSettings.MOMENTS_LOCATION_KEY))
        assertFalse(AnalysisSettings.read { key -> if (key == AnalysisSettings.LOCATION_KEY) false else null }.locationEnabled)
        assertFalse(AnalysisSettings.read { key -> if (key == AnalysisSettings.MOMENTS_LOCATION_KEY) false else null }.momentsLocationEnabled)
        assertEquals(AnalysisSettings.DEFAULT_CONTEXT_BEFORE,
            AnalysisSettings.read { key -> if (key == AnalysisSettings.CONTEXT_BEFORE_KEY) "bad" else null }.contextBefore)
        assertEquals(restored, SettingsSync.analysisSettings(stored::get))
    }

    @Test fun firstSplitMediaWriteMaterializesTheOldEffectiveSibling() {
        val stored = mutableMapOf<String, Any?>(AnalysisMedia.KEY to false)
        val effective = SettingsSync.analysisSettings(stored::get)
        stored[AnalysisSettings.IMAGE_KEY] = effective.imageEnabled
        stored[AnalysisSettings.EMOJI_KEY] = effective.emojiEnabled
        stored[AnalysisSettings.IMAGE_KEY] = true
        val restored = SettingsSync.analysisSettings(stored::get)
        assertTrue(restored.imageEnabled)
        assertFalse(restored.emojiEnabled)
    }

    @Test fun onlyNonDefaultAnalysisOptionsChangeTheLegacyFingerprint() {
        val baseline = RuntimeSettings(1, false, "install")
        val oldBase = AnalysisCacheKey.digest("analysis-llm-v3", "install", "", "", "", ThinkingEffort.MINIMAL.name)
        assertEquals(AnalysisCacheKey.digest(oldBase, "0"), baseline.analysisFingerprint())
        val same = RuntimeSettings(2, false, "install", analysisImageEnabled = true, analysisEmojiEnabled = true,
            analysisContextEnabled = true, analysisContextBefore = 24, analysisContextAfter = 0,
            analysisLocationEnabled = true)
        assertTrue(same.momentsLocationEnabled)
        assertEquals(baseline.analysisFingerprint(), same.analysisFingerprint())
        listOf(
            RuntimeSettings(3, false, "install", analysisImageEnabled = false),
            RuntimeSettings(4, false, "install", analysisEmojiEnabled = false),
            RuntimeSettings(5, false, "install", analysisContextEnabled = false),
            RuntimeSettings(6, false, "install", analysisContextBefore = 25),
            RuntimeSettings(7, false, "install", analysisContextAfter = 1),
            RuntimeSettings(8, false, "install", analysisLocationEnabled = false),
            RuntimeSettings(9, false, "install", momentsLocationEnabled = false),
        ).forEach { assertNotEquals(baseline.analysisFingerprint(), it.analysisFingerprint()) }
        val chatLocationOnly = RuntimeSettings(10, false, "install", analysisLocationEnabled = false)
        val oldChatLocationFingerprint = AnalysisCacheKey.digest(oldBase, "analysis-options-v1",
            "true", "true", "true", "24", "0", "false")
        assertEquals(AnalysisCacheKey.digest(oldChatLocationFingerprint, "0"), chatLocationOnly.analysisFingerprint())
    }
}
