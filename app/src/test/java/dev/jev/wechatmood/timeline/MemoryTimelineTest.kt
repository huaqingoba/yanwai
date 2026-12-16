package dev.jev.wechatmood.timeline

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.memory.FactEvidenceSource
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.report.withReportHistory
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MemoryTimelineTest {
    private val talker = "friend"
    private val scope = TimelineScope("a".repeat(64), talker)

    private fun text(id: Long, at: Long, value: String, sent: Int = 0) =
        MessageMetadata(1, sent, value, talker, id, at)

    private fun read(rows: List<MessageMetadata>, facts: List<MemoryFact> = emptyList()) =
        withReportHistory(talker, rows) { history, _ -> MemoryTimeline.read(history, facts) }

    @Test fun scansCompleteHistoryAndKeepsEarliestRepeatedTopicMediaInvitationAndExperienceEvidence() {
        val rows = listOf(
            text(10, 1_000, "周末要不要一起吃饭"),
            text(20, 2_000, "我喜欢去旅行", sent = 1),
            MessageMetadata(34, 0, "不应读取的语音正文", talker, 30, 3_000, "private-file-path"),
            text(40, 4_000, "上次我们一起去旅行拍了照片"),
            text(50, 5_000, "周末一起去吃饭好吗，最近还聊旅行"),
        )
        val snapshot = read(rows)
        assertEquals(rows.size, snapshot.total)
        assertEquals(rows.size, snapshot.readable)
        assertEquals(1_000L, snapshot.firstAt)
        val topic = snapshot.events.single { it.kind == "topic:旅行" }
        assertEquals("反复聊到旅行", topic.title)
        assertEquals(3, topic.count)
        assertEquals(listOf(20L, 50L), topic.evidence.map { it.id })
        assertEquals(listOf(10L, 50L), snapshot.events.single { it.kind == "invitation" }.evidence.map { it.id })
        assertEquals(40L, snapshot.events.single { it.kind == "experience" }.evidence.first().id)
        val voice = snapshot.events.single { it.kind == "media:语音:0" }
        assertEquals(30L, voice.evidence.single().id)
        assertFalse(snapshot.toString().contains("不应读取的语音正文"))
        assertFalse(snapshot.toString().contains("private-file-path"))
        val first = snapshot.events.single { it.kind == "first-readable" }
        assertEquals(10L, first.evidence.single().id)
        assertTrue(first.note.contains(MemoryTimeline.SCOPE_NOTICE) || first.note.contains("不是绝对第一次"))
        assertTrue(snapshot.events.all { event -> event.evidence.all { it.id > 0 && it.time > 0 } })
    }

    @Test fun profileFactsOnlyAttachWhenSourceIdTimeSpeakerAndQuoteMatchReadableMessage() {
        val source = text(20, 2_000, "我喜欢去旅行", sent = 1)
        val valid = MemoryFact("出游偏好", "喜欢旅行", "我喜欢去旅行", "我", 20, 2_000,
            evidenceSources = listOf(FactEvidenceSource(20, 2_000, "我", "我喜欢去旅行")))
        val wrongQuote = valid.copy(topic = "编造线索", quote = "我最喜欢月球", evidenceSources =
            listOf(FactEvidenceSource(20, 2_000, "我", "我最喜欢月球")))
        val wrongDate = valid.copy(topic = "错误日期", time = 9_000, evidenceSources =
            listOf(FactEvidenceSource(20, 9_000, "我", "我喜欢去旅行")))
        val snapshot = read(listOf(source), listOf(valid, wrongQuote, wrongDate))
        assertTrue(snapshot.events.any { it.kind == "fact:${valid.key}" })
        assertFalse(snapshot.events.any { it.title == "编造线索" || it.title == "错误日期" })
    }

    @Test fun sensitiveTopicsStartHiddenAndHideDeleteChoicesStayScopedAcrossRescans() {
        val birthday = text(1, 1_000, "我的生日是六月十日")
        val snapshot = read(listOf(birthday))
        val event = snapshot.events.single { it.kind == "topic:生日" }
        assertTrue(event.sensitive)
        assertEquals(TimelineVisibility.HIDDEN, TimelineChoices.visibility(scope, event, emptyMap()))
        assertEquals(TimelineVisibility.VISIBLE, TimelineChoices.visibility(scope, event,
            mapOf(event.id to TimelineVisibility.VISIBLE.name)))
        val deleted = mapOf(event.id to TimelineVisibility.DELETED.name)
        assertEquals(TimelineVisibility.DELETED, TimelineChoices.visibility(scope, event, deleted))
        val other = TimelineScope("b".repeat(64), talker)
        assertNotEquals(scope.eventId(event.kind), other.eventId(event.kind))
        assertTrue(MemoryTimeline.SCOPE_NOTICE.contains("当前可读历史"))
    }

    @Test fun modelNamesCannotAddEventsChangeEvidenceIdsOrClaimAbsoluteFirsts() {
        val event = TimelineEvent(scope.eventId("topic:旅行"), "聊到旅行", "topic:旅行", 1,
            listOf(TimelineEvidence(40, 4_000, "对方", "一起去旅行")), false, "按原文核对")
        val settings = dev.jev.wechatmood.reply.ReplySettings.fromInput("https://example.org", "key", "model")
        val payload = TimelineNaming.payload(settings, listOf(event))
        val userData = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
            .getJSONArray("events").getJSONObject(0)
        assertEquals(event.id, userData.getString("event_id"))
        assertEquals("40", userData.getJSONArray("evidence").getJSONObject(0).getString("message_id"))
        assertTrue(payload.getJSONArray("messages").getJSONObject(0).getString("content").contains("不新增"))
        assertEquals("一起聊旅行", TimelineNaming.parse(response("[{\"event_id\":\"${event.id}\",\"name\":\"一起聊旅行\"}]"), listOf(event))[event.id])
        assertFalse(MemoryTimeline.validTitle("第一次旅行"))
        assertFalse(MemoryTimeline.validTitle("最早聊旅行"))
        assertThrows(IllegalArgumentException::class.java) {
            TimelineNaming.parse(response("[{\"event_id\":\"${event.id}\",\"name\":\"第一次旅行\"}]"), listOf(event))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TimelineNaming.parse(response("[{\"event_id\":\"forged\",\"name\":\"旅行回忆\"}]"), listOf(event))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TimelineNaming.parse(response("[{\"event_id\":\"${event.id}\",\"name\":\"旅行\"},{\"event_id\":\"fake\",\"name\":\"生日\"}]"), listOf(event))
        }
    }

    private fun response(names: String) = JSONObject().put("choices", JSONArray().put(JSONObject()
        .put("finish_reason", "stop").put("message", JSONObject().put("content", "{\"names\":$names}")))).toString()
}
