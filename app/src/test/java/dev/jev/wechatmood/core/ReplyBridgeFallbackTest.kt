package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.ContactBackground
import dev.jev.wechatmood.reply.ReplyContactKey
import dev.jev.wechatmood.support.ReplyBridgeHarness
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReplyBridgeFallbackTest {
    @get:Rule val folder = TemporaryFolder()
    private val accountA = AnalysisCacheKey.digest("account-a")
    private val accountB = AnalysisCacheKey.digest("account-b")
    private val a = requireNotNull(ReplyContactKey.of(accountA, "wxid_same_talker"))
    private val b = requireNotNull(ReplyContactKey.of(accountB, "wxid_same_talker"))
    private val saved = ContactBackground("仅账号 A 的长期档案", "background-v1")

    @Test fun disconnectedBackgroundReadRestoresEncryptedDiskSnapshotAfterReopen() {
        val directory = folder.newFolder()
        ReplyBridgeHarness(directory).use { it.seed(a, saved) }
        assertTrue(directory.listFiles()!!.none { it.readText().contains(saved.text) })
        ReplyBridgeHarness(directory).use { assertEquals(saved, it.background(a)) }
    }

    @Test fun missingOrOutdatedSnapshotPreservesTheTransportFailure() {
        ReplyBridgeHarness(folder.newFolder()).use { h ->
            assertThrows(SettingsConnectionUnavailableException::class.java) { h.background(a) }
            h.seed(a, saved, "install:2")
            assertThrows(SettingsConnectionUnavailableException::class.java) { h.background(a) }
            h.seed(a, saved, "old-install:3")
            assertThrows(SettingsConnectionUnavailableException::class.java) { h.background(a) }
        }
    }

    @Test fun roleChangeDuringDisconnectedReadRejectsTheOldFallback() {
        ReplyBridgeHarness(folder.newFolder()).use { h ->
            h.seed(a, saved)
            h.request = {
                h.current = ReplyBridgeHarness.settings(roles = 4)
                throw SettingsConnectionUnavailableException(IllegalStateException("connection died"))
            }
            assertThrows(IllegalStateException::class.java) { h.background(a) }
            assertEquals(4L, h.current.rolesRevision)
        }
    }

    @Test fun sameTalkerAcrossTwoAccountsNeverInheritsTheOtherDiskFallback() {
        val directory = folder.newFolder()
        val other = ContactBackground("账号 B 的不同档案", "background-v2")
        ReplyBridgeHarness(directory).use { h ->
            h.seed(a, saved)
            assertThrows(SettingsConnectionUnavailableException::class.java) { h.background(b) }
            h.seed(b, other)
            assertEquals(saved, h.background(a))
            assertEquals(other, h.background(b))
        }
        ReplyBridgeHarness(directory).use { h ->
            assertEquals(other, h.background(b))
            assertEquals(saved, h.background(a))
        }
    }
}
