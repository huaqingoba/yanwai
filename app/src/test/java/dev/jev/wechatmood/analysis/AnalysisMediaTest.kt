package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.hook.MessageContext
import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AnalysisMediaTest {
    private val image = "data:image/jpeg;base64,/9j/2Q=="
    private val config = ReplySettings.fromInput("https://example.test/v1", "fake", "vision", ThinkingEffort.HIGH)
    private fun settings(enabled: Boolean = true) = RuntimeSettings(1, false, "install",
        intent = IntentSettings(config), analysisMediaEnabled = enabled)
    private fun answer() = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
        .put("message", JSONObject().put("content", """{"emotion":"平静","probabilities":{"平静":1},"intent":"可能在分享","concern":"无法判断","tone":"表达平和"}""")))).toString()

    @Test fun missingMediaSettingDefaultsEnabledAndDisabledInputsDropImageBytes() {
        assertEquals("analysis_media_enabled", AnalysisMedia.KEY)
        assertTrue(AnalysisMedia.enabled { null })
        assertFalse(AnalysisMedia.enabled { false })
        val input = AnalysisInput("朋友圈正文", "moment", imageKey = "sns:1:image", imageDataUri = image,
            imageAccompaniesText = true)
        assertEquals(image, AnalysisMedia.requestInput(input, true).imageDataUri)
        val textOnly = AnalysisMedia.requestInput(input, false)
        assertNull(textOnly.imageDataUri)
        assertEquals("朋友圈正文", textOnly.text)
    }

    @Test fun imageAndEmojiSwitchesClassifyPicturesStickersAndReadableEmojiSeparately() {
        val picture = MessageContext.collect(MessageMetadata(3, 0, "<image>private</image>", "friend", 3), 0) { null }!!
        val sticker = MessageContext.collect(MessageMetadata(47, 0, "<emoji>private</emoji>", "friend", 4), 0) { null }!!
        val emoji = MessageContext.collect(MessageMetadata(1, 0, "🙂", "friend", 5), 0) { null }!!
        assertFalse(picture.imageIsEmoji)
        assertTrue(sticker.imageIsEmoji)
        assertTrue(emoji.imageIsEmoji)

        assertTrue(AnalysisMedia.blocked(picture, imageEnabled = false, emojiEnabled = true))
        assertFalse(AnalysisMedia.blocked(sticker, imageEnabled = false, emojiEnabled = true))
        assertTrue(AnalysisMedia.blocked(sticker, imageEnabled = true, emojiEnabled = false))
        assertFalse(AnalysisMedia.blocked(emoji, imageEnabled = true, emojiEnabled = false))
        val textEmoji = AnalysisMedia.requestInput(emoji, imageEnabled = true, emojiEnabled = false)
        assertEquals("🙂", textEmoji.text)
        assertNull(textEmoji.imageKey)
        assertNull(textEmoji.imageDataUri)
        assertEquals("已关闭表情分析", AnalysisMedia.disabledMessage(emoji))
    }

    @Test fun analysisSendsTextAndImageTogetherAndDisabledSettingSendsOnlyText() = runBlocking {
        val input = AnalysisInput("春天到了", "moment", imageKey = "sns:1:image", imageDataUri = image,
            imageAccompaniesText = true)
        for (enabled in listOf(true, false)) {
            var calls = 0
            val mood = AnalysisRouter.analyze(input, settings(enabled), { cfg, payload ->
                calls++
                assertEquals(config.effort, cfg.effort)
                val content = payload.getJSONArray("messages").getJSONObject(1).get("content")
                if (enabled) {
                    assertTrue(content is JSONArray)
                    val parts = content as JSONArray
                    assertEquals("text", parts.getJSONObject(0).getString("type"))
                    assertTrue(parts.getJSONObject(0).getString("text").contains("春天到了"))
                    assertEquals(image, parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
                } else {
                    assertTrue(content is String)
                    assertFalse(payload.toString().contains("image_url"))
                    assertTrue((content as String).contains("春天到了"))
                }
                answer()
            })
            assertFalse(mood.intentFailed)
            assertEquals(1, calls)
            assertEquals(!enabled, mood.detail.contains("图片分析已关闭"))
        }
    }

    @Test fun unsupportedVisionRetriesOnceAsTextAndMarksImageEvidence() = runBlocking {
        val input = AnalysisInput("春天到了", "moment", imageKey = "sns:1:image", imageDataUri = image,
            imageAccompaniesText = true)
        var calls = 0
        val result = AnalysisRouter.analyze(input, settings(), { _, payload ->
            calls++
            if (calls == 1) throw ReplyRequestFailure(ReplyFailureKind.IMAGE_UNSUPPORTED, reportDetail = "unsupported")
            assertFalse(payload.toString().contains("image_url"))
            answer()
        })
        assertEquals(2, calls)
        assertTrue(result.detail.contains("模型不支持图片，已改用纯文字分析"))
    }

    @Test fun unavailableImagesRemainAValidTextOnlyRequest() = runBlocking {
        val input = AnalysisInput("正文", "moment", imageKey = "sns:2:image", imageDataUri = null,
            imageAccompaniesText = true, imageUnavailable = true)
        var calls = 0
        val result = AnalysisRouter.analyze(input, settings(), { _, payload ->
            calls++
            assertFalse(payload.toString().contains("image_url"))
            answer()
        })
        assertEquals(1, calls)
        assertTrue(result.detail.contains("图片未能读取，已改用纯文字分析"))
    }
}
