package dev.jev.wechatmood.core

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AnalysisAccountBoundaryTest {
    @Test fun coreAccountPolicyOnlyUsesTheInjectedHostBoundary() {
        val prefs = source("core/ModulePrefs")
        assertFalse(prefs.contains("hook.MessageSniffer") || prefs.contains("hook.ReplyDatabaseHistory"))
        assertTrue(prefs.contains("accounts?.analysisAccount(talker)"))
        assertTrue(prefs.contains("accounts?.accountScope(input) ?: pendingAccountScope()"))
        assertTrue(prefs.contains("input.accountScope == accounts?.accountScope(input)"))
        val host = source("hook/ReplyHostUi")
        assertTrue(host.indexOf("ModulePrefs.bindAccounts(ReplyDrawerAccountBridge)") in 0 until host.indexOf("ReplyPlusRow("))
        val adapter = source("hook/ReplyDrawerAccountBridge")
        assertTrue(adapter.contains("MessageSniffer.analysisAccount(talker)"))
        assertTrue(adapter.contains("ReplyDatabaseHistory.accountScope(input)"))
        assertTrue(adapter.contains("ReplyDatabaseHistory.pendingAccountScope()"))
        assertFalse(adapter.contains("Activity") || adapter.contains("SharedPreferences"))
    }

    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name.kt").readText()
}
