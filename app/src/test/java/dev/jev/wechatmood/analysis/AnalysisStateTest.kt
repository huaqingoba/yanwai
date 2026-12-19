package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextMessage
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
}
