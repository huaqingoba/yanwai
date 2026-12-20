package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsExportWorkflowTest {
    @Test fun resultAndRetryGateExposeFailureDetails() {
        val moment = SavedMoment("sns-1", MomentsAuthor("id", "name"), 1L, "", false)
        val failure = MomentsExportResult(moment, MomentsExportStatus.FAILED, 2, message = "HTTP 503", failureReason = "HTTP 503")
        assertFalse(failure.ok)
        assertEquals(2, failure.mediaCount)
        assertEquals("HTTP 503", failure.failureReason)
        assertTrue(MomentsExportResult(moment, MomentsExportStatus.SUCCESS).ok)
        assertTrue(MomentsExportResult(moment, MomentsExportStatus.SKIPPED).ok)
        var time = 1_000L
        val gate = MomentsExportRetryGate { time }
        gate.recordFailure("url")
        time += 2_999
        assertFalse(gate.shouldAttempt("url"))
        time++
        assertTrue(gate.shouldAttempt("url"))
    }
    @Test fun cancelledStatusIsDistinctFromSuccess() {
        val moment = SavedMoment("sns", MomentsAuthor("id"), 1L, "", false)
        assertFalse(MomentsExportResult(moment, MomentsExportStatus.CANCELLED).ok)
    }

    @Test fun pureVideoAndLinkUseMarkdownOnlyInTheMarkdownDocument() {
        val post = SavedMoment("sns", MomentsAuthor("wxid_1", "吴霞"), 1L, "", false)
        val videoUrl = "https:" + "/" + "/mpvideo.qpic.cn/v.mp4"
        val video = MomentsExportResource(videoUrl, MediaKind.VIDEO, "01")
        val videoDocs = MomentsExportDocumentsBuilder.build(post, "sns", listOf(video),
            listOf(MomentsExportMediaFile(video, "01.mp4")), emptyList())
        assertTrue(videoDocs.markdown.contains("# 吴霞（wxid_1）"))
        assertTrue(videoDocs.markdown.contains("（无正文）"))
        assertTrue(videoDocs.markdown.contains("[视频 1](01.mp4)"))

        val url = "https:" + "/" + "/example.com/post"
        val linkDocs = MomentsExportDocumentsBuilder.build(post.copy(body = url), "sns", emptyList(), emptyList(), emptyList())
        assertTrue(linkDocs.text.contains("查看链接：\n$url"))
        assertFalse(linkDocs.text.contains("[链接]($url)"))
        assertTrue(linkDocs.markdown.contains("[链接]($url)"))
        val labelled = MomentsExportDocumentsBuilder.build(post.copy(body = "阅读 [官网]($url)"),
            "sns", emptyList(), emptyList(), emptyList())
        assertTrue(labelled.markdown.contains("[官网]($url)"))
    }

    @Test fun nineImagesAndCommentPictureKeepStableFileReferences() {
        val images = (1..9).map { number ->
            MomentsExportResource("https:" + "/" + "/mmsns.qpic.cn/$number.jpg", MediaKind.IMAGE, "%02d".format(number))
        }
        val commentUrl = "https:" + "/" + "/mmsns.qpic.cn/comment.jpg"
        val comment = MomentsExportResource(commentUrl, MediaKind.IMAGE, "comment_01", 0, 1)
        val post = SavedMoment("sns", MomentsAuthor("wxid_1", "吴霞"), 1L, "", false,
            comments = listOf("吴霞: 有意思 $commentUrl"))
        val resources = images + comment
        val files = resources.map { MomentsExportMediaFile(it, "${it.fileStem}.jpg") }
        val docs = MomentsExportDocumentsBuilder.build(post, "sns", resources, files, emptyList())
        assertTrue(docs.markdown.contains("图片 10 张"))
        assertTrue(docs.markdown.contains("![图 9](09.jpg)"))
        assertTrue(docs.markdown.contains("[评论图 1](comment_01.jpg)"))
        assertTrue(docs.text.contains("评论图 1 (comment_01.jpg)"))
        assertTrue(docs.text.contains(commentUrl))
    }

    @Test fun placeholderFailureIsDocumentedAsUnexportedLinkNotMediaFile() {
        val url = "http:" + "//shmmsns.qpic.cn/mmsns/token/0"
        val post = SavedMoment("sns", MomentsAuthor("wxid_1", "吴霞"), 1L, "", false)
        val resource = MomentsExportResource(url, MediaKind.IMAGE, "01")
        val docs = MomentsExportDocumentsBuilder.build(
            post,
            "sns",
            listOf(resource),
            emptyList(),
            listOf(MomentsExportFailure(resource, MomentsMediaValidation.PLACEHOLDER_120)),
        )

        assertTrue(docs.text.contains("- 图 1：下载失败（占位图，未导出） 链接: $url"))
        assertTrue(docs.markdown.contains("- 图 1：下载失败（占位图，未导出） 链接: $url"))
        assertFalse(docs.text.contains("01.png"))
        assertFalse(docs.markdown.contains("![图 1](01.png)"))
    }
}
