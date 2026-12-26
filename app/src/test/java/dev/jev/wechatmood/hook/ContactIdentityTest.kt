package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class ContactIdentityTest {
    @Test fun trimsEveryColumnAndPrefersWechatNicknameOverLocalRemark() {
        val identity = ContactIdentity.fromColumns("  合成微信昵称  ", " 合成备注 ", " demo_alias ")!!
        assertEquals(ContactIdentity("合成微信昵称", "合成备注", "demo_alias"), identity)
        assertEquals("合成微信昵称", identity.speakerName)
    }

    @Test fun fallsBackToRemarkOnlyWhenNicknameIsMissing() {
        assertEquals("合成备注", ContactIdentity.fromColumns(" ", " 合成备注 ", null)!!.speakerName)
        assertEquals("合成微信昵称", ContactIdentity.fromColumns("合成微信昵称", null, null)!!.speakerName)
    }

    @Test fun nullAndWhitespaceOnlyContactRowsAreUnavailable() {
        assertNull(ContactIdentity.fromColumns(null, null, null))
        assertNull(ContactIdentity.fromColumns(" ", "\n", "\t"))
    }

    @Test fun aliasOnlyRowsDoNotInventASpeakerName() {
        val identity = ContactIdentity.fromColumns(null, null, " demo_alias ")!!
        assertEquals("", identity.speakerName)
        assertEquals("demo_alias", identity.alias)
    }
    @Test fun batchMergePreservesFirstNonblankColumnsAndFillsMissingColumnsIndependently() {
        val first = ContactIdentity.fromColumns("合成微信昵称", null, "demo_alias")!!
        val later = ContactIdentity.fromColumns("合成其他昵称", "合成备注", "other_alias")!!
        assertEquals(ContactIdentity("合成微信昵称", "合成备注", "demo_alias"), first.fillMissing(later))
        assertEquals(first, first.fillMissing(ContactIdentity()))
        val aliasOnly = ContactIdentity.fromColumns(null, null, "demo_alias")!!
        assertEquals(ContactIdentity("合成其他昵称", "合成备注", "demo_alias"), aliasOnly.fillMissing(later))
        val remarkOnly = ContactIdentity.fromColumns(null, "合成旧备注", null)!!
        assertEquals("合成其他昵称", remarkOnly.fillMissing(later).speakerName)
        assertEquals("合成旧备注", remarkOnly.fillMissing(later).remark)
    }

    @Test fun batchLookupUsesNormalizedIdsChunkedBoundParametersReadOnlyHandlesAndRateLimitedFailures() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt").readText()
        val batch = source.substringAfter("internal fun contactIdentities(").substringBefore("private fun contactIdentityFailed(")
        assertTrue(batch.contains("usernames.mapNotNull(::normalizeWxid).toSet()"))
        assertTrue(batch.contains("if (requested.isEmpty()) return emptyMap()"))
        assertTrue(batch.contains("handles.mapNotNull { it.get() }.distinct()"))
        assertTrue(batch.contains("databases.partition { database ->"))
        assertTrue(batch.contains("scope(database) == account"))
        assertTrue(batch.contains("preferred + others"))
        assertTrue(batch.contains("requested.chunked(400)"))
        assertTrue(batch.contains("""chunk.joinToString(",") { "?" }"""))
        assertTrue(batch.contains("SELECT username, nickname, conRemark, alias FROM rcontact WHERE username IN"))
        assertTrue(batch.contains("chunk.toTypedArray()"))
        assertTrue(batch.contains("if (username !in requested) continue"))
        assertTrue(batch.contains("ContactIdentity.fromColumns"))
        assertTrue(batch.contains("identities[username]?.fillMissing(identity) ?: identity"))
        assertTrue(batch.contains("onFailure(::contactIdentityFailed)"))
        assertFalse(Regex("openDatabase|execSQL|INSERT|UPDATE|DELETE|cursor.close\\(").containsMatchIn(batch))
    }


    @Test fun groupDisplayNamePrefersTrimmedRoomRemarkThenNickname() {
        assertEquals("合成群备注", ContactIdentity.fromColumns("合成昵称", " 合成群备注 ", null)!!.groupDisplayName)
        assertEquals("合成群名", ContactIdentity.fromColumns(" 合成群名 ", "  ", null)!!.groupDisplayName)
        assertEquals("", ContactIdentity().groupDisplayName)
    }

    @Test fun groupDisplayNameLookupUsesTheReadOnlyRoomQueryAndFailureRateLimit() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt").readText()
        val lookup = source.substringAfter("internal fun groupDisplayName(").substringBefore("/** Batch display identities")
        assertTrue(lookup.contains("talker.trim().takeIf { it.endsWith(\"@chatroom\") } ?: return null"))
        assertTrue(lookup.contains("SELECT conRemark, nickname FROM rcontact WHERE username = ? LIMIT 1"))
        assertTrue(lookup.contains("arrayOf(room)"))
        assertTrue(lookup.contains("preferred + others"))
        assertTrue(lookup.contains("onFailure(::contactIdentityFailed)"))
        assertFalse(Regex("openDatabase|execSQL|INSERT|UPDATE|DELETE|cursor.close\\(").containsMatchIn(lookup))
    }
}
