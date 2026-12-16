package dev.jev.wechatmood.reply

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReplyCoachingLibraryTest {
    private val accountA = "a".repeat(64)
    private val accountB = "b".repeat(64)
    private val coach = ReplyCoaching(ReplyScene.INVITE, "回应邀约并确认时间", "对方问周末安排", "时间尚未确定，不要替对方做决定",
        "周末你更想看电影还是去走走？", "把日期改成你们都方便的一天。")
    private val values = mutableMapOf<String, String>()

    private fun library(account: String? = accountA) = ReplyPhraseLibrary(account,
        { values[it] }, { key, value -> if (value == null) values.remove(key) != null else { values[key] = value; true } })

    @Test fun coachingIsBoundedAndParsesOnlyTheDocumentedSceneAndFields() {
        val parsed = ReplyCoaching.read(coach.json())
        assertEquals(coach, parsed)
        assertTrue(coach.display().contains("练习题："))
        assertNull(ReplyCoaching.read(JSONObject().put("scene", "UNKNOWN")))
        assertThrows(IllegalArgumentException::class.java) {
            coach.copy(goal = "x".repeat(301))
        }
    }

    @Test fun libraryKeepsExplicitLocalSavesAcrossReopenAndSeparatesAccounts() {
        val first = library().save("周末邀约", ReplyScene.INVITE, "周六下午一起看电影吗？", coach, now = 12)
        val edited = library().save("婉拒临时邀约", ReplyScene.DECLINE, "这周临时安排有点满，下次提前约我呀。", now = 20)
        assertEquals(listOf(edited, first), library().list())
        assertEquals(listOf(edited, first), library().list()) // A new instance reloads only persisted text.
        assertTrue(library(accountB).list().isEmpty())
        assertTrue(library(null).list().isEmpty())
        assertFalse(values.values.single().contains(accountA))
        assertEquals(coach, library().list().last().coaching)

        library().delete(first.id)
        assertEquals(listOf(edited), library().list())
    }

    @Test fun libraryRequiresVerifiedAccountAndRejectsInvalidOrUnboundedInput() {
        assertFalse(library("not-a-hash").available)
        assertThrows(IllegalStateException::class.java) {
            library(null).save("拒绝", ReplyScene.DECLINE, "现在不方便")
        }
        assertThrows(IllegalArgumentException::class.java) {
            library().save(" ", ReplyScene.CONNECT, "稍后再说")
        }
        assertThrows(IllegalArgumentException::class.java) {
            library().save("太长", ReplyScene.CONNECT, "话".repeat(ReplyPhraseLibrary.MAX_TEXT_LENGTH + 1))
        }
    }

    @Test fun corruptedOrOversizedSavedDataFailsClosed() {
        val key = library().let { requireNotNull(it.list()); "reply_phrases_" +
            dev.jev.wechatmood.core.AnalysisCacheKey.digest("reply-phrases-v1", accountA) }
        values[key] = "not-json"
        assertThrows(Exception::class.java) { library().list() }
        values[key] = JSONArray(List(ReplyPhraseLibrary.MAX_PHRASES + 1) { JSONObject() }).toString()
        assertThrows(Exception::class.java) { library().list() }
    }
}
