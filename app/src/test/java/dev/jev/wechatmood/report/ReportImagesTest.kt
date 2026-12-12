package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

class ReportImagesTest {
    @get:Rule val temp = TemporaryFolder()
    private val stamp = Instant.parse("2026-12-12T08:09:37Z").toEpochMilli()

    @Test fun pngNameSharesHtmlSafetyAndUsesASecondPrecisionTimestamp() {
        val time = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()))
        val contact = " ../林/同学:*?\"<>|\\\n\u202e\u2066 . "
        val report = StoredReport(ReportId(AnalysisCacheKey.digest("friend"), stamp), File("report.html"), contact, "最近", 1, "摘要")
        val image = ReportImages.filename(contact, stamp)
        assertEquals("yanwai-report-${ReportDownloads.safeContact(contact)}-$time.png", image)
        assertEquals("yanwai-report-${ReportDownloads.safeContact(contact)}-$time-000.html", ReportDownloads.filename(report))
        assertFalse(Regex("""[\\/:*?"<>|\p{Cntrl}\u202a-\u202e\u2066-\u2069]""").containsMatchIn(image))
        assertTrue(image.matches(Regex("yanwai-report-.+-\\d{8}-\\d{6}\\.png")))
        assertEquals("yanwai-report-联系人-$time.png", ReportImages.filename(" . . ", stamp))
    }

    @Test fun longContactNamesRetainUnicodeWithoutLeavingHalfAnEmoji() {
        val contact = "林".repeat(55) + "😀末尾"
        assertEquals("林".repeat(55), ReportDownloads.safeContact(contact))
        assertFalse(ReportImages.filename(contact, stamp).contains('\uD83D'))
        assertTrue(ReportImages.filename("林😀", stamp).contains("林😀"))
    }

    @Test fun drawerMetadataKeepsTheActualContactAndReadsThePreviousProtocol() {
        val contact = "林 · 同学"
        val report = StoredReport(ReportId(AnalysisCacheKey.digest("friend"), stamp), File("report.html"), contact, "最近", 1, "摘要")
        val entry = ReportHistoryEntry.from(report)
        assertEquals(contact, entry.contact)
        assertEquals(entry, ReportHistoryEntry.read(JSONObject(entry.json().toString())))
        val old = entry.json().apply { remove("contact") }
        assertEquals(contact, ReportHistoryEntry.read(old).contact)
    }

    @Test fun webDimensionsApplyTheCurrentDensityScaleExactlyOnceAndRoundUp() {
        assertEquals(ReportImageSize(1440, 30000), ReportImageSize.fromWebView(1440, 10000, 3f))
        assertEquals(ReportImageSize(1080, 252), ReportImageSize.fromWebView(1080, 101, 2.49f))
        for (scale in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { ReportImageSize.fromWebView(1080, 100, scale) }
        }
        assertThrows(IllegalArgumentException::class.java) { ReportImageSize.fromWebView(0, 100, 1f) }
        assertThrows(IllegalArgumentException::class.java) { ReportImageSize.fromWebView(1080, 0, 1f) }
    }

    @Test fun bothThirtyThousandAndTwentyThousandPixelReportsRemainOneFullHeightImage() {
        for (height in listOf(1000L, 19999L, 20000L, 20001L, 30000L)) {
            val attempts = mutableListOf<ReportImageAttempt>()
            val image = ReportImagePlan.allocate(ReportImageSize(1080, height), Long.MAX_VALUE) {
                attempts += it
                it
            }
            assertEquals(1, attempts.size)
            assertEquals(1080, image.width)
            assertEquals(height.toInt(), image.height)
            assertEquals(ReportImageColor.ARGB_8888, image.color)
        }
    }

    @Test fun allocationFailuresSwitchColorThenDownsampleTheWholePage() {
        val attempts = mutableListOf<ReportImageAttempt>()
        val image = ReportImagePlan.allocate(ReportImageSize(1200, 30000), Long.MAX_VALUE) {
            attempts += it
            if (attempts.size < 4) throw OutOfMemoryError("simulated allocator failure")
            it
        }
        assertEquals(listOf(1.0, 1.0, 0.75, 0.5), attempts.map { it.scale })
        assertEquals(listOf(ReportImageColor.ARGB_8888, ReportImageColor.RGB_565, ReportImageColor.RGB_565,
            ReportImageColor.RGB_565), attempts.map { it.color })
        assertEquals(listOf(30000, 30000, 22500, 15000), attempts.map { it.height })
        assertEquals(600, image.width)
        assertEquals(15000, image.height)
    }

    @Test fun deviceDimensionFailuresAlsoRetryWithoutCuttingOffTheBottom() {
        val attempts = mutableListOf<ReportImageAttempt>()
        val image = ReportImagePlan.allocate(ReportImageSize(1200, 30000), Long.MAX_VALUE) {
            attempts += it
            if (it.height > 16000) throw IllegalArgumentException("device canvas limit")
            it
        }
        assertEquals(0.5, image.scale, 0.0)
        assertEquals(15000, image.height)
        assertEquals(4, attempts.size)
    }

    @Test fun tightBudgetAndHugeDimensionsCannotOverflowIntoClippedBitmaps() {
        val budget = 8L * 1024 * 1024
        for (size in listOf(ReportImageSize(1440, 30000),
            ReportImageSize(Int.MAX_VALUE, Int.MAX_VALUE.toLong()))) {
            val attempts = ReportImagePlan.attempts(size, budget).toList()
            assertTrue(attempts.isNotEmpty())
            for (attempt in attempts) {
                assertTrue(attempt.bytes <= budget)
                assertTrue(attempt.width >= 1 && attempt.height >= 1)
                assertEquals(kotlin.math.ceil(size.height * attempt.scale).toInt(), attempt.height)
            }
        }
        assertTrue(ReportImagePlan.attempts(ReportImageSize(1440, Long.MAX_VALUE), budget).toList().isEmpty())
        assertEquals(128L * 1024 * 1024, ReportImagePlan.memoryBudget(2L * 1024 * 1024 * 1024, 0))
        assertEquals(25L, ReportImagePlan.memoryBudget(100, 0))
        assertEquals(5L, ReportImagePlan.memoryBudget(100, 90))
        assertEquals(0L, ReportImagePlan.memoryBudget(100, 110))
    }

    @Test fun totalAllocationFailureReportsTheSingleImageLimitWithoutReturningAPartialImage() {
        val attempts = mutableListOf<ReportImageAttempt>()
        val failure = assertThrows(IOException::class.java) {
            ReportImagePlan.allocate(ReportImageSize(8, 30000), Long.MAX_VALUE) {
                attempts += it
                throw OutOfMemoryError("simulated allocator failure")
            }
        }
        assertEquals("报告过长，无法生成单张图片", failure.message)
        assertEquals(listOf(1.0, 1.0, 0.75, 0.5, 0.25, 0.125), attempts.map { it.scale })
        assertEquals(1, attempts.last().width)
        assertThrows(IOException::class.java) {
            ReportImagePlan.allocate(ReportImageSize(1080, 30000), 0) { error("must not allocate outside budget") }
        }
    }

    @Test fun drawingErrorsAreReportedInsteadOfSavingAnEmptyImage() {
        val error = assertThrows(IllegalStateException::class.java) {
            ReportImagePlan.allocate(ReportImageSize(1080, 30000), Long.MAX_VALUE) { throw IllegalStateException("draw failed") }
        }
        assertEquals("draw failed", error.message)
    }

    @Test fun repeatedSavesPublishOnePngEachWithoutSegmentSuffixesOrOverwriting() {
        val directory = temp.newFolder("Pictures")
        val name = ReportImages.filename("林", stamp)
        val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j7QAAAABJRU5ErkJggg==")
        val saved = (0..2).map { ReportImages.copyToDirectory(directory, name) { it.write(png) } }
        assertEquals(listOf(name, "${name.removeSuffix(".png")} (1).png", "${name.removeSuffix(".png")} (2).png"), saved.map { it.name })
        assertEquals(saved.toSet(), directory.listFiles()!!.toSet())
        for (file in saved) {
            assertArrayEquals(png, file.readBytes())
            assertFalse(file.name.matches(Regex(".*-[12]\\.png")))
        }
    }

    @Test fun failedWritesRemovePartialFilesAndKeepPreviousImages() {
        val directory = temp.newFolder()
        val existing = ReportImages.copyToDirectory(directory, "report.png") { it.write(byteArrayOf(1, 2, 3)) }
        assertThrows(IOException::class.java) {
            ReportImages.copyToDirectory(directory, "broken.png") { it.write(1); throw IOException("disk full") }
        }
        assertThrows(IOException::class.java) {
            ReportImages.copyToDirectory(directory, "memory.png") { it.write(1); throw OutOfMemoryError("encoder allocation") }
        }
        assertEquals(listOf(existing), directory.listFiles()!!.toList())
        assertArrayEquals(byteArrayOf(1, 2, 3), existing.readBytes())
    }

    @Test fun saveTargetsImagesOnModernAndroidAndPublicPicturesWithLegacyPermissionOn28() {
        assertFalse(ReportImages.usesMediaStore(28))
        assertTrue(ReportImages.usesMediaStore(29))
        assertTrue(ReportImages.usesMediaStore(35))
        assertEquals("image/png", ReportImages.MIME_TYPE)
        assertEquals("Pictures/Yanwai", ReportImages.RELATIVE_PATH)
        val save = source("report/ReportImages.kt")
        assertTrue(save.contains("MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)"))
        assertTrue(save.contains("put(MediaStore.Images.Media.MIME_TYPE, MIME_TYPE)"))
        assertTrue(save.contains("put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)"))
        assertTrue(save.contains("put(MediaStore.Images.Media.IS_PENDING, 1)"))
        assertTrue(save.contains("put(MediaStore.Images.Media.IS_PENDING, 0)"))
        assertTrue(save.contains("resolver.delete(uri, null, null)"))
        assertTrue(save.contains("Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), \"Yanwai\""))
        assertTrue(save.contains("MediaScannerConnection.scanFile"))
        assertTrue(save.contains("Bitmap.CompressFormat.PNG"))
        assertTrue(save.contains("resolver.query(uri, columns"))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.WRITE_EXTERNAL_STORAGE\" android:maxSdkVersion=\"28\""))
        assertTrue(source("report/ReportHistoryDialog.kt").contains("ReportImages.requirePermission(activity)"))
        val activity = source("ui/ReportViewActivity.kt")
        assertTrue(activity.contains("Build.VERSION.SDK_INT == 28"))
        assertTrue(activity.contains("writePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)"))
    }

    @Test fun bothSaveMenusUseWebThenImageAndDispatchImmediatelyWithoutAddingAnAction() {
        assertEquals(listOf("保存网页（HTML）", "保存图片"), ReportSaveFormat.entries.map { it.label })
        for (path in listOf("ui/ReportViewActivity.kt", "report/ReportHistoryDialog.kt")) {
            val viewer = source(path)
            assertTrue(viewer.contains(".setItems(ReportSaveFormat.entries.map { it.label }.toTypedArray())"))
            assertTrue(viewer.contains("ReportSaveFormat.HTML ->"))
            assertTrue(viewer.contains("ReportSaveFormat.IMAGE ->"))
            assertTrue(viewer.contains("ReportImageCapture.prepareWebView()"))
            assertTrue(viewer.contains("capture.beginLoad()") || viewer.contains("imageCapture?.beginLoad()"))
            assertTrue(viewer.contains("capture.onPageFinished()") || viewer.contains("imageCapture?.onPageFinished()"))
            assertTrue(viewer.contains("bitmap.recycle()"))
        }
        val activity = source("ui/ReportViewActivity.kt")
        assertTrue(activity.contains("download.saveImage(id) { capture.capture(background) }"))
        val drawer = source("report/ReportHistoryDialog.kt")
        assertTrue(drawer.contains("val bitmap = capture.capture(imageBackground)"))
        assertTrue(drawer.contains("ReportImages.save(activity, bitmap, report.contact, report.id.stamp)"))
        assertTrue(drawer.contains("detailAction(\"保存\", primary = true)"))
        assertTrue(File("src/main/res/layout/report_page.xml").readText().contains("android:text=\"保存\""))
    }

    @Test fun renderReadinessNeedsFinishThenAFrameAndRejectsLateOrFailedCallbacks() {
        val state = ReportImageRenderState()
        assertFalse(state.ready)
        assertNull(state.pageFinished())
        state.beginLoad()
        val old = requireNotNull(state.pageFinished())
        assertFalse(state.ready)
        state.beginLoad()
        assertFalse(state.rendered(old))
        val current = requireNotNull(state.pageFinished())
        assertTrue(state.rendered(current))
        assertTrue(state.ready)
        assertFalse(state.rendered(current))
        state.beginLoad()
        val failed = requireNotNull(state.pageFinished())
        state.invalidate()
        assertFalse(state.rendered(failed))
        assertFalse(state.ready)
        assertNull(state.pageFinished())
        val capture = source("report/ReportImageCapture.kt")
        assertTrue(capture.contains("web.post {"))
        assertTrue(capture.contains("web.postVisualStateCallback(ticket"))
        assertTrue(capture.contains("web.postOnAnimation {"))
        assertTrue(capture.contains("web.progress == 100"))
    }

    @Test fun captureDrawsTheWholePageWithAnOpaqueBackgroundAndRestoresTheReader() {
        val capture = source("report/ReportImageCapture.kt")
        assertTrue(capture.contains("WebView.enableSlowWholeDocumentDraw()"))
        assertTrue(capture.contains("ReportImageSize.fromWebView(web.width, web.contentHeight, web.scale)"))
        assertTrue(capture.contains("bitmap.density = web.resources.displayMetrics.densityDpi"))
        assertTrue(capture.contains("bitmap.setHasAlpha(false)"))
        assertTrue(capture.contains("bitmap.eraseColor(background or 0xff000000.toInt())"))
        assertTrue(capture.contains("web.draw(canvas)"))
        assertTrue(capture.contains("web.scrollTo(0, 0)"))
        assertTrue(capture.contains("web.scrollTo(scrollX, scrollY)"))
        assertTrue(capture.contains("web.isVerticalScrollBarEnabled = verticalBar"))
        assertFalse(capture.contains("clipRect(") || capture.contains("20000") || capture.contains("20_000"))
    }

    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()
}
