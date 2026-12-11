package dev.jev.wechatmood.core

import dev.jev.wechatmood.analysis.AnalysisQueue
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class ConversationAuthorizationTest {
    private val a = AnalysisCacheKey.digest("account-a")
    private val b = AnalysisCacheKey.digest("account-b")
    private val input = AnalysisInput("好的", "same@chatroom", messageId = 901, createdAt = 1000, accountScope = a)
    private val mood = Mood("平静", 0.0, 0, "")

    @Test fun sameTalkerInAnotherAccountCannotStartAutomaticSubmissionUntilExplicitlyEnabled() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val switches = ConversationSwitches(emptySet()) { true }
        val manual = ManualAnalysis()
        val calls = mutableListOf<String>()
        val queue = AnalysisQueue(scope, { manual.allows(it, switches.isEnabled(it.accountScope, it.talker)) }, {
            calls += it.accountScope
            mood
        })
        MoodStore.clear()
        try {
            assertTrue(switches.setEnabled(a, input.talker, true))
            queue.submit(input.copy(accountScope = b))
            assertEquals(0, calls.size)
            queue.submit(input)
            assertEquals(listOf(a), calls)
            assertTrue(switches.setEnabled(b, input.talker, true))
            queue.submit(input.copy(accountScope = b))
            assertEquals(listOf(a, b), calls)
        } finally { scope.cancel(); MoodStore.clear() }
    }

    @Test fun oldTalkerHashBecomesUnassignedMarkerAndNeverAutomaticallyAuthorizesEitherAccount() {
        val legacy = MessageDigest.getInstance("SHA-256").digest(input.talker.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        var disk = setOf(legacy)
        fun open() = ConversationSwitches(disk) { disk = it; true }
        val switches = open()
        assertEquals(setOf("legacy-unassigned:$legacy"), disk)
        for (account in listOf(a, b)) {
            assertFalse(switches.isEnabled(account, input.talker))
            assertTrue(switches.needsMigration(account, input.talker))
        }
        assertTrue(switches.setEnabled(a, input.talker, true))
        assertFalse(switches.needsMigration(a, input.talker))
        assertTrue(open().needsMigration(b, input.talker))
        assertFalse(open().isEnabled(b, input.talker))
        // The unresolved marker stays, since an opt-in by A says nothing about the old owner or B.
        assertTrue("legacy-unassigned:$legacy" in disk)
    }

    @Test fun accountLookupBlocksAutomaticSubmissionAndRefreshesAfterVerificationWhileManualSingleStillWorks() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val tasks = mutableListOf<() -> Unit>()
        val accounts = AnalysisAccountScopes({ tasks += it }, { a })
        val switches = ConversationSwitches(emptySet()) { true }
        val manual = ManualAnalysis()
        var calls = 0
        val queue = AnalysisQueue(scope, {
            !it.accountScope.startsWith("pending:") && manual.allows(it, switches.isEnabled(it.accountScope, it.talker))
        }, { calls++; mood })
        MoodStore.clear()
        try {
            switches.setEnabled(a, input.talker, true)
            val pending = input.copy(accountScope = accounts.scope(input))
            val revision = accounts.revision
            queue.submit(pending)
            queue.submit(input.copy(accountScope = "memory:unverified"))
            assertEquals(0, calls)
            for (account in listOf(null, "", "pending:screen", "memory:screen")) {
                assertFalse(switches.setEnabled(account, input.talker, true))
                assertFalse(manual.allows(input.copy(accountScope = account.orEmpty()), true))
            }
            // Single-message consent is independent of automatic account/chat authorization.
            val single = pending.copy(messageId = 902)
            assertTrue(manual.select(single))
            queue.submit(single)
            assertEquals(0, calls)
            val fallback = single.copy(accountScope = "memory:screen")
            manual.resolveAccount(fallback, single.accountScope)
            queue.submit(fallback)
            assertEquals(1, calls)
            tasks.removeAt(0)()
            assertTrue(accounts.revision > revision)
            val verified = input.copy(accountScope = accounts.scope(input))
            assertTrue(switches.isEnabled(verified.accountScope, verified.talker))
            queue.submit(verified)
            assertEquals(2, calls)
        } finally { scope.cancel(); MoodStore.clear() }
    }

    @Test fun revokingOneAccountPreservesOtherAccountsManualDisplayAndHideChoices() {
        val manual = ManualAnalysis()
        val other = input.copy(accountScope = b)
        val hidden = other.copy(messageId = 903)
        listOf(input, other).forEach { assertTrue(manual.select(it)) }
        assertTrue(manual.hide(hidden))
        manual.clearConversation(a, input.talker)
        assertNull(manual.selectedInput(input))
        assertTrue(manual.allows(other, false))
        assertNotNull(manual.selectedInput(hidden))
        assertFalse(manual.allows(hidden, true))
        assertTrue(manual.select(input))
        assertTrue(manual.allows(input, false))
    }

    @Test fun hostPolicyUsesVerifiedInputAccountAndRefreshesScanWhenAccountResolutionChanges() {
        val prefs = File("src/main/java/dev/jev/wechatmood/core/ModulePrefs.kt").readText()
        val sniffer = File("src/main/java/dev/jev/wechatmood/hook/MessageSniffer.kt").readText()
        assertTrue(prefs.contains("conversations?.isEnabled(input.accountScope, input.talker)"))
        assertTrue(prefs.contains("manualAnalysis.allows(input, isChatEnabled(input))"))
        assertTrue(prefs.contains("manualAnalysis.clearConversation(account, talker)"))
        assertTrue(sniffer.contains("ReplyDatabaseHistory.analysisAccountRevision()"))
        assertTrue(sniffer.contains("ReplyDatabaseHistory.accountScope(anchor)"))
    }
}
