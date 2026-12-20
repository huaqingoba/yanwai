package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextMessage
import dev.jev.wechatmood.reply.NearbyWeather
import dev.jev.wechatmood.reply.ReplyAmbient
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class AnalysisStateTest {
    @Test fun targetAndHistoryAreEncodedAsEvidenceWithTimeAndSpeakerBoundaries() {
        val older = Instant.parse("2026-10-01T12:00:00Z").toEpochMilli()
        val targetTime = older + 3 * 60 * 60_000L
        val payload = AnalysisState.build(AnalysisInput("先休息了", "friend", listOf(
            ContextMessage("对方", "今天好累", older, 1),
            ContextMessage("我", "早点睡吧", older + 60_000, 2)),
            messageId = 3, createdAt = targetTime, zoneId = "UTC", speaker = "对方"))
        assertEquals("先休息了", payload.getString("message"))
        assertEquals(2, payload.getJSONArray("context").length())
        assertEquals(1, payload.getInt("time_block"))
        assertEquals(3, payload.getInt("speaker_turn"))
        assertTrue(payload.getString("time_note").contains("两小时间隔"))
    }

    @Test fun postTargetContextIsMarkedAndNeverCountedAsPriorTargetEvidence() {
        val beforeAt = 1_000L
        val targetAt = 2_000L
        val afterAt = 3_000L
        val input = AnalysisInput("目标", "friend", listOf(
            ContextMessage("我", "之前", beforeAt, 1),
            ContextMessage("对方", "后来", afterAt, 3, isAfterTarget = true),
        ), messageId = 2, createdAt = targetAt, zoneId = "UTC", contextBeforeLimit = 1, contextAfterLimit = 1)
        val state = AnalysisState.build(input)
        val context = state.getJSONArray("context")
        assertEquals(2, context.length())
        val after = context.getJSONObject(1)
        assertTrue(after.getBoolean("is_after_target"))
        assertEquals(0, after.getInt("minutes_after_target"))
        assertTrue(state.getString("time_note").contains("is_after_target=true"))
        val prompt = LlmEmotionProtocol.payload(input, dev.jev.wechatmood.reply.ReplySettings.empty())
            .getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(prompt.contains("之后的消息不能当成目标发送时已经知道的语境"))
    }

    @Test fun afterZeroKeepsTheExistingAnalysisStateJsonByteForByte() {
        val input = AnalysisInput("好", "friend", messageId = 7, createdAt = 1_000,
            speaker = "对方", zoneId = "UTC")
        val coverage = input.coverage
        val expected = org.json.JSONObject()
            .put("message", input.text).put("message_source", "text")
            .put("quoted_message", org.json.JSONObject.NULL).put("speaker", input.speaker)
            .put("message_id", input.messageId).put("sent_at_ms", input.createdAt)
            .put("sent_at", "1970-01-01T00:00:01Z").put("timezone", input.zoneId)
            .put("gap_from_previous_minutes", org.json.JSONObject.NULL)
            .put("different_day_from_previous", org.json.JSONObject.NULL)
            .put("time_block", 0).put("speaker_turn", 1).put("context", org.json.JSONArray())
            .put("context_coverage", org.json.JSONObject().put("source", coverage.source).put("count", 0)
                .put("scanned", coverage.scanned).put("omitted_media", coverage.omittedMedia)
                .put("unavailable", coverage.unavailable).put("omitted_text", coverage.omittedText)
                .put("unavailable_voice", coverage.unavailableVoice).put("invalid_time", coverage.invalidTime)
                .put("truncated", coverage.truncated).put("oldest_sent_at", org.json.JSONObject.NULL)
                .put("latest_sent_at", org.json.JSONObject.NULL))
            .put("time_note", "判断目标消息发送时的表达，不推测阅读时的心理。间隔和跨天已由程序计算；" +
                "time_block 仅按两小时间隔分组，不代表新话题或消气。speaker_turn 仅把同一发送者两分钟内的连续文字分组。" +
                "旧情绪不能自动延续，隔夜也不能自动清零；当前明确重提的问题仍可能未解决。" +
                "时间 null 表示未知；context 只有目标之前的文字和语音转写，省略的媒体和缺失历史不是无事发生。" +
                "voice_transcript 仅为语音转成的文字，可能识别错误；不包含音调、哭腔、语速等声音证据。" +
                "voice_state 为 FAILED 的语音内容未知，不得据此推断态度、赞同或拒绝。" +
                "quoted_message 是当前消息引用的旧内容，只作理解回复的依据，不代表当前发送者的原话、情绪或最近一轮对话。" +
                "引用的显示名不能确定身份，原发送时间未知；message 为 null 表示引用内容不可读，不推测图片或文件内容。")
        assertEquals(expected.toString(), AnalysisState.build(input.copy(contextAfterLimit = 0)).toString())
        assertFalse(AnalysisState.build(input.copy(contextAfterLimit = 0)).has("ambient"))
    }

    @Test fun freshAmbientIsEvidenceAndChangesOnlyTheAmbientAnalysisKey() {
        val now = System.currentTimeMillis()
        val input = AnalysisInput("好", "friend", zoneId = "UTC", ambient = ReplyAmbient(
            city = "杭州市", locatedAt = now, weather = NearbyWeather(now, 21.4, 3)))
        val evidence = AnalysisState.build(input)
        assertEquals("杭州市", evidence.getJSONObject("ambient").getString("my_approximate_city"))
        assertEquals("阴", evidence.getJSONObject("ambient").getJSONObject("my_nearby_weather").getString("conditions"))
        assertNotEquals(input.copy(ambient = ReplyAmbient()).key, input.key)
        val expired = input.copy(ambient = ReplyAmbient(city = "杭州市", locatedAt = now - ReplyAmbient.MAX_AGE))
        assertEquals(input.copy(ambient = ReplyAmbient()).key, expired.key)

        val prompt = LlmEmotionProtocol.payload(input, dev.jev.wechatmood.reply.ReplySettings.empty())
            .getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(prompt.contains("ambient 是本地时间、城市和附近天气，只用于理解语境，不是聊天证据。"))
        val userEvidence = org.json.JSONObject(AnalysisState.llmContent(input) as String)
        assertTrue(userEvidence.has("ambient"))
    }

    @Test fun imageIsTheCurrentTargetAndTextAndImageCanShareOneUserPayload() {
        val input = AnalysisInput("旅行照片", "moments:1", imageKey = "sns:1:image",
            imageDataUri = "data:image/jpeg;base64,AA==", imageAccompaniesText = true)
        val content = AnalysisState.llmContent(input) as org.json.JSONArray
        assertEquals("text", content.getJSONObject(0).getString("type"))
        val textPayload = content.getJSONObject(0).getString("text")
        assertTrue(textPayload.contains("旅行照片"))
        assertEquals("旅行照片", org.json.JSONObject(textPayload).getString("message"))
        assertEquals("image_url", content.getJSONObject(1).getString("type"))
        assertEquals("旅行照片", AnalysisState.build(input.copy(imageDataUri = null)).getString("message"))
    }

    @Test fun selectedMultipleImagesAreSentAsSeparateImagePartsAndScopeIsDisclosed() {
        val input = AnalysisInput("图文", "moments:1", imageKey = "sns:1:image", imageAccompaniesText = true,
            imageDataUris = listOf("data:image/jpeg;base64,AA==", "data:image/jpeg;base64,BB=="),
            imageExpectedCount = 2, analysisScope = "文字 + 全部图片")
        val content = AnalysisState.llmContent(input) as org.json.JSONArray
        assertEquals(3, content.length())
        assertEquals("文字 + 全部图片", org.json.JSONObject(content.getJSONObject(0).getString("text")).getString("analysis_scope"))
        assertEquals("data:image/jpeg;base64,BB==", content.getJSONObject(2).getJSONObject("image_url").getString("url"))
    }

    @Test fun learnedArchiveIsAnalysisEvidenceWhileVoiceStyleUsesTheSystemStyleSection() {
        val withoutLearnedContext = org.json.JSONObject(AnalysisState.llmContent(AnalysisInput("好", "friend")) as String)
        assertFalse(withoutLearnedContext.toString().contains("contact_profile"))
        assertFalse(withoutLearnedContext.toString().contains("contact_voice_style"))
        val withLearnedContext = org.json.JSONObject(AnalysisState.llmContent(AnalysisInput("好", "friend",
            contactProfile = "{\"contact_memory\":[]}", contactVoiceStyle = "习惯短句")) as String)
        val background = withLearnedContext.getJSONObject("contact_background")
        assertTrue(background.has("contact_profile"))
        assertFalse(background.has("contact_voice_style"))
    }

    @Test fun supplementIsEvidenceAndGuidesBothPromptsOnlyWhenPresent() {
        val base = AnalysisInput("这周加班很多", "moments:1")
        val supplement = "这是我同事，想看他是不是在阴阳我"
        val withoutEvidence = org.json.JSONObject(AnalysisState.llmContent(base) as String)
        val withInput = base.copy(supplement = supplement)
        val withEvidence = org.json.JSONObject(AnalysisState.llmContent(withInput) as String)
        assertFalse(withoutEvidence.has("supplement"))
        assertEquals(supplement, withEvidence.getString("supplement"))

        val llmWithout = LlmEmotionProtocol.payload(base, dev.jev.wechatmood.reply.ReplySettings.empty())
            .getJSONArray("messages").getJSONObject(0).getString("content")
        val llmWith = LlmEmotionProtocol.payload(withInput, dev.jev.wechatmood.reply.ReplySettings.empty())
            .getJSONArray("messages").getJSONObject(0).getString("content")
        val intentWithout = IntentProtocol.payload(base, dev.jev.wechatmood.reply.ReplySettings.empty())
            .getJSONArray("messages").getJSONObject(0).getString("content")
        val intentWith = IntentProtocol.payload(withInput, dev.jev.wechatmood.reply.ReplySettings.empty())
            .getJSONArray("messages").getJSONObject(0).getString("content")
        val guidance = "supplement 是用户给出的本次分析背景或意图补充"
        assertFalse(llmWithout.contains(guidance))
        assertFalse(intentWithout.contains(guidance))
        assertTrue(llmWith.contains(guidance))
        assertTrue(intentWith.contains(guidance))
    }
}
