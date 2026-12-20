package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsCommentExtractionTest {
    @Test fun videoViewsDoNotSuppressVisiblePostPhotoCandidates() {
        val source = MomentsMenuTestSource.read("MomentsMenuTargetResolver.kt")

        assertTrue(source.contains("val imageViews = MediaImage.momentsImageViewsIn(row)"))
        assertFalse(source.contains("if (hasVideo) emptyList()"))
        assertTrue(source.contains("val hasPhoto = images.isNotEmpty()"))
        assertTrue(source.contains("hasVideo"))
    }

    @Test fun commentImageScanCoversNamedInteractionAreasWithoutIncludingPostMedia() {
        val source = MomentsMenuTestSource.read("MomentsMenuTargetResolver.kt")

        assertTrue(source.contains("className.contains(\"ImproveInteractionLayout\")"))
        assertTrue(source.contains("id == \"n94\" || id == \"r33\""))
        assertTrue(source.contains("commentImageViews(it, postImages)"))
        assertTrue(source.contains("viewIdName(view) in setOf(\"n96\", \"jc5\")"))
        assertTrue(source.contains("isDescendantOrSelf(media, view)"))
        assertTrue(source.contains("MOMENTS_COMMENT_TREE snsId="))
        assertTrue(source.contains("comment="))
        assertTrue(source.contains("SnsTimelineVideoView"))
        assertTrue(source.contains("commentTreeLogsToday >= 40"))
        assertTrue(source.contains("candidates.size >= 50"))
    }

    @Test fun detailCommentJoinsNicknameAndBodyWithoutRepeatingNickname() {
        assertEquals("高欣_240805：祝你周一来了上班✌",
            MomentsCommentExtraction.detailComment("高欣_240805", "祝你周一来了上班✌"))
        assertEquals("高欣_240805: 祝你周一来了上班✌",
            MomentsCommentExtraction.detailComment("高欣_240805", "高欣_240805: 祝你周一来了上班✌"))
        assertEquals("正文内容", MomentsCommentExtraction.detailComment("", "正文内容"))
        assertNull(MomentsCommentExtraction.detailComment("昵称", "  "))
    }

    @Test fun timelineCommentTextSplitsIntoTrimmedNonemptyLines() {
        assertEquals(
            listOf("昵称: 第一条", "回复X: 第二条"),
            MomentsCommentExtraction.listCommentLines("  昵称: 第一条  \n\n 回复X: 第二条 \n"),
        )
    }

    @Test fun presentStructuredContainerSuppressesFallbackEvenWhenItHasNoComments() {
        assertEquals(emptyList<String>(), MomentsCommentExtraction.visibleCandidates(
            structuredCandidates = emptyList(),
            fallbackCandidates = listOf("昵称", "正文内容", "高欣_240805，徐东旭 18115826880 等 2 人觉得很赞"),
            author = "帖子作者",
            body = "正文内容",
        ))
        assertEquals(listOf("结构评论：保留"), MomentsCommentExtraction.visibleCandidates(
            structuredCandidates = listOf("结构评论：保留"),
            fallbackCandidates = listOf("不应读取的回退文本"),
            author = "帖子作者",
            body = "正文内容",
        ))
        assertEquals(listOf("旧版评论文本"), MomentsCommentExtraction.visibleCandidates(
            structuredCandidates = null,
            fallbackCandidates = listOf("旧版评论文本"),
            author = "帖子作者",
            body = "正文内容",
        ))
    }

    @Test fun visibleCommentSelectionKeepsMoreThanSixRowsForMultiSelect() {
        val comments = (1..12).map { "可见评论条目 $it" }
        assertEquals(12, MomentsCommentExtraction.visibleCandidates(comments, emptyList(), "作者", "正文").size)
    }

    @Test fun hostResolverReadsOnlyObservedDetailAndTimelineCommentFields() {
        val source = MomentsMenuTestSource.read("MomentsMenuTargetResolver.kt")
        val detail = source.substringAfter("private fun detailPageComments(")
            .substringBefore("private fun improveTimelineComments(")
        val timeline = source.substringAfter("private fun improveTimelineComments(")
            .substringBefore("private fun textById(")
        val exclusions = source.substringAfter("private fun isExcludedCommentSubtree(")
            .substringBefore("private fun viewIdName(")

        assertTrue(detail.contains("viewIdName(item) != \"c8b\""))
        assertTrue(detail.contains("textById(item, \"p_\")"))
        assertTrue(detail.contains("textById(item, \"p2\")"))
        assertFalse(detail.contains("\"pc\"") || detail.contains("\"n7c\""))
        assertTrue(timeline.contains("endsWith(\"ImproveCommentView\")"))
        assertTrue(timeline.contains("textById(view, \"c6p\")"))
        assertTrue(timeline.contains("MomentsCommentExtraction.listCommentLines"))
        assertTrue(exclusions.contains("MomentsInlineAnalysisCard"))
        assertTrue(exclusions.contains("SnsLikesTextView"))
        assertTrue(exclusions.contains("id == \"hbr\" || id == \"n9v\""))
        assertTrue(source.contains("MomentsCommentExtraction.visibleCandidates("))
        assertTrue(source.contains("structuredCandidates == null"))
        assertTrue(source.contains("MOMENTS_COMMENTS snsId=\$snsId count=\${comments.size}"))
    }
}
