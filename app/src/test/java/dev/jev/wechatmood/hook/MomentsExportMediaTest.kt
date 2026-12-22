package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files

class MomentsExportMediaTest {
    private val first = MomentsSnsMedia("15062056453832061489", 2,
        listOf("http://shmmsns.qpic.cn/mmsns/first/0", "http://shmmsns.qpic.cn/mmsns/first/1508"))
    private val second = MomentsSnsMedia("15062056453849166393", 2,
        listOf("http://shmmsns.qpic.cn/mmsns/second/0", "http://shmmsns.qpic.cn/mmsns/second/1508"))
    private val video = MomentsSnsMedia("15062056453915226670", 6,
        listOf("http://shzjwxsns.video.qq.com/102/20202/snsvideodownload?token=1",
            "http://vweixinthumb.tc.qq.com/102/20250/snsvideodownload?token=2"))

    @Test fun decodesOrderedMediaIdsTypesAndUrlsFromTheActualProtobufHierarchy() {
        val expected = listOf(first, second, video)
        assertEquals(expected, MomentsContentDecoder.decodeMedia(content(expected)))
        assertEquals(listOf(MediaKind.IMAGE, MediaKind.IMAGE, MediaKind.VIDEO),
            MomentsContentDecoder.decodeMedia(content(expected)).map { it.kind })
    }

    @Test fun handlesFourByteZeroAndPacketLengthPrefixes() {
        val expected = listOf(first, second, video)
        val blob = content(expected)
        assertEquals(expected, MomentsContentDecoder.decodeMedia(byteArrayOf(0, 0, 0, 0) + blob))
        assertEquals(expected, MomentsContentDecoder.decodeMedia(byteArrayOf(0, 0, 1, 2) + blob))
    }

    @Test fun ignoresNestedLinkVideoUrlsOutsideTheRepeatedMediaList() {
        val thirdImage = second.copy(id = "15062056453915226670")
        val post = bytes(5, item(first)) + bytes(5, item(second)) +
            bytes(9, bytes(5, item(video))) + bytes(5, item(thirdImage))
        assertEquals(listOf(first, second, thirdImage), MomentsContentDecoder.decodeMedia(bytes(8, post)))
    }

    @Test fun takesTheFirstTopLevelPostContentOnly() {
        assertEquals(listOf(first), MomentsContentDecoder.decodeMedia(content(listOf(first)) + content(listOf(video))))
    }

    @Test fun nonBlobEmptyAndUnrelatedProtobufValuesHaveNoMedia() {
        listOf(null, "", "https://shmmsns.qpic.cn/mmsns/token/0", ByteArray(0),
            text(5, "正文"), bytes(7, bytes(5, item(first))))
            .forEach { assertTrue(MomentsContentDecoder.decodeMedia(it).isEmpty()) }
    }

    @Test fun truncatedAndUnknownWireFieldsStopWithoutThrowing() {
        val invalid = listOf(byteArrayOf(0x42, 0x7f), byteArrayOf(0x42, 0x80.toByte()),
            byteArrayOf(0x43), ByteArray(12) { 0xff.toByte() }, content(listOf(first)).dropLast(1).toByteArray())
        invalid.forEach { assertTrue(MomentsContentDecoder.decodeMedia(it).isEmpty()) }
        // Preserve completed entries before a broken field; never parse past an enclosing message's end.
        assertEquals(listOf(first), MomentsContentDecoder.decodeMedia(bytes(8,
            bytes(5, item(first)) + byteArrayOf(0x2a, 0x80.toByte()))))
        assertTrue(MomentsContentDecoder.decodeMedia(bytes(8, byteArrayOf(0x2a, 0x02, 0x10, 0x80.toByte()))).isEmpty())
    }

    @Test fun skipsFixedWidthUnknownFieldsAndTrimsUtf8Values() {
        val fixedFields = byteArrayOf(0x09) + ByteArray(8) + byteArrayOf(0x1d) + ByteArray(4)
        val media = text(1, " ${first.id} \n") + number(2, 2) + text(4, " ${first.urls[0]} ") + text(6, first.urls[1])
        assertEquals(listOf(first), MomentsContentDecoder.decodeMedia(fixedFields + bytes(8, fixedFields + bytes(5, media))))
    }

    @Test fun invalidUtf8UrlsAreSkippedAndDuplicateUrlVariantsAreRemoved() {
        val media = text(1, first.id) + number(2, 2) + bytes(4, byteArrayOf(0xc3.toByte(), 0xff.toByte())) +
            text(6, first.urls[1])
        assertEquals(first.copy(urls = listOf(first.urls[1])), MomentsContentDecoder.decodeMedia(bytes(8, bytes(5, media))).single())
        assertEquals(listOf(first.urls[0]), MomentsContentDecoder.decodeMedia(content(listOf(first.copy(
            urls = listOf(first.urls[0], first.urls[0]))))).single().urls)
    }

    @Test fun malformedNestedVarintCannotReadIntoTheNextMediaItem() {
        val malformed = bytes(5, byteArrayOf(0x10, 0x80.toByte()))
        assertEquals(listOf(second), MomentsContentDecoder.decodeMedia(bytes(8, malformed + bytes(5, item(second)))))
    }

    @Test fun actualVideoDownloadHostWinsOverTheSnsSubstring() {
        assertEquals(MediaKind.VIDEO, MomentsLinkExtractor.classify(video.urls.first()))
        assertEquals(MediaKind.VIDEO, MomentsExportNaming.mediaKind(video.urls.first()))
        assertEquals(MediaKind.VIDEO, MomentsLinkExtractor.classify("http://video.qq.com/file"))
        assertEquals(MediaKind.VIDEO, MomentsLinkExtractor.classify("https://example.com/102/snsvideodownload?x=1"))
        assertEquals(MediaKind.VIDEO, MomentsLinkExtractor.classify("https://mpvideo.qpic.cn/video/token"))
    }

    @Test fun videoCoversAndQpicImagesAreNeverMistakenForVideoDownloads() {
        assertEquals(MediaKind.IMAGE, MomentsLinkExtractor.classify(video.urls[1]))
        assertEquals(MediaKind.IMAGE, MomentsLinkExtractor.classify("https://vweixinthumb.tc.qq.com/video/cover.mp4"))
        first.urls.forEach { assertEquals(MediaKind.IMAGE, MomentsLinkExtractor.classify(it)) }
        assertEquals(MediaKind.IMAGE, MomentsLinkExtractor.classify("https://qpic.cn/snsvideodownload?x=1"))
        assertEquals(MediaKind.UNKNOWN, MomentsLinkExtractor.classify("http://wxapp.tc.qq.com/path"))
    }

    @Test fun selectingAllUsesOriginalMediaOrderKindsIdsAndVariants() {
        val resources = MomentsExportResources.fromMedia(listOf(first, video, second), null)
        assertEquals(listOf("01", "02", "03"), resources.map { it.fileStem })
        assertEquals(listOf(MediaKind.IMAGE, MediaKind.VIDEO, MediaKind.IMAGE), resources.map { it.kind })
        assertEquals(listOf(first.id, video.id, second.id), resources.map { it.mediaId })
        assertEquals(video.urls.first(), resources[1].url)
        assertEquals(video.urls.drop(1), resources[1].urlVariants)
    }

    @Test fun partialImageSelectionPreservesVideosAndOriginalFilenameStems() {
        val resources = MomentsExportResources.fromMedia(listOf(first, video, second), setOf(second.id))
        assertEquals(listOf(video.id, second.id), resources.map { it.mediaId })
        assertEquals(listOf("02", "03"), resources.map { it.fileStem })
        assertEquals(listOf(MediaKind.VIDEO, MediaKind.IMAGE), resources.map { it.kind })
    }

    @Test fun clearingImagesRetainsAllVideosAndIgnoresOtherTypes() {
        val media = listOf(first, MomentsSnsMedia("music", 1, first.urls), video, second,
            MomentsSnsMedia("link", 5, first.urls))
        val result = MomentsExportResources.fromMedia(media, emptySet())
        assertEquals(1, result.size)
        assertEquals(video.id, result.single().mediaId)
        assertEquals("03", result.single().fileStem)
        assertEquals(MediaKind.UNKNOWN, media[1].kind)
        assertTrue(MomentsExportResources.fromMedia(listOf(first, second), emptySet()).isEmpty())
    }

    @Test fun typeTakesPrecedenceOverUrlClassificationAndMissingUrlsStillAllowCacheUse() {
        val media = listOf(first.copy(urls = video.urls), video.copy(urls = first.urls), second.copy(urls = emptyList()))
        val resources = MomentsExportResources.fromMedia(media, null)
        assertEquals(listOf(MediaKind.IMAGE, MediaKind.VIDEO, MediaKind.IMAGE), resources.map { it.kind })
        assertEquals("", resources.last().url)
        assertEquals(second.id, resources.last().mediaId)
    }

    @Test fun clearingParsedImagesDoesNotFallBackToLegacyUrlsAndCommentPicturesRemain() {
        val comment = "http://mmsns.qpic.cn/mmsns/comment/0"
        val moment = SavedMoment("42", MomentsAuthor("id"), 1, "正文", false,
            mediaUrls = first.urls + video.urls, comments = listOf("朋友: $comment"))
        val resources = MomentsExportResources.forMoment(moment, listOf(first, second), emptySet())
        assertEquals(1, resources.size)
        assertEquals("comment_01", resources.single().fileStem)
        assertEquals(comment, resources.single().url)
        assertEquals(0, resources.single().commentIndex)
        assertNull(resources.single().mediaId)
    }

    @Test fun unavailableProtobufUsesLegacyUrlGroupingAndCorrectVideoKind() {
        val moment = SavedMoment("42", MomentsAuthor("id"), 1, "正文 ${first.urls[0]}", false,
            mediaUrls = first.urls + video.urls.first())
        val resources = MomentsExportResources.forMoment(moment, emptyList(), emptySet())
        assertEquals(2, resources.size)
        assertEquals(listOf(MediaKind.IMAGE, MediaKind.VIDEO), resources.map { it.kind })
        assertEquals(first.urls, resources.first().allUrls())
        assertTrue(resources.all { it.mediaId == null })
    }

    @Test fun unknownParsedTypesDoNotFallBackToScannedNestedUrls() {
        val moment = SavedMoment("42", MomentsAuthor("id"), 1, first.urls[0], false)
        assertTrue(MomentsExportResources.forMoment(moment, listOf(first.copy(type = 4))).isEmpty())
    }

    @Test fun exportPickUsesNullForUnloadedOrAllAndSnapshotsPartialOrEmptySelections() {
        val images = listOf(first, second)
        assertNull(MomentsExportResources.selectedIdsForExport(null, null))
        assertNull(MomentsExportResources.selectedIdsForExport(images, null))
        assertNull(MomentsExportResources.selectedIdsForExport(images, setOf(first.id, second.id)))
        val selection = mutableSetOf(second.id)
        val snapshot = MomentsExportResources.selectedIdsForExport(images, selection)
        selection.clear()
        assertEquals(setOf(second.id), snapshot)
        assertEquals(emptySet<String>(), MomentsExportResources.selectedIdsForExport(images, emptySet()))
        assertNull(MomentsExportResources.selectedIdsForExport(emptyList(), emptySet()))
    }

    @Test fun cacheRanksOriginalsAboveThumbnailsAndExcludesBlurAndSightFiles() {
        assertTrue(MomentsSnsMediaCache.rankFor("snsb_${first.id}") > MomentsSnsMediaCache.rankFor("snst_${first.id}"))
        assertTrue(MomentsSnsMediaCache.rankFor("snst_${first.id}") > MomentsSnsMediaCache.rankFor("snsu_${first.id}"))
        assertTrue(MomentsSnsMediaCache.rankFor("snsu_${first.id}") > 0)
        listOf("snstblur_src_${first.id}", "sight_${first.id}", "other_${first.id}", "snsb_").forEach {
            assertEquals(0, MomentsSnsMediaCache.rankFor(it))
        }
    }

    @Test fun cacheScanFindsActualAccountLayoutAndAlwaysChoosesTheLargestTier() {
        val cache = Files.createTempDirectory("yanwai-sns-cache").toFile()
        try {
            val root = cache.resolve("account/sns/ab/cd").apply { mkdirs() }
            listOf("snsu_", "snst_", "snsb_", "snstblur_src_", "sight_").forEach { prefix ->
                root.resolve("$prefix${first.id}").writeBytes(byteArrayOf(1))
            }
            root.resolve("snsu_${second.id}").writeBytes(byteArrayOf(2))
            root.resolve("snst_${second.id}").writeBytes(byteArrayOf(3))
            root.resolve("snsb_empty").writeBytes(ByteArray(0))
            val found = MomentsSnsMediaCache.scan(cache)
            assertEquals(setOf(first.id, second.id), found.keys)
            assertEquals("snsb_${first.id}", found.getValue(first.id).name)
            assertEquals("snst_${second.id}", found.getValue(second.id).name)
            assertEquals(found, MomentsSnsMediaCache.scan(cache.resolve("account/sns")))
            assertEquals(found[first.id], MomentsSnsMediaCache.find(cache, first.id))
        } finally { cache.deleteRecursively() }
    }

    @Test fun cacheScanStaysWithinDepthAndIgnoresOtherDirectories() {
        val cache = Files.createTempDirectory("yanwai-sns-cache-depth").toFile()
        try {
            val tooDeep = cache.resolve("account/sns/a/b/c/d/e").apply { mkdirs() }
            tooDeep.resolve("snsb_${first.id}").writeBytes(byteArrayOf(1))
            cache.resolve("other").mkdirs()
            cache.resolve("other/snsb_${second.id}").writeBytes(byteArrayOf(1))
            assertTrue(MomentsSnsMediaCache.scan(cache).isEmpty())
        } finally { cache.deleteRecursively() }
    }

    @Test fun cacheMissesShareTheScanCooldownAndDeletedFilesAreNeverReturned() {
        val cache = Files.createTempDirectory("yanwai-sns-cache-cooldown").toFile()
        try {
            val sns = cache.resolve("account/sns").apply { mkdirs() }
            val original = sns.resolve("snsb_${first.id}").apply { writeBytes(byteArrayOf(1)) }
            MomentsSnsMediaCache.ensureIndex(cache)
            assertEquals(original, MomentsSnsMediaCache.find(cache, first.id))
            sns.resolve("snsb_${second.id}").writeBytes(byteArrayOf(2))
            assertNull(MomentsSnsMediaCache.find(cache, "missing"))
            assertEquals(sns.resolve("snsb_${second.id}"), MomentsSnsMediaCache.find(cache, second.id))
            assertTrue(original.delete())
            assertNull(MomentsSnsMediaCache.find(cache, first.id))
        } finally { cache.deleteRecursively() }
    }

    @Test fun genuine200PixelJpegIsAcceptedWhileThe120PixelPngPlaceholderIsRejected() {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xc0.toByte(), 0, 8, 8, 0, 200.toByte(), 0, 200.toByte(), 0)
        assertNull(MomentsMediaValidation.failureReason(jpeg, 3_000L))
        assertEquals("jpg", MomentsMediaKindDetector.extensionFor(jpeg))
        assertFalse(MomentsMediaValidation.SMALL_ICON == MomentsMediaValidation.failureReason(jpeg, 3_000L))
    }

    private fun content(media: List<MomentsSnsMedia>): ByteArray = bytes(8,
        media.fold(ByteArray(0)) { acc, item -> acc + bytes(5, item(item)) })

    private fun item(media: MomentsSnsMedia): ByteArray = text(1, media.id) + number(2, media.type) +
        (media.urls.getOrNull(0)?.let { text(4, it) } ?: ByteArray(0)) +
        (media.urls.getOrNull(1)?.let { text(6, it) } ?: ByteArray(0))

    private fun text(field: Int, value: String): ByteArray = bytes(field, value.toByteArray(Charsets.UTF_8))
    private fun bytes(field: Int, value: ByteArray): ByteArray = varint((field shl 3) or 2) + varint(value.size) + value
    private fun number(field: Int, value: Int): ByteArray = varint(field shl 3) + varint(value)

    private fun varint(value: Int): ByteArray {
        val output = ByteArrayOutputStream()
        var remaining = value
        while (remaining and 0x7f.inv() != 0) {
            output.write((remaining and 0x7f) or 0x80)
            remaining = remaining ushr 7
        }
        output.write(remaining)
        return output.toByteArray()
    }
}
