package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyContextSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsContextTest {
    private fun post() = MomentsContext("sns-123", "小林", "春天到了", listOf("周末去公园吗？"),
        1_800_000_000_000L, hasPhoto = true)

    @Test fun analysisCarriesPostTextCommentsAndAnAttachedImageInOneInput() {
        val input = post().analysisInput("data:image/jpeg;base64,AA==")
        assertEquals("朋友圈 · 作者：小林\n正文：春天到了\n可见评论：周末去公园吗？", input.text)
        assertEquals("moments", input.coverage.source)
        assertEquals("data:image/jpeg;base64,AA==", input.imageDataUri)
        assertTrue(input.imageAccompaniesText)
        assertFalse(input.imageUnavailable)
        assertNotNull(input.imageKey)
    }

    @Test fun unreadablePhotoIsMarkedForTextOnlyFallbackAndDisclosure() {
        val input = post().analysisInput(imageUnavailable = true)
        assertEquals("朋友圈 · 作者：小林\n正文：春天到了\n可见评论：周末去公园吗？", input.text)
        assertNull(input.imageDataUri)
        assertTrue(input.imageUnavailable)
        assertTrue(input.imageAccompaniesText)
    }

    @Test fun replyContextUsesOneFrozenPostWithoutChatHistoryAndCanAttachTheSamePhoto() {
        val context = post().replyContext(limit = 12, imageDataUri = "data:image/jpeg;base64,AA==")
        assertTrue(context.talker.startsWith("moments:"))
        assertEquals(ReplyContextSource.LOADED_PAGE, context.source)
        assertEquals(12, context.requestedMessages)
        assertEquals(1, context.messages.size)
        assertEquals("朋友圈 · 作者：小林\n正文：春天到了\n可见评论：周末去公园吗？", context.messages.single().text)
        assertEquals("小林", context.targetImage?.speaker)
        assertEquals("data:image/jpeg;base64,AA==", context.targetImage?.dataUri)
    }
}
