package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyImage
import dev.jev.wechatmood.reply.ReplyMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsReplyScopeTest {
    private fun context() = ReplyContext(
        talker = "moments:post",
        messages = listOf(ReplyMessage(7, "对方", 1_700_000_000_000L, "朋友圈正文和评论")),
        targetImage = ReplyImage(7, "作者", 1_700_000_000_000L, "data:image/jpeg;base64,one"),
        targetImages = listOf(
            ReplyImage(7, "作者", 1_700_000_000_000L, "data:image/jpeg;base64,one"),
            ReplyImage(7, "作者", 1_700_000_000_000L, ""),
            ReplyImage(7, "作者", 1_700_000_000_000L, "data:image/jpeg;base64,three"),
        ),
        momentsMode = true,
        momentsImageCount = 3,
        momentsImageUnavailable = true,
        momentsVisibleComments = listOf("真实评论"),
        momentsTargetComment = "真实评论",
    )

    @Test fun textOnlyClearsEvidenceAndDropsAllImages() {
        val result = MomentsReplyScope.apply(context(), MomentsAnalysisScope(text = true, imageIndices = emptySet()))
        assertEquals("朋友圈正文和评论", result.messages.single().text)
        assertTrue(result.targetImages.isEmpty())
        assertEquals(0, result.momentsImageCount)
        assertFalse(result.momentsImageUnavailable)
        assertEquals("真实评论", result.momentsTargetComment)
    }

    @Test fun imageSubsetPreservesIndicesAndMarksSelectedMissingSlot() {
        val result = MomentsReplyScope.apply(context(), MomentsAnalysisScope(text = false, imageIndices = setOf(2, 1)))
        assertEquals(listOf("", "data:image/jpeg;base64,three"), result.targetImages.map { it.dataUri })
        assertEquals("", result.targetImage?.dataUri)
        assertEquals(2, result.momentsImageCount)
        assertTrue(result.momentsImageUnavailable)
        assertEquals("", result.messages.single().text)
        val otherSubset = MomentsReplyScope.apply(context(), MomentsAnalysisScope(text = false, imageIndices = setOf(0, 1)))
        assertTrue(result.fingerprint != otherSubset.fingerprint)
    }

    @Test(expected = IllegalArgumentException::class)
    fun emptyTextAndImageSelectionIsRejected() {
        MomentsReplyScope.apply(context(), MomentsAnalysisScope(text = false, imageIndices = emptySet()))
    }
}
