package dev.jev.wechatmood.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaImageCapturePolicyTest {
    @Test fun `flat black and transparent frames are uninformative`() {
        val black = IntArray(24 * 24) { 0xff000000.toInt() }
        val white = IntArray(24 * 24) { 0xffffffff.toInt() }
        val transparent = IntArray(24 * 24)

        assertTrue(MediaImageCapturePolicy.visualQuality(black).needsDrawableFallback)
        assertTrue(MediaImageCapturePolicy.visualQuality(white).needsDrawableFallback)
        assertTrue(MediaImageCapturePolicy.visualQuality(transparent).needsDrawableFallback)
    }

    @Test fun `rendered colorful frame outranks a black drawable`() {
        val rendered = colorGrid()
        val black = IntArray(rendered.size) { 0xff000000.toInt() }

        assertFalse(MediaImageCapturePolicy.visualQuality(rendered).needsDrawableFallback)
        assertTrue(MediaImageCapturePolicy.prefersRenderedView(
            MediaImageCapturePolicy.visualQuality(rendered), MediaImageCapturePolicy.visualQuality(black)))
    }

    @Test fun `informative drawable rescues a flat black rendered frame`() {
        val black = IntArray(24 * 24) { 0xff000000.toInt() }

        assertFalse(MediaImageCapturePolicy.prefersRenderedView(
            MediaImageCapturePolicy.visualQuality(black), MediaImageCapturePolicy.visualQuality(colorGrid())))
        assertTrue(MediaImageCapturePolicy.prefersRenderedView(
            MediaImageCapturePolicy.visualQuality(black), MediaImageCapturePolicy.visualQuality(black)))
    }

    @Test fun `capture attempts the rendered view before falling back to its drawable`() {
        val media = java.io.File("src/main/java/dev/jev/wechatmood/hook/MediaImage.kt").readText()
        val capture = media.substringAfter("suspend fun captureMomentsImage(view: View): String {")
            .substringBefore("private suspend fun captureRenderedOrDrawable")

        assertTrue(capture.contains("captureRenderedOrDrawable(view)"))

        val capturePath = media.substringAfter("private suspend fun captureRenderedOrDrawable")
            .substringBefore("private suspend fun captureSnapshot")
        assertTrue(capturePath.indexOf("snapshot(source)") < capturePath.indexOf("drawableFrame(source)"))
        assertTrue(capturePath.contains("MediaImageCapturePolicy.prefersRenderedView"))

        val snapshot = media.substringAfter("private fun snapshot(bubble: View): Bitmap {")
            .substringBefore("private fun drawDrawable")
        assertTrue(snapshot.contains("source.draw(canvas)"))
        assertFalse(snapshot.contains("val original = drawableOf(source)"))
    }

    private fun colorGrid(): IntArray = IntArray(24 * 24) { index ->
        val red = index % 24 * 10
        val green = index / 24 * 10
        0xff000000.toInt() or (red shl 16) or (green shl 8) or (red xor green)
    }
}
