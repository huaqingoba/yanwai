package dev.jev.wechatmood.reply

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MomentsReplyOptionsTest {
    private val settings = ReplySettings.fromInput("https://example.com", "key", "model")

    @Test fun `Moments payload targets the selected visible comment and includes style and length direction`() {
        val base = ReplyContext("wxid_author", listOf(ReplyMessage(5, "对方", 1700000000000,
            "朋友圈正文\n可见评论：小周：照片拍得真好")), momentsMode = true,
            momentsSnsId = "sns-5", momentsVisibleComments = listOf("小周：照片拍得真好"),
            momentsTargetComment = "小周：照片拍得真好")
        val direction = MomentsReplyOptions.direction("", MomentsReplyTone.SINCERE, MomentsReplyLength.ONE_SENTENCE)
        val payload = ReplyProtocol.payload(settings, base, "", direction, "知识")
        val messages = payload.getJSONArray("messages")
        val system = messages.getJSONObject(0).getString("content")
        val evidence = JSONObject(messages.getJSONObject(1).getString("content"))
        assertEquals("小周：照片拍得真好", evidence.getString("moments_target_comment"))
        assertTrue(system.contains("针对其中这条可见评论回应"))
        assertTrue(evidence.getString("direction").contains("只生成一句话"))
        assertTrue(evidence.getString("direction").contains("表达真诚具体的关注"))
    }

    @Test fun `no target means reply to whole post and tone presets are single selectable and cancellable`() {
        val context = ReplyContext("wxid_author", listOf(ReplyMessage(5, "对方", 1700000000000,
            "朋友圈正文\n可见评论：小周：照片拍得真好")), momentsMode = true)
        val payload = ReplyProtocol.payload(settings, context, "", "", "")
        val evidence = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertFalse(evidence.has("moments_target_comment"))
        assertTrue(payload.getJSONArray("messages").getJSONObject(0).getString("content")
            .contains("若不存在，则评论整条朋友圈"))
        assertTrue(MomentsReplyOptions.direction("", null, MomentsReplyLength.SHORT).contains("优先一条自然评论"))
        assertFalse(MomentsReplyOptions.direction("", null, MomentsReplyLength.SHORT).contains("【朋友圈评论语气】"))
        assertTrue(MomentsReplyOptions.direction("", MomentsReplyTone.HUMOROUS, MomentsReplyLength.FULLER)
            .contains("可以有轻微幽默感"))
    }

    @Test fun `comfortable density retains current candidate sizing and compact mode is denser`() {
        assertEquals(8, MomentsCandidateDensity.COMFORTABLE.paddingVerticalDp)
        assertEquals(14f, MomentsCandidateDensity.COMFORTABLE.textSizeSp, 0f)
        assertTrue(MomentsCandidateDensity.COMPACT.rowGapDp < MomentsCandidateDensity.COMFORTABLE.rowGapDp)
        assertTrue(MomentsCandidateDensity.COMPACT.textSizeSp < MomentsCandidateDensity.COMFORTABLE.textSizeSp)
    }

    @Test fun `long custom direction cannot truncate required length and tone presets`() {
        val direction = MomentsReplyOptions.direction("补充".repeat(2000), MomentsReplyTone.RESTRAINED,
            MomentsReplyLength.FULLER)
        assertTrue(direction.length <= 2000)
        assertTrue(direction.contains("最多两三句"))
        assertTrue(direction.contains("表达克制简洁"))
    }
}
