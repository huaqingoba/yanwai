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
        assertTrue(source.contains("viewIdName(it) in setOf(\"n96\", \"jc5\")"))
        assertTrue(source.contains("isDescendantOrSelf(media, view)"))
        assertTrue(source.contains("MOMENTS_COMMENT_TREE snsId="))
        assertTrue(source.contains("comment="))
        assertTrue(source.contains("SnsTimelineVideoView"))
        assertTrue(source.contains("commentTreeLogsToday >= 40"))
        assertTrue(source.contains("candidates.size >= 50"))
    }

    @Test fun companyAndPostMetadataCannotBecomeCommentsThroughEitherCandidatePath() {
        val metadata = listOf("@合成企业", "合成作者@合成企业", "合成作者", "合成正文", "刚刚")
        assertEquals(emptyList<String>(), MomentsCommentExtraction.visibleCandidates(
            metadata, listOf("回退内容不应读取"), "合成作者", "合成正文"))
        assertEquals(emptyList<String>(), MomentsCommentExtraction.visibleCandidates(
            null, metadata, "合成作者", "合成正文"))
        val realComments = listOf("合成同事：照片拍得真好", "@合成同事 你看下这个")
        assertEquals(realComments, MomentsCommentExtraction.visibleCandidates(
            null, metadata + realComments, "合成作者", "合成正文"))
    }

    @Test fun filteredCompanySuffixLeavesOnePostImageWithoutAnyCommentEvidence() {
        val comments = MomentsCommentExtraction.visibleCandidates(null, listOf("@合成企业"), "合成作者", "合成正文")
        val post = MomentsContext("demo-sns", "合成作者", "合成正文", comments, 100,
            true, "wxid_demo_contact", imageCount = 1)
        val input = post.analysisInput()
        assertTrue(post.commentEntries.isEmpty())
        assertEquals(0, post.commentImageCount)
        assertEquals(1, input.imageExpectedCount)
        assertEquals(0, input.coverage.scanned)
        assertFalse(input.text.contains("评论"))
        assertFalse(input.analysisScope.contains("评论"))
        val origin = dev.jev.wechatmood.report.AnalysisExportOrigin.fromMoments(post, input.analysisScope, "")
        assertEquals("配图 1（原图未能保存，仅保留描述）", origin.media.single().caption)
        assertFalse(origin.extraLines.any { it.startsWith("评论：") })
    }

    @Test fun fallbackTextAndFinalImageEntriesExcludePostSubtreesAndPostImageIndices() {
        val source = MomentsMenuTestSource.read("MomentsMenuTargetResolver.kt")
        val fallback = source.substringAfter("val fallbackCandidates =").substringBefore("return MomentsCommentExtraction.visibleCandidates")
        assertTrue(fallback.contains("textViews(row, excludePostMetadata = true)"))
        assertTrue(fallback.contains("textViews(sibling, excludePostMetadata = true)"))
        assertTrue(source.contains("if (excludePostMetadata && isPostMetadata(view))"))
        val metadata = source.substringAfter("private fun isPostMetadata(").substringBefore("private fun visitCommentViews(")
        assertTrue(metadata.contains("isPostMedia(view, emptyList())"))
        assertTrue(metadata.contains("setOf(\"kbq\", \"cut\", \"n93\")"))
        val media = source.substringAfter("private fun isPostMedia(").substringBefore("private fun logCommentTree(")
        assertTrue(media.contains("generateSequence(view as View?) { it.parent as? View }"))
        assertTrue(media.contains("ImproveVideoFrameLayout"))
        assertTrue(media.contains("SnsTimelineVideoView"))
        assertTrue(media.contains("ThumbPlayerVideoView"))
        assertTrue(media.contains("isDescendantOrSelf(media, view) || isDescendantOrSelf(view, media)"))
        val content = source.substringAfter("private fun commentContent(").substringBefore("private fun textById(")
        assertTrue(content.contains("val comments = visibleComments(row, author, body, detail, timeline)"))
        assertTrue(content.contains("if (owner != null && isPostMedia(owner, postImages)) return@imageLoop"))
        assertEquals(2, Regex("val imageIndex = postImageCount \\+ images.size").findAll(content).count())
        assertTrue(content.contains("it in postImageCount until (postImageCount + images.size)"))
    }

    @Test fun detailCommentJoinsNicknameAndBodyWithoutRepeatingNickname() {
        assertEquals("合成联系人_123：祝你周一来了上班✌",
            MomentsCommentExtraction.detailComment("合成联系人_123", "祝你周一来了上班✌"))
        assertEquals("合成联系人_123: 祝你周一来了上班✌",
            MomentsCommentExtraction.detailComment("合成联系人_123", "合成联系人_123: 祝你周一来了上班✌"))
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
            fallbackCandidates = listOf("昵称", "正文内容", "合成联系人_123，合成点赞者 demo_123 等 2 人觉得很赞"),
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
