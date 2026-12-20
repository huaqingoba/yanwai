package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyContextSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsContextTest {
    private fun post() = MomentsContext("sns-123", "小林", "春天到了", listOf("小周：周末去公园吗？"),
        1_800_000_000_000L, hasPhoto = true)

    @Test fun analysisCarriesPostTextCommentsAndAnAttachedImageInOneInput() {
        val input = post().analysisInput("data:image/jpeg;base64,AA==")
        assertEquals("朋友圈 · 作者：小林\n正文：春天到了\n评论：\n1. 小周：周末去公园吗？", input.text)
        assertEquals("moments", input.coverage.source)
        assertEquals("data:image/jpeg;base64,AA==", input.imageDataUri)
        assertTrue(input.imageAccompaniesText)
        assertFalse(input.imageUnavailable)
        assertNotNull(input.imageKey)
    }

    @Test fun unreadablePhotoIsMarkedForTextOnlyFallbackAndDisclosure() {
        val input = post().analysisInput(imageUnavailable = true)
        assertEquals("朋友圈 · 作者：小林\n正文：春天到了\n评论：\n1. 小周：周末去公园吗？", input.text)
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
        assertEquals("朋友圈 · 作者：小林\n正文：春天到了\n评论：\n1. 小周：周末去公园吗？", context.messages.single().text)
        assertEquals("小林", context.targetImage?.speaker)
        assertEquals("data:image/jpeg;base64,AA==", context.targetImage?.dataUri)
        assertTrue(context.momentsMode)
    }

    @Test fun selectedAnalysisScopeControlsTextAndImagesAndContactTalker() {
        val authorPost = post().copy(authorUsername = "wxid_author", imageCount = 3)
        val uris = listOf("data:image/jpeg;base64,AA==", "data:image/jpeg;base64,BB==", "data:image/jpeg;base64,CC==")
        val onlyText = authorPost.analysisInput(imageDataUris = uris,
            scope = MomentsAnalysisScope(text = true, imageIndices = emptySet()))
        assertNull(onlyText.imageKey)
        assertTrue(onlyText.text.contains("春天到了"))
        val imageTwo = authorPost.analysisInput(imageDataUris = uris,
            scope = MomentsAnalysisScope(text = true, imageIndices = setOf(1)))
        assertEquals(listOf(uris[1]), imageTwo.selectedImageDataUris)
        assertTrue(imageTwo.text.contains("春天到了"))
        assertNotEquals(onlyText.key, imageTwo.key)
        val onlyImages = authorPost.analysisInput(imageDataUris = uris, scope = MomentsAnalysisScope(text = false))
        assertFalse(onlyImages.text.contains("春天到了"))
        assertEquals(3, onlyImages.selectedImageDataUris.size)
        assertEquals("wxid_author", onlyImages.talker)
    }

    @Test fun arbitraryImageSubsetKeepsItsIndicesInTheInputAndCacheIdentity() {
        val authorPost = post().copy(authorUsername = "wxid_author", imageCount = 3)
        val uris = listOf("data:image/jpeg;base64,AA==", "data:image/jpeg;base64,BB==", "data:image/jpeg;base64,CC==")
        val selected = authorPost.analysisInput(imageDataUris = uris,
            scope = MomentsAnalysisScope(text = false, imageIndices = setOf(2, 0), commentIndices = emptySet()))
        assertEquals("", selected.text)
        assertEquals(listOf(uris[0], uris[2]), selected.selectedImageDataUris)
        assertEquals(2, selected.imageExpectedCount)
        assertEquals("图2", selected.analysisScope)
        assertNotEquals(authorPost.analysisInput(imageDataUris = uris).key, selected.key)
        assertNotEquals(selected.key, authorPost.analysisInput(imageDataUris = uris,
            scope = MomentsAnalysisScope(text = false, imageIndices = setOf(1, 2))).key)
    }

    @Test fun noImagePostHasOnlyTextAndCandidateRulesRejectDecorativeViews() {
        val textPost = post().copy(hasPhoto = false, imageCount = 0)
        val input = textPost.analysisInput(scope = MomentsAnalysisScope.DEFAULT)
        assertEquals("正文+评论1", input.analysisScope)
        assertNull(input.imageKey)
        assertFalse(MomentsImageCandidatePolicy.accepts("android.widget.ImageView", "avatar", "", 120f, 120f))
        assertFalse(MomentsImageCandidatePolicy.accepts("EmojiImageView", "", "", 120f, 120f))
        assertFalse(MomentsImageCandidatePolicy.accepts("android.widget.ImageView", "small_icon", "", 24f, 24f))
        assertTrue(MomentsImageCandidatePolicy.accepts("com.tencent.mm.ui.QImageView", "", "", 140f, 110f))
        assertTrue(MomentsImageCandidatePolicy.accepts("MaskImageView", "jc5", "图片第1张共3张", 120.6f, 120.6f))
        assertFalse(MomentsImageCandidatePolicy.accepts("ImageView", "r2", "", 36.3f, 22.6f))
        assertTrue(MomentsImageCandidatePolicy.accepts("android.widget.ImageView", "sns_photo", "", 140f, 110f))
    }

    @Test fun evidenceTruncatesAtWholeCommentLinesWithinOneThousandCodePoints() {
        val comments = (1..12).map { "昵称$it：${"🙂".repeat(100)}" }
        val longPost = MomentsContext("sns-long", "作者", "", comments, 1_800_000_000_000L,
            hasPhoto = false, imageCount = 0)
        val evidence = longPost.analysisInput(scope = MomentsAnalysisScope(text = false,
            imageIndices = emptySet())).text
        val lines = evidence.lines()
        val commentLines = comments.mapIndexed { index, comment -> "${index + 1}. $comment" }
        assertTrue(evidence.codePointCount(0, evidence.length) <= 1000)
        assertEquals("朋友圈 · 作者：作者", lines.first())
        assertEquals("评论：", lines[1])
        assertTrue(lines.drop(2).isNotEmpty())
        assertTrue(lines.drop(2).all { it in commentLines })
        assertTrue(lines.drop(2).size < commentLines.size)
    }

    @Test fun oversizedFirstCommentDoesNotLeaveAnEmptyCommentHeading() {
        val oversizedComment = "小周：${"🙂".repeat(1000)}"
        val longPost = MomentsContext("sns-oversized", "小林", "", listOf(oversizedComment),
            1_800_000_000_000L, hasPhoto = false, imageCount = 0)
        val evidence = longPost.analysisInput(scope = MomentsAnalysisScope(text = false,
            imageIndices = emptySet())).text
        assertEquals("朋友圈 · 作者：小林", evidence)
    }

    @Test fun analysisInputCarriesThePerRequestSupplement() {
        val input = post().analysisInput(supplement = "这是同事，想了解这句话的意图")
        assertEquals("这是同事，想了解这句话的意图", input.supplement)
    }

    @Test fun everyMomentsReplyImageIsPreservedAndMarkedAsCommentContext() {
        val images = (1..3).map { "data:image/jpeg;base64,$it" }
        val context = post().replyContext(1, imageDataUris = images)
        assertEquals(3, context.targetImages.size)
        assertTrue(context.momentsMode)
        assertEquals(1, context.messages.size)
    }

    @Test fun failedMomentsCaptureKeepsItsImageSlotForLaterSelections() {
        val context = post().copy(imageCount = 3).replyContext(1,
            imageDataUris = listOf("data:image/jpeg;base64,one", null, "data:image/jpeg;base64,three"))
        assertEquals(3, context.targetImages.size)
        assertEquals("", context.targetImages[1].dataUri)
        assertEquals("data:image/jpeg;base64,three", context.targetImages[2].dataUri)
        assertEquals("data:image/jpeg;base64,one", context.targetImage?.dataUri)
        assertTrue(context.momentsImageUnavailable)
    }
}
