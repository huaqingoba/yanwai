package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.ReplySettings
import org.junit.Assert.*
import org.junit.Test

class ReplyContextUsageTest {
    @Test fun defaultsPreserveExistingReplyAndMomentsBehavior() {
        val style = RuntimeSettings(1, false, "legacy").styleUsage
        val profile = RuntimeSettings(1, false, "legacy").profileUsage
        assertEquals(setOf(ReplyContextScope.CHAT_REPLY, ReplyContextScope.MOMENTS_REPLY), style.enabled)
        assertEquals(ReplyContextScope.entries.toSet(), profile.enabled)
        assertEquals(ReplyContextSwitches.DEFAULT_STYLE, style)
        assertEquals(ReplyContextSwitches.DEFAULT_PROFILE, profile)
    }

    @Test fun wireParsingIsStableAndToggleChangesOnlyTheSelectedScope() {
        val reversed = ReplyContextSwitches.of(listOf(ReplyContextScope.MOMENTS_REPLY, ReplyContextScope.CHAT_REPLY))
        assertEquals("chat_reply,moments_reply", reversed.wire)
        assertEquals(reversed, ReplyContextSwitches.parse(reversed.wire, ReplyContextSwitches.NONE))
        assertEquals(reversed, ReplyContextSwitches.parse("CHAT_REPLY,MOMENTS_REPLY", ReplyContextSwitches.NONE))
        assertEquals(ReplyContextSwitches.NONE,
            ReplyContextSwitches.parse("", ReplyContextSwitches.DEFAULT_PROFILE))
        assertEquals(ReplyContextSwitches.DEFAULT_STYLE,
            ReplyContextSwitches.parse("removed", ReplyContextSwitches.DEFAULT_STYLE))

        val toggled = reversed.toggle(ReplyContextScope.CHAT_REPLY)
        assertEquals(setOf(ReplyContextScope.MOMENTS_REPLY), toggled.enabled)
        assertEquals(reversed, toggled.toggle(ReplyContextScope.CHAT_REPLY))
    }

    @Test fun summaryLabelsDistinguishPartialAllAndNone() {
        assertEquals("全部开启", ReplyContextSwitches.ALL.label)
        assertEquals("全部关闭", ReplyContextSwitches.NONE.label)
        assertEquals("聊天回复、朋友圈回复", ReplyContextSwitches.DEFAULT_STYLE.label)
        assertEquals("聊天分析、朋友圈分析", ReplyContextSwitches.fromLegacy("analysis",
            ReplyContextSwitches.DEFAULT_STYLE).label)
    }

    @Test fun eachLegacySettingMigratesToItsEquivalentScenePair() {
        val all = ReplyContextScope.entries.toSet()
        val replies = setOf(ReplyContextScope.CHAT_REPLY, ReplyContextScope.MOMENTS_REPLY)
        val analyses = setOf(ReplyContextScope.CHAT_ANALYSIS, ReplyContextScope.MOMENTS_ANALYSIS)
        assertEquals(all, ReplyContextSwitches.fromLegacy("both", ReplyContextSwitches.NONE).enabled)
        assertEquals(replies, ReplyContextSwitches.fromLegacy("reply", ReplyContextSwitches.NONE).enabled)
        assertEquals(analyses, ReplyContextSwitches.fromLegacy("analysis", ReplyContextSwitches.NONE).enabled)
        assertTrue(ReplyContextSwitches.fromLegacy("none", ReplyContextSwitches.ALL).enabled.isEmpty())
        assertEquals(ReplyContextSwitches.DEFAULT_STYLE,
            ReplyContextSwitches.fromLegacy(null, ReplyContextSwitches.DEFAULT_STYLE))

        assertEquals("both", ReplyContextSwitches.legacyWire(ReplyContextSwitches.ALL))
        assertEquals("reply", ReplyContextSwitches.legacyWire(ReplyContextSwitches.DEFAULT_STYLE))
        assertEquals("analysis", ReplyContextSwitches.legacyWire(ReplyContextSwitches.of(analyses)))
        assertEquals("none", ReplyContextSwitches.legacyWire(ReplyContextSwitches.NONE))
        assertNull(ReplyContextSwitches.legacyWire(ReplyContextSwitches.of(
            setOf(ReplyContextScope.CHAT_REPLY, ReplyContextScope.MOMENTS_ANALYSIS))))
    }

    @Test fun settingsSyncPrefersNewKeysAndMigratesLegacyValuesWhenKeysAreAbsent() {
        val missing = SettingsSync.contextUsages(null, null)
        assertEquals(ReplyContextSwitches.DEFAULT_STYLE, missing.style)
        assertEquals(ReplyContextSwitches.DEFAULT_PROFILE, missing.profile)

        val legacy = SettingsSync.contextUsages(null, null, "analysis", "reply")
        assertEquals(ReplyContextSwitches.fromLegacy("analysis", ReplyContextSwitches.NONE), legacy.style)
        assertEquals(ReplyContextSwitches.fromLegacy("reply", ReplyContextSwitches.NONE), legacy.profile)

        val new = SettingsSync.contextUsages("chat_analysis,moments_reply", "", "both", "both")
        assertEquals("chat_analysis,moments_reply", new.style.wire)
        assertEquals(ReplyContextSwitches.NONE, new.profile)
    }

    @Test fun replyScopeRoutingSeparatesChatAndMoments() {
        assertEquals(ReplyContextScope.CHAT_REPLY, ReplyContextScope.forReply(momentsOnly = false))
        assertEquals(ReplyContextScope.MOMENTS_REPLY, ReplyContextScope.forReply(momentsOnly = true))
        val style = ReplyContextSwitches.of(setOf(ReplyContextScope.CHAT_REPLY))
        val profile = ReplyContextSwitches.of(setOf(ReplyContextScope.MOMENTS_REPLY))
        assertTrue(style.includes(ReplyContextScope.forReply(false)))
        assertFalse(style.includes(ReplyContextScope.forReply(true)))
        assertFalse(profile.includes(ReplyContextScope.forReply(false)))
        assertTrue(profile.includes(ReplyContextScope.forReply(true)))
    }

    @Test fun changingUsageInvalidatesAnalysisFingerprint() {
        val old = RuntimeSettings(1, false, "install")
        val next = RuntimeSettings(2, false, "install", styleUsage = ReplyContextSwitches.of(
            setOf(ReplyContextScope.CHAT_REPLY, ReplyContextScope.CHAT_ANALYSIS)))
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
