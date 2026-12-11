package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class ConversationSwitchesTest {
    private val account = AnalysisCacheKey.digest("account-a")
    @Test fun `contacts and groups default off and remember only their own opt in`() {
        var disk = emptySet<String>()
        fun open() = ConversationSwitches(disk) { disk = it; true }
        val first = open()
        assertFalse(first.isEnabled(account, "alice"))
        assertFalse(first.isEnabled(account, "group@chatroom"))
        assertTrue(first.setEnabled(account, "alice", true))
        assertTrue(first.isEnabled(account, "alice"))
        assertFalse(first.isEnabled(account, "bob"))
        assertFalse(first.isEnabled(account, "group@chatroom"))
        assertTrue(first.setEnabled(account, "group@chatroom", true))
        val restarted = open()
        assertTrue(restarted.isEnabled(account, "alice"))
        assertTrue(restarted.isEnabled(account, "group@chatroom"))
        assertTrue(restarted.setEnabled(account, "alice", false))
        assertFalse(open().isEnabled(account, "alice"))
        assertTrue(open().isEnabled(account, "group@chatroom"))
        assertFalse(disk.any { it.contains("alice") || it.contains("chatroom") })
    }

    @Test fun `unidentified chat cannot be enabled`() {
        val settings = ConversationSwitches(emptySet()) { error("Must not save an unknown chat") }
        for (talker in listOf(null, "", " ")) {
            assertFalse(settings.isEnabled(account, talker))
            assertFalse(settings.setEnabled(account, talker, true))
        }
    }

    @Test fun `failed writes preserve last confirmed state`() {
        var writable = true
        val settings = ConversationSwitches(emptySet()) { writable }
        settings.setEnabled(account, "alice", true)
        writable = false
        assertFalse(settings.setEnabled(account, "alice", false))
        assertTrue(settings.isEnabled(account, "alice"))
        assertFalse(settings.setEnabled(account, "bob", true))
        assertFalse(settings.isEnabled(account, "bob"))
    }
}
