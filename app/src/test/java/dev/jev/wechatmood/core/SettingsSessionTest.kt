package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.ReplySettings
import org.junit.Assert.*
import org.junit.Test

class SettingsSessionTest {
    private fun settings(revision: Long, generation: String = "install", key: String = "analysis-key") =
        RuntimeSettings(revision, false, generation,
            reply = ReplySettings.fromInput("https://reply.test/v1", "reply-key", "reply-model"),
            intent = IntentSettings(if (key.isBlank()) ReplySettings.empty() else
                ReplySettings.fromInput("https://analysis.test/v1", key, "analysis-model")))

    @Test fun roleRevisionInvalidatesAnalysisAndDelayedOldSnapshotsCannotRestoreIt() {
        var resets = 0
        val session = SettingsSession { resets++ }
        val old = settings(1).let { RuntimeSettings(1, false, "install", reply = it.reply, intent = it.intent, rolesRevision = 1) }
        val changed = settings(1).let { RuntimeSettings(1, false, "install", reply = it.reply, intent = it.intent, rolesRevision = 2) }
        session.accept(old)
        session.accept(changed)
        assertEquals(2, resets)
        assertFalse(changed.sameAnalysis(old))
        assertEquals(SettingsAcceptance.IGNORED, session.accept(old, fromProvider = false))
        assertEquals(2L, session.current!!.rolesRevision)
    }

    @Test fun historyRetentionSurvivesTheLocalReplyVariantOverlay() {
        val retention = AnalysisHistoryLimits(2048)
        val settings = RuntimeSettings(1, false, "install", historyLimits = retention)
        assertEquals(retention, settings.withReplyVariants(settings.reply.variants + 1).historyLimits)
    }

    @Test fun configuredRepliesWorkWithLegacyConsentDisabled() {
        val reply = ReplySettings.fromInput("https://example.com", "reply-key", "model")
        val state = RuntimeSettings(1, false, "install", reply = reply, replyConsent = false)
        assertTrue(state.canGenerateReply)
        assertFalse(state.canAnalyze)
    }

    @Test fun incompleteReplyConfigurationCannotBeEnabledByLegacyConsent() {
        val reply = ReplySettings.fromInput("https://example.com", "", "model")
        assertFalse(RuntimeSettings(1, false, "install", reply = reply, replyConsent = true).canGenerateReply)
    }

    @Test fun resetAndRevokedAnalysisKeysDisableUseUntilProviderVerification() {
        val session = SettingsSession()
        session.accept(settings(1))
        assertTrue(session.current!!.canAnalyze)
        assertEquals(SettingsAcceptance.NEEDS_VERIFICATION,
            session.accept(settings(1, generation = "install-b", key = ""), fromProvider = false))
        assertNull(session.current)
        assertEquals(SettingsAcceptance.NEEDS_VERIFICATION,
            session.accept(settings(2, generation = "install-b"), fromProvider = false))
        assertNull(session.current)
        assertEquals(SettingsAcceptance.ADOPTED, session.accept(settings(1, generation = "install-b", key = "")))
        assertFalse(session.current!!.canAnalyze)
    }

    @Test fun transientReadFailureRetainsLastVerifiedSnapshotButFirstFailureDoesNotEnableAnalysis() {
        val session = SettingsSession()
        assertEquals(SettingsAcceptance.IGNORED, session.accept(null))
        assertNull(session.current)
        val loaded = settings(1)
        session.accept(loaded)
        repeat(5) { session.accept(null) }
        assertSame(loaded, session.current)
        assertTrue(session.current!!.canAnalyze)
    }

    @Test fun newerProviderConfigurationReplacesCachedAnalysisKey() {
        val session = SettingsSession()
        session.accept(settings(1))
        session.accept(settings(2, key = "replacement-key"))
        assertEquals("replacement-key", session.current!!.intent.llm.apiKey)
    }
}
