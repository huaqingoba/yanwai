package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextMessage
import dev.jev.wechatmood.core.MomentsCommentEntry
import dev.jev.wechatmood.core.MomentsCommentKind
import dev.jev.wechatmood.hook.MomentsContext
import dev.jev.wechatmood.hook.MomentsInteractions
import dev.jev.wechatmood.hook.MomentsLikeUser
import dev.jev.wechatmood.hook.MomentsVisibility
import dev.jev.wechatmood.core.QuotedMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

class AnalysisExportContentTest {
    @get:Rule val temp = TemporaryFolder()
    private val png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j7QAAAABJRU5ErkJggg=="

    @Test fun chatOriginKeepsDescriptionsQuoteContextAndOriginalImages() {
        val input = AnalysisInput("[视频] 12秒\n[链接] 标题 · 描述 · example.com\n[表情]\n[文件] a.pdf · 1.2 MB",
            "synthetic-chat", context = listOf(ContextMessage("合成发言方", "上下文原文", isAfterTarget = true,
                quoted = QuotedMessage("上下文引用", null, null, null))), speaker = "合成发言方",
            quoted = QuotedMessage("原文引用", "合成引用名", 1, "synthetic-id", "不可读取"),
            imageKey = "synthetic-image", imageIsEmoji = true, analysisScope = "最近 12 条", supplement = "合成补充")
        val content = AnalysisExportOrigin.fromChat(input, listOf(png))
        assertEquals(input.text, content.text)
        assertEquals("合成引用名", content.quotedName)
        assertEquals("原文引用", content.quotedText)
        assertEquals("不可读取", content.quotedUnavailable)
        assertEquals("上下文原文", content.context.single().text)
        assertEquals("上下文引用", content.context.single().quoted)
        assertTrue(content.context.single().after)
        assertEquals("最近 12 条", content.scope)
        assertEquals("合成补充", content.supplement)
        assertEquals(ExportMedia("emoji", "表情", png), content.media.single())
    }

    @Test fun missingChatPixelsAndMomentsMediaInteractionsKeepExplicitDescriptions() {
        val chat = AnalysisExportOrigin.fromChat(AnalysisInput("[图片] 说明", "synthetic-chat", imageKey = "image"), emptyList())
        assertEquals("missing", chat.media.single().kind)
        assertTrue(chat.media.single().caption.contains("原图未能保存"))
        val post = MomentsContext("synthetic-sns", "合成作者", "[位置] 合成地点", listOf("旧评论"), 100,
            true, "wxid_synthetic", imageCount = 1, commentImageCount = 1,
            commentEntries = listOf(MomentsCommentEntry("synthetic-text", MomentsCommentKind.TEXT, "合成评论"),
                MomentsCommentEntry("synthetic-image", MomentsCommentKind.IMAGE, "图片评论")),
            interactions = MomentsInteractions(listOf(MomentsLikeUser("wxid_synthetic_like", "合成点赞")),
                MomentsVisibility("部分可见"), 1), hasVideo = true)
        val moments = AnalysisExportOrigin.fromMoments(post, "正文+评论+图2", "合成补充", listOf(png, null))
        assertEquals("[位置] 合成地点", moments.text)
        assertTrue(moments.extraLines.contains("[视频]"))
        assertTrue(moments.extraLines.contains("点赞：合成点赞"))
        assertTrue(moments.extraLines.contains("可见范围：部分可见"))
        assertTrue(moments.extraLines.contains("评论：合成评论"))
        assertTrue(moments.extraLines.contains("评论：[图片评论]"))
        assertEquals(listOf("配图 1", "评论图片 1（原图未能保存，仅保留描述）"), moments.media.map { it.caption })
        val videoOnly = AnalysisExportOrigin.fromMoments(post.copy(text = "", imageCount = 0, commentImageCount = 0,
            commentEntries = emptyList()), "仅文字", "", hasVideo = true)
        assertEquals("[视频]", videoOnly.text)
    }

    @Test fun jsonRoundTripIsBoundedAndLegacyOrInvalidJsonIsSafe() {
        val source = AnalysisExportContent(text = "前文😀[链接] · example.com", media = listOf(ExportMedia("image", "合成", png)),
            context = listOf(ExportEntry("合成", "之后", 10, true, "引用")), extraLines = listOf("点赞：合成"))
        assertEquals(source, AnalysisExportContent.fromJson(source.toJson()))
        assertNull(AnalysisExportContent.fromJson(null))
        assertNull(AnalysisExportContent.fromJson("  "))
        assertNull(AnalysisExportContent.fromJson("{not-json"))
        assertEquals(AnalysisExportContent(), AnalysisExportContent.fromJson("{}"))
        val huge = AnalysisExportContent(text = "😀".repeat(9000), context = (0..62).map { ExportEntry(text = "x".repeat(1100)) },
            extraLines = (0..42).map { "x".repeat(600) }, media = (0..14).map { ExportMedia(caption = "x".repeat(600)) }).bounded()
        assertEquals(8000, huge.text.codePointCount(0, huge.text.length))
        assertTrue(huge.text.endsWith(ExportText.MARKER))
        assertEquals(60, huge.context.size)
        assertTrue(huge.context.last().text.endsWith(ExportText.MARKER))
        assertEquals(40, huge.extraLines.size)
        assertTrue(huge.extraLines.last().endsWith(ExportText.MARKER))
        assertEquals(12, huge.media.size)
        assertTrue(huge.extraLines.any { "媒体" in it })
        val oversizedUri = AnalysisExportContent(media = listOf(ExportMedia("image", "大图",
            "data:image/png;base64," + "A".repeat(AnalysisExportContent.MAX_DATA_URI_CHARACTERS + 1)))).bounded()
        assertEquals("missing", oversizedUri.media.single().kind)
        assertNull(oversizedUri.media.single().dataUri)
    }

    @Test fun imageUriValidationRequiresAnAllowedImageSignatureAndCapsDecodedBytes() {
        assertTrue(AnalysisExportMediaStore.validImageDataUri(png))
        assertArrayEquals(Base64.getDecoder().decode(png.substringAfter(',')), AnalysisExportMediaStore.dataUriBytes(png))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("data:text/plain;base64,SGVsbG8="))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("data:image/png;base64,SGVsbG8="))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("data:image/png;base64,\"iVBORw0KGgo=\""))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("javascript:alert(1)"))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("data:image/png;base64,${"A".repeat(AnalysisExportMediaStore.MAX_IMAGE_BYTES * 2)}"))
        assertTrue(AnalysisExportMediaStore.validImageDataUri("data:image/PNG;base64,iVBORw0KGgo="))
    }

    @Test fun mediaFilesUseHashNamesResolveSafelyAndDeleteOnlyUnreferencedFiles() {
        val directory = temp.newFolder("media")
        val content = AnalysisExportContent(media = listOf(ExportMedia("image", "1", png),
            ExportMedia("missing", "占位")))
        val persisted = AnalysisExportMediaStore.persist(directory, content)
        val fileName = persisted.media.first().file
        assertNotNull(fileName)
        assertNull(persisted.media.first().dataUri)
        assertTrue(requireNotNull(fileName).matches(Regex("[a-f0-9]{64}\\.png")))
        assertEquals(content.media.first().dataUri, AnalysisExportMediaStore.resolve(directory, persisted).media.first().dataUri)
        AnalysisExportMediaStore.deleteFiles(directory, persisted, setOf(requireNotNull(fileName)))
        assertTrue(directory.resolve(fileName).exists())
        AnalysisExportMediaStore.deleteFiles(directory, persisted)
        assertFalse(directory.resolve(fileName).exists())
        val traversal = AnalysisExportMediaStore.resolve(directory,
            AnalysisExportContent(media = listOf(ExportMedia(file = "../outside.png"))))
        assertEquals("missing", traversal.media.single().kind)
    }
}
