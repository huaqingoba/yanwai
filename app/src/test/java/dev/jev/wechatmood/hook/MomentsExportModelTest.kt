package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.TimeZone

class MomentsExportModelTest {
    @Test
    fun stripsEnglishAndChineseTrailingPunctuation() {
        val start = "https:" + "//"
        val text = "${start}example.com/a(b)).,； ${start}mmsns.qpic.cn/a.jpg）。 ${start}mmsns.qpic.cn/a.jpg"
        assertEquals(
            listOf("${start}example.com/a", "${start}mmsns.qpic.cn/a.jpg"),
            MomentsLinkExtractor.urls(text),
        )
    }

    @Test
    fun stopsBinaryUrlBeforeFollowingProtobufVarintTag() {
        val url = "http:" + "//shmmsns.qpic.cn/mmsns/token/0"
        val blob = url.toByteArray(Charsets.US_ASCII) + byteArrayOf(0x28, 0x01)

        assertEquals(listOf(MomentsMediaRef(url, MediaKind.IMAGE)), MomentsLinkExtractor.mediaUrls(blob))
    }

    @Test
    fun stopsTextUrlsBeforeQuotesAndCommas() {
        assertEquals(
            listOf("https://example.com/one", "https://example.com/two"),
            MomentsLinkExtractor.urls("https://example.com/one' https://example.com/two, then stop"),
        )
    }

    @Test
    fun detectsPlaceholderPngAndTinyImageThresholds() {
        assertEquals(MomentsMediaValidation.PLACEHOLDER_120, MomentsMediaValidation.failureReason(png(120, 120), 5_093))
        assertEquals(null, MomentsMediaValidation.failureReason(png(120, 120), 10 * 1024L))
        assertEquals(MomentsMediaValidation.SMALL_ICON, MomentsMediaValidation.failureReason(png(64, 64), 4_000))
        assertEquals(null, MomentsMediaValidation.failureReason(png(65, 64), 4_000))
    }

    @Test
    fun triesHttpBeforeHttpsForMediaUrls() {
        assertEquals(
            listOf("http://mmsns.qpic.cn/a.jpg", "https://mmsns.qpic.cn/a.jpg"),
            MomentsMediaUrlCandidates.forUrl("https://mmsns.qpic.cn/a.jpg"),
        )
    }

    @Test
    fun groupsQpicImageSizeVariantsWithoutCombiningDifferentTokens() {
        val first = "https:" + "//shmmsns.qpic.cn/mmsns/token-a/0"
        val firstLarge = "https:" + "//shmmsns.qpic.cn/mmsns/token-a/1508"
        val second = "http:" + "//mmsns.qpic.cn/mmsns/token-b/0"

        assertEquals(
            listOf(listOf(first, firstLarge), listOf(second)),
            MomentsMediaUrlCandidates.groupVariants(listOf(first, firstLarge, second)),
        )
    }

    @Test
    fun scansLengthPrefixedUrlsAndClassifiesMedia() {
        val prefix = "https:" + "//"
        val image = "${prefix}mmsns.qpic.cn/a.jpg"
        val video = "${prefix}mpvideo.qpic.cn/a"
        val other = "${prefix}example.com/file"
        val blob = byteArrayOf(0x12, image.length.toByte()) + image.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0x1a, video.length.toByte()) + video.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0x22, other.length.toByte()) + other.toByteArray(Charsets.US_ASCII)
        assertEquals(
            listOf(
                MomentsMediaRef(image, MediaKind.IMAGE),
                MomentsMediaRef(video, MediaKind.VIDEO),
                MomentsMediaRef(other, MediaKind.UNKNOWN),
            ),
            MomentsLinkExtractor.mediaUrls(blob),
        )
    }

    @Test
    fun namesPreserveAuthorIdentityAndUseRequestedTimeZone() {
        val author = MomentsAuthor("wxid_123", "小王")
        val sameNameOtherId = MomentsAuthor("wxid_456", "小王")
        val timestamp = Instant.parse("2026-12-20T00:43:00Z").toEpochMilli()
        assertEquals("小王_wxid_123", MomentsExportNaming.authorDir(author))
        assertFalse(MomentsExportNaming.authorDir(author) == MomentsExportNaming.authorDir(sameNameOtherId))
        assertEquals("wxid_123", MomentsExportNaming.authorDir(MomentsAuthor("wxid_123", "")))
        assertEquals(
            "2026-12-20_08-43_小王_wxid_123_ns_123456789",
            MomentsExportNaming.momentDir(timestamp, author, "sns_123456789", TimeZone.getTimeZone("Asia/Shanghai")),
        )
        assertEquals("2026-12-20 00:43:00", MomentsExportNaming.formatTime(timestamp, TimeZone.getTimeZone("UTC")))
        assertEquals("post_3", MomentsExportNaming.uniqueName("post", setOf("POST", "post_2")))
    }

    @Test
    fun sanitizesInvalidCharactersAndTruncatesByCodePoint() {
        val emojis = MomentsExportNaming.sanitizeFileName("😀😀😀😀", 2)
        assertEquals("朋友圈 名称", MomentsExportNaming.sanitizeFileName(".朋友圈/ 名称:*?\n. "))
        assertEquals("😀😀", emojis)
        assertEquals(2, emojis.codePointCount(0, emojis.length))
        assertEquals("未命名", MomentsExportNaming.sanitizeFileName("/\\:*?\"<>|"))
        val supplementarySlashLookalike = String(Character.toChars(0x1002f))
        assertEquals(supplementarySlashLookalike, MomentsExportNaming.sanitizeFileName(supplementarySlashLookalike))
    }

    @Test
    fun identifiesMagicHeadersForImagesAndVideos() {
        assertEquals("jpg", MomentsMediaKindDetector.kindOf(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())))
        assertEquals("png", MomentsMediaKindDetector.kindOf(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)))
        assertEquals("gif", MomentsMediaKindDetector.kindOf("GIF89a".toByteArray(Charsets.US_ASCII)))
        assertEquals("webp", MomentsMediaKindDetector.kindOf("RIFFxxxxWEBP".toByteArray(Charsets.US_ASCII)))
        assertEquals("avif", MomentsMediaKindDetector.kindOf("0000ftypavif".toByteArray(Charsets.US_ASCII)))
        assertEquals("mp4", MomentsMediaKindDetector.kindOf("0000ftypisom".toByteArray(Charsets.US_ASCII)))
        assertEquals("heic", MomentsMediaKindDetector.extensionFor("0000ftypheic".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun txtIncludesAuthorTimeLinksBodyCommentsAndExportedFiles() {
        val url = "https:" + "//" + "example.com/post"
        val mediaUrl = "https:" + "//" + "mmsns.qpic.cn/pic.jpg"
        val author = MomentsAuthor("wxid_123", "小王")
        val time = Instant.parse("2026-12-20T00:43:00Z").toEpochMilli()
        val text = MomentsExportText.buildTxt(
            author, time, "sns-42", "正文：$url。", listOf("朋友：收到"),
            listOf(MomentsMediaRef(mediaUrl, MediaKind.IMAGE)), listOf("01.jpg"), zone = TimeZone.getTimeZone("UTC"),
        )
        assertTrue(text.contains("作者：小王（wxid_123）"))
        assertTrue(text.contains("时间：2026-12-20 00:43:00"))
        assertTrue(text.contains("snsId：sns-42"))
        assertTrue(text.contains("类型：图片"))
        assertTrue(text.contains("$url\n$mediaUrl"))
        assertTrue(text.contains("正文：$url。"))
        assertTrue(text.contains("- 朋友：收到"))
        assertTrue(text.contains("01.jpg"))
    }

    @Test
    fun txtMarksMissingCommentsAndOmitsEmptyFields() {
        val text = MomentsExportText.buildTxt(
            MomentsAuthor("wxid_123"), 0L, "", "", emptyList(), emptyList(), emptyList(),
            zone = TimeZone.getTimeZone("UTC"),
        )
        assertTrue(text.contains("评论：无"))
        assertFalse(text.contains("snsId："))
        assertFalse(text.contains("正文："))
    }

    private fun png(width: Int, height: Int): ByteArray = ByteArray(24).apply {
        byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a).copyInto(this)
        "IHDR".toByteArray(Charsets.US_ASCII).copyInto(this, 12)
        this[16] = (width ushr 24).toByte()
        this[17] = (width ushr 16).toByte()
        this[18] = (width ushr 8).toByte()
        this[19] = width.toByte()
        this[20] = (height ushr 24).toByte()
        this[21] = (height ushr 16).toByte()
        this[22] = (height ushr 8).toByte()
        this[23] = height.toByte()
    }
}
