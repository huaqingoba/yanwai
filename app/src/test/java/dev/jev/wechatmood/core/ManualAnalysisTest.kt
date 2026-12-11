package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class ManualAnalysisTest {
    private val account = AnalysisCacheKey.digest("account-a")
    private val message = AnalysisInput("好的", "alice", messageId = 42, accountScope = account)

    @Test fun closingOnlyHidesThatCardAndReopeningKeepsItsCompletedResult() {
        val selection = ManualAnalysis()
        val first = message.copy(context = listOf(ContextMessage("我", "明天见？")), accountScope = account)
        val second = first.copy(messageId = 43)
        val changedWindow = first.copy(context = emptyList())
        val mood = Mood("平静", 0.0, 0, "")
        MoodStore.complete(requireNotNull(MoodStore.acquire(first.key)), mood)
        try {
            assertTrue(selection.select(second))
            assertTrue(selection.hide(first))
            assertFalse(selection.allows(changedWindow, true))
            assertFalse(selection.allows(changedWindow, false))
            assertTrue(selection.allows(second, false))
            assertTrue(selection.allows(first.copy(accountScope = AnalysisCacheKey.digest("account-b")), true))
            assertTrue(selection.select(changedWindow))
            assertTrue(selection.allows(changedWindow, false))
            assertSame(mood, MoodStore.get(selection.selectedInput(changedWindow)!!.key))
        } finally { MoodStore.invalidate(first.key) }
    }

    @Test fun imageRequiresAnExplicitSelectionAndDismissalSurvivesAccountResolution() {
        val selection = ManualAnalysis()
        val image = message.copy(text = "[图片]", imageKey = "photo", accountScope = "pending:one")
        assertFalse(selection.allows(image, true))
        assertTrue(selection.select(image))
        assertTrue(selection.allows(image, false))
        assertTrue(selection.hide(image))
        val verified = image.copy(accountScope = "verified")
        selection.resolveAccount(verified, image.accountScope)
        assertFalse(selection.allows(verified, true))
        assertNotNull(selection.selectedInput(verified))
        assertTrue(ManualAnalysis.sameTarget(verified, image, image.accountScope))
        assertFalse(ManualAnalysis.sameTarget(verified, image, "pending:other-session"))
        assertFalse(ManualAnalysis.sameTarget(verified.copy(messageId = 99), image, image.accountScope))
    }

    @Test fun `manual selection made during account lookup follows the verified account only`() {
        val manual = ManualAnalysis()
        val waiting = message.copy(accountScope = "pending:screen")
        manual.select(waiting)
        val verified = message.copy(accountScope = "verified-account")
        manual.resolveAccount(verified, "pending:screen")
        assertNotNull(manual.selectedInput(verified))
        assertNull(manual.selectedInput(waiting))
        assertNull(manual.selectedInput(verified.copy(accountScope = "other-account")))
    }

    @Test fun `manual choice survives pending then memory fallback then verified account`() {
        val manual = ManualAnalysis()
        val waiting = message.copy(accountScope = "pending:screen")
        manual.select(waiting)
        val fallback = message.copy(accountScope = "memory:screen")
        manual.resolveAccount(fallback, waiting.accountScope)
        assertNotNull(manual.selectedInput(fallback))
        val verified = message.copy(accountScope = "verified")
        manual.resolveAccount(verified, waiting.accountScope)
        manual.resolveAccount(verified, fallback.accountScope)
        assertNotNull(manual.selectedInput(verified))
        assertNull(manual.selectedInput(fallback))
    }

    @Test fun `closing chat switch clears all its manual choices and allows a fresh manual selection`() {
        val manual = ManualAnalysis()
        val second = message.copy(messageId = 43)
        val group = message.copy(talker = "group@chatroom")
        val chats = ConversationSwitches(emptySet()) { true }
        listOf(message, second, group).forEach { assertTrue(manual.select(it)) }
        assertTrue(chats.setEnabled(account, message.talker, true))
        assertTrue(manual.allows(message, chats.isEnabled(account, message.talker)))
        assertTrue(chats.setEnabled(account, message.talker, false))
        manual.clearConversation(account, message.talker)

        assertFalse(manual.allows(message, chats.isEnabled(account, message.talker)))
        assertFalse(manual.allows(second, false))
        assertNull(manual.selectedInput(message))
        assertTrue(manual.allows(group, false))
        assertTrue(manual.select(message))
        assertTrue(manual.allows(message, false))
        assertFalse(manual.allows(second, false))
        assertFalse(chats.isEnabled(account, message.talker))
    }

    @Test fun `manual choice authorizes only selected message without saving chat opt in`() {
        val chats = ConversationSwitches(emptySet()) { error("Manual analysis must not save switches") }
        val manual = ManualAnalysis()
        assertFalse(manual.allows(message, chats.isEnabled(account, message.talker)))
        assertTrue(manual.select(message))
        assertTrue(manual.allows(message, chats.isEnabled(account, message.talker)))
        assertFalse(chats.isEnabled(account, message.talker))
        assertFalse(manual.allows(message.copy(messageId = 43), false))
        assertFalse(manual.allows(message.copy(talker = "group@chatroom"), false))
        assertTrue(manual.allows(message.copy(messageId = 43), true))
    }

    @Test fun `returning to a message preserves its chosen input despite loaded context changes`() {
        val manual = ManualAnalysis()
        val chosen = message.copy(context = listOf(ContextMessage("我", "明天见？")))
        manual.select(chosen)
        assertEquals(chosen, manual.selectedInput(message))
        manual.select(message)
        assertEquals(chosen.key, manual.selectedInput(message)?.key)
        assertNull(manual.selectedInput(message.copy(text = "变了")))
        assertNull(ManualAnalysis().selectedInput(chosen))
    }

    @Test fun `multiple selections stay independent and invalid identities fail closed`() {
        val manual = ManualAnalysis()
        assertTrue(manual.select(message))
        assertTrue(manual.select(message.copy(messageId = 43)))
        assertTrue(manual.allows(message, false))
        assertTrue(manual.allows(message.copy(messageId = 43), false))
        for (invalid in listOf(message.copy(messageId = 0), message.copy(talker = ""),
            message.copy(text = " "), message.copy(text = "字".repeat(1001)))) {
            assertFalse(manual.select(invalid))
            assertNull(manual.selectedInput(invalid))
        }
    }
}
