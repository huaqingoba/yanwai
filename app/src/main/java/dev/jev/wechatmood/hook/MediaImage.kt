package dev.jev.wechatmood.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** Snapshot the message bubble on the UI thread. Only owned, bounded bitmaps reach the encoder. */
internal object MediaImage {
    private const val MAX_EDGE = 1024
    private const val MAX_BYTES = 512 * 1024
    private const val JPEG_QUALITY = 80

    fun imageViewIn(root: View, wholeRow: Boolean = false): View? {
        var largest: View? = null
        fun visit(view: View) {
            if (!view.isShown || view.alpha <= 0f || view is FrostedAnalysisView) return
            val resource = if (view.id == View.NO_ID) "" else
                runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
            val label = "$resource ${view.contentDescription?.toString().orEmpty()} ${view.javaClass.simpleName}".lowercase()
            if (avatarLabels.any { it in label }) return
            if (view is ImageView || view.javaClass.simpleName.contains("Emoji", ignoreCase = true)) {
                // An unidentified small image in a whole row may be its avatar or a status icon.
                val contentImage = !wholeRow || mediaLabels.any { it in label } ||
                    maxOf(view.width, view.height) > 64 * view.resources.displayMetrics.density
                if (contentImage &&
                    view.width > 0 && view.height > 0 &&
                    (largest?.let { it.width.toLong() * it.height } ?: 0) < view.width.toLong() * view.height) {
                    largest = view
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(root)
        return largest
    }

    private val avatarLabels = listOf("avatar", "headimg", "head_img", "portrait", "头像")
    private val mediaLabels = listOf("emoji", "sticker", "thumb", "表情", "图片")

    suspend fun capture(bubble: View): String {
        val frame = snapshot(bubble)
        return try { withContext(Dispatchers.Default) { encode(frame) } }
        finally { frame.recycle() }
    }

    private fun snapshot(bubble: View): Bitmap {
        require(bubble.width > 0 && bubble.height > 0) { "图片尚未显示" }
        val source = imageViewIn(bubble) ?: bubble
        val drawable = (source as? ImageView)?.drawable as? BitmapDrawable
        val original = drawable?.bitmap?.takeUnless { it.isRecycled }
        val width = original?.width ?: source.width
        val height = original?.height ?: source.height
        val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(width, height))
        val w = (width * scale).roundToInt().coerceAtLeast(1)
        val h = (height * scale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            if (original == null) {
                canvas.scale(w.toFloat() / width, h.toFloat() / height)
                source.draw(canvas)
            } else {
                // A software canvas cannot draw a hardware bitmap. Scale before copying it to CPU memory.
                val scaled = Bitmap.createScaledBitmap(original, w, h, true)
                try {
                    val pixels = if (scaled.config == Bitmap.Config.HARDWARE) scaled.copy(Bitmap.Config.ARGB_8888, false) else scaled
                    try { canvas.drawBitmap(pixels, null, android.graphics.Rect(0, 0, w, h), null) }
                    finally { if (pixels !== scaled) pixels.recycle() }
                } finally { if (scaled !== original) scaled.recycle() }
            }
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }

    private fun encode(frame: Bitmap): String {
        var image = frame
        try {
            val out = ByteArrayOutputStream()
            while (true) {
                check(image.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) { "图片编码失败" }
                if (out.size() <= MAX_BYTES)
                    return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                val smaller = Bitmap.createScaledBitmap(image, (image.width / 2).coerceAtLeast(1),
                    (image.height / 2).coerceAtLeast(1), true)
                if (image !== frame) image.recycle()
                image = smaller
                out.reset()
            }
        } finally { if (image !== frame) image.recycle() }
    }
}
