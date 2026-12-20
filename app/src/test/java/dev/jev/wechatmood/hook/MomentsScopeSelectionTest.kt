package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.MomentsCommentEntry
import dev.jev.wechatmood.core.MomentsCommentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsScopeSelectionTest {
    private val comments = listOf(
        MomentsCommentEntry("c0-text", MomentsCommentKind.TEXT, "甲：好看", commentIndex = 0),
        MomentsCommentEntry("c0-image", MomentsCommentKind.IMAGE, "评论图片 1", commentIndex = 0, imageIndex = 1),
        MomentsCommentEntry("c1-text", MomentsCommentKind.TEXT, "乙：周末见", commentIndex = 1),
    )

    private fun post() = MomentsContext("sns-select", "作者", "正文文本", listOf("甲：好看", "乙：周末见"),
        1_800_000_000_000L, hasPhoto = true, imageCount = 1, commentImageCount = 1, commentEntries = comments)

    @Test fun imageCommentIsRepresentedByTwoIndependentOrderedRows() {
        assertEquals(listOf(MomentsCommentKind.TEXT, MomentsCommentKind.IMAGE, MomentsCommentKind.TEXT),
            comments.map { it.kind })
        assertEquals(0, comments[0].commentIndex)
        assertEquals(1, comments[1].imageIndex)
        assertEquals(0, comments[1].commentIndex)
    }

    @Test fun choosingOneCommentTextExcludesOtherCommentsAndPostText() {
        val input = post().analysisInput(scope = MomentsAnalysisScope(text = false, imageIndices = emptySet(),
            commentIndices = setOf(2)))
        assertEquals("朋友圈 · 作者：作者\n评论：\n1. 乙：周末见", input.text)
        assertFalse(input.text.contains("甲：好看"))
        assertFalse(input.text.contains("正文文本"))
        assertEquals(0, input.imageExpectedCount)
        assertTrue(input.analysisScope.contains("评论1"))
    }

    @Test fun choosingTwoCommentsFormatsOnlyTheSelectedEntriesAsNumberedLines() {
        val input = post().analysisInput(scope = MomentsAnalysisScope(text = false, imageIndices = emptySet(),
            commentIndices = setOf(0, 2)))
        assertEquals("朋友圈 · 作者：作者\n评论：\n1. 甲：好看\n2. 乙：周末见", input.text)
        assertFalse(input.text.contains("评论图片 1"))
    }

    @Test fun choosingOnlyCommentImageKeepsItsGlobalIndexAfterPostImages() {
        val postUri = "data:image/jpeg;base64,POST"
        val commentUri = "data:image/jpeg;base64,COMMENT"
        val input = post().analysisInput(imageDataUris = listOf(postUri, commentUri),
            scope = MomentsAnalysisScope(text = false, imageIndices = setOf(1), commentIndices = setOf(1)))
        assertEquals(listOf(commentUri), input.selectedImageDataUris)
        assertEquals(1, input.imageExpectedCount)
        assertFalse(input.imageUnavailable)
        assertTrue(input.text.endsWith("（含评论图片 1 张）"))
        assertTrue(input.analysisScope.contains("评论图1"))
    }

    @Test fun failedSelectedCommentImageKeepsExpectedCountAndUnavailableState() {
        val input = post().analysisInput(imageDataUris = listOf("data:image/jpeg;base64,POST", null),
            scope = MomentsAnalysisScope(text = false, imageIndices = setOf(1), commentIndices = setOf(1)))
        assertEquals(1, input.imageExpectedCount)
        assertTrue(input.imageUnavailable)
        assertTrue(input.selectedImageDataUris.isEmpty())
    }

    @Test fun replyScopeFiltersCommentsAndImagesTogether() {
        val context = post().replyContext(1, imageDataUris = listOf(
            "data:image/jpeg;base64,POST", "data:image/jpeg;base64,COMMENT",
        ))
        val selected = MomentsReplyScope.apply(context, MomentsAnalysisScope(text = false,
            imageIndices = setOf(1), commentIndices = setOf(2)))
        assertEquals(listOf("乙：周末见"), selected.momentsVisibleComments)
        assertEquals("朋友圈 · 作者：作者\n评论：\n1. 乙：周末见", selected.messages.single().text)
        assertFalse(selected.messages.single().text.contains("正文文本"))
        assertEquals(1, selected.momentsImageCount)
        assertEquals(0, selected.momentsPostImageCount)
        assertEquals("data:image/jpeg;base64,COMMENT", selected.targetImage?.dataUri)
    }

    @Test fun replyScopeCanSubmitOnlyOneCommentWithoutPostTextOrImages() {
        val context = post().replyContext(1, imageDataUris = listOf(
            "data:image/jpeg;base64,POST", "data:image/jpeg;base64,COMMENT",
        ))
        val selected = MomentsReplyScope.apply(context, MomentsAnalysisScope(text = false,
            imageIndices = emptySet(), commentIndices = setOf(2)))
        assertTrue(selected.messages.single().text.contains("乙：周末见"))
        assertEquals(listOf("乙：周末见"), selected.momentsVisibleComments)
        assertTrue(selected.targetImages.isEmpty())
        assertEquals(0, selected.momentsImageCount)
    }

    @Test fun replyScopeAnnotatesTheSelectedCommentImageWithoutAddingUnselectedText() {
        val context = post().replyContext(1, imageDataUris = listOf(
            "data:image/jpeg;base64,POST", "data:image/jpeg;base64,COMMENT",
        ))
        val selected = MomentsReplyScope.apply(context, MomentsAnalysisScope(text = false,
            imageIndices = setOf(1), commentIndices = setOf(1)))
        assertTrue(selected.messages.single().text.endsWith("（含评论图片 1 张）"))
        assertFalse(selected.messages.single().text.contains("甲：好看"))
        assertFalse(selected.messages.single().text.contains("乙：周末见"))
        assertTrue(selected.momentsVisibleComments.isEmpty())
    }

    @Test fun labelIncludesSelectedCommentAndImageCounts() {
        val label = MomentsAnalysisScope(text = true, imageIndices = setOf(1), commentIndices = setOf(0, 1))
            .label(2, comments)
        assertTrue(label.contains("正文"))
        assertTrue(label.contains("评论1"))
        assertTrue(label.contains("图1"))
        assertTrue(label.contains("评论图1"))
    }
}
