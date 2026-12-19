package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test
import dev.jev.wechatmood.reply.ReplySettings

class ReplyContextUsageTest {
    @Test fun defaultsPreserveTheExistingReplyAndMomentsBehavior() {
        assertEquals(ReplyContextUsage.REPLY, RuntimeSettings(1, false, "legacy").styleUsage)
        assertEquals(ReplyContextUsage.BOTH, RuntimeSettings(1, false, "legacy").profileUsage)
        assertTrue(ReplyContextUsage.REPLY.includesReply())
        assertFalse(ReplyContextUsage.REPLY.includesAnalysis())
        assertTrue(ReplyContextUsage.BOTH.includesReply())
        assertTrue(ReplyContextUsage.BOTH.includesAnalysis())
        assertFalse(ReplyContextUsage.NONE.includesReply())
        assertFalse(ReplyContextUsage.NONE.includesAnalysis())
    }

    @Test fun parserAcceptsWireAndEnumNamesAndFallsBackForOldValues() {
        assertEquals(ReplyContextUsage.ANALYSIS, ReplyContextUsage.parse("analysis", ReplyContextUsage.DEFAULT_STYLE))
        assertEquals(ReplyContextUsage.NONE, ReplyContextUsage.parse("NONE", ReplyContextUsage.DEFAULT_STYLE))
        assertEquals(ReplyContextUsage.REPLY, ReplyContextUsage.parse("removed", ReplyContextUsage.DEFAULT_STYLE))
        assertEquals(ReplyContextUsage.BOTH, ReplyContextUsage.parse(null, ReplyContextUsage.DEFAULT_PROFILE))
    }

    @Test fun settingsSyncRoundTripCarriesBothSelectionsAndOldValuesUseDefaults() {
        val old = SettingsSync.contextUsages(null, null)
        assertEquals(ReplyContextUsage.REPLY, old.style)
        assertEquals(ReplyContextUsage.BOTH, old.profile)

        val restored = SettingsSync.contextUsages(ReplyContextUsage.ANALYSIS.wire, ReplyContextUsage.NONE.wire)
        assertEquals(ReplyContextUsage.ANALYSIS, restored.style)
        assertEquals(ReplyContextUsage.NONE, restored.profile)
    }

    @Test fun changingUsageInvalidatesAnalysisFingerprint() {
        val old = RuntimeSettings(1, false, "install")
        val next = RuntimeSettings(2, false, "install", styleUsage = ReplyContextUsage.ANALYSIS)
        assertNotEquals(old.analysisFingerprint(), next.analysisFingerprint())
        assertFalse(old.sameAnalysis(next))
    }

    @Test fun defaultsKeepThePreviousAnalysisFingerprint() {
        val analysis = ReplySettings.empty()
        val settings = RuntimeSettings(1, false, "install", intent = IntentSettings(analysis))
        val previous = AnalysisCacheKey.digest("analysis-llm-v3", "install", analysis.endpoint,
            analysis.apiKey, analysis.model, analysis.effort.name)
        assertEquals(AnalysisCacheKey.digest(previous, "0"), settings.analysisFingerprint())
    }
}
