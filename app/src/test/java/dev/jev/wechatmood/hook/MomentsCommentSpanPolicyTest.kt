package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsCommentSpanPolicyTest {
    @Test fun excludesOnlyRecognizedEmojiSpanClasses() {
        assertTrue(MomentsCommentSpanPolicy.isEmojiSpanClass("com.tencent.mm.EmojiDrawableSpan"))
        assertTrue(MomentsCommentSpanPolicy.isEmojiSpanClass("com.example.CustomEmotionSpan"))
        assertTrue(MomentsCommentSpanPolicy.isEmojiSpanClass("com.example.SmileySpan"))
        assertFalse(MomentsCommentSpanPolicy.isEmojiSpanClass("android.text.style.ImageSpan"))
        assertFalse(MomentsCommentSpanPolicy.isEmojiSpanClass("com.example.CommentPhotoSpan"))
    }

    @Test fun requiresPositiveDrawableIntrinsicDimensions() {
        assertTrue(MomentsCommentSpanPolicy.hasValidDrawable(48, 36))
        assertFalse(MomentsCommentSpanPolicy.hasValidDrawable(0, 36))
        assertFalse(MomentsCommentSpanPolicy.hasValidDrawable(48, -1))
    }

    @Test fun assignsSpansToNonemptyCommentLinesAndLeavesImageOnlyLinesUnattached() {
        val text = "有意思 \uFFFC\n\n\uFFFC\n下一条 \uFFFC"

        assertEquals(0, MomentsCommentSpanPolicy.commentIndex(text, 4, 5))
        assertEquals(null, MomentsCommentSpanPolicy.commentIndex(text, 7, 8))
        assertEquals(1, MomentsCommentSpanPolicy.commentIndex(text, 13, 14))
    }

    @Test fun sortsImagesByCommentThenSpanPositionWithUnattachedImagesLast() {
        val positions = listOf(
            MomentsCommentSpanPosition(commentIndex = 1, start = 18, end = 19),
            MomentsCommentSpanPosition(commentIndex = null, start = 30, end = 31),
            MomentsCommentSpanPosition(commentIndex = 0, start = 12, end = 13),
            MomentsCommentSpanPosition(commentIndex = 0, start = 4, end = 5),
        )

        assertEquals(listOf(4, 12, 18, 30), MomentsCommentSpanPolicy.ordered(positions).map { it.start })
    }

    @Test fun photoLabelAndMaskViewsWinOverOverlappingDecorativeCandidates() {
        assertTrue(MomentsImageCandidatePolicy.dedupPriority("MaskImageView", "", "") >
            MomentsImageCandidatePolicy.dedupPriority("android.widget.ImageView", "", ""))
        assertTrue(MomentsImageCandidatePolicy.dedupPriority("ImageView", "", "图片") >
            MomentsImageCandidatePolicy.dedupPriority("android.widget.ImageView", "", ""))
    }
}
