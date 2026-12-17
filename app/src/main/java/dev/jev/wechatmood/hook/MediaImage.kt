package dev.jev.wechatmood.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import dev.jev.wechatmood.core.MoodLog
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
        return imageViewsIn(root, wholeRow).firstOrNull()
    }

    /** All visible media views in visual order. ImproveContentView uses WeChat QImageView
     * descendants which are custom Views rather than android.widget.ImageView. */
    fun imageViewsIn(root: View, wholeRow: Boolean = false): List<View> {
        val found = mutableListOf<View>()
        fun visit(view: View) {
            if (!view.isShown || view.alpha <= 0f || view is FrostedAnalysisView) return
            val resource = if (view.id == View.NO_ID) "" else
                runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
            val label = "$resource ${view.contentDescription?.toString().orEmpty()} ${view.javaClass.simpleName}".lowercase()
            if (avatarLabels.any { it in label }) return
            val customMedia = view.javaClass.name.contains("QImageView") || view.javaClass.name.contains("QFadeImageView") ||
                view.javaClass.name.contains("QPictureView") || view.javaClass.name.contains("TagImageView") ||
                view.javaClass.name.contains("MaskImageView") || view.javaClass.name.contains("WeImageView")
            if (view is ImageView || customMedia || view.javaClass.simpleName.contains("Emoji", ignoreCase = true)) {
                // An unidentified small image in a whole row may be its avatar or a status icon.
                val contentImage = !wholeRow || mediaLabels.any { it in label } ||
                    maxOf(view.width, view.height) > 64 * view.resources.displayMetrics.density
                if (contentImage && view.width > 0 && view.height > 0) found += view
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(root)
        val unique = mutableListOf<View>()
        found.distinctBy { System.identityHashCode(it) }
            .sortedByDescending { it.width.toLong() * it.height }
            .forEach { candidate ->
                val position = IntArray(2).also(candidate::getLocationOnScreen)
                val right = position[0] + candidate.width
                val bottom = position[1] + candidate.height
                val duplicate = unique.any { prior ->
                    val other = IntArray(2).also(prior::getLocationOnScreen)
                    val overlapWidth = (minOf(right, other[0] + prior.width) - maxOf(position[0], other[0])).coerceAtLeast(0)
                    val overlapHeight = (minOf(bottom, other[1] + prior.height) - maxOf(position[1], other[1])).coerceAtLeast(0)
                    overlapWidth.toLong() * overlapHeight >= minOf(candidate.width.toLong() * candidate.height,
                        prior.width.toLong() * prior.height) * 8 / 10
                }
                if (!duplicate) unique += candidate
            }
        return unique.sortedWith(compareBy<View> { IntArray(2).also(it::getLocationOnScreen)[1] }
            .thenBy { IntArray(2).also(it::getLocationOnScreen)[0] })
    }

    /** Restrict Moments to photograph-sized host media controls; emoji and decorations are not photos. */
    fun momentsImageViewsIn(root: View): List<View> {
        val density = root.resources.displayMetrics.density.coerceAtLeast(1f)
        val found = mutableListOf<View>()
        fun visit(view: View) {
            if (!view.isShown || view.alpha <= 0f || view is FrostedAnalysisView) return
            val resource = if (view.id == View.NO_ID) "" else
                runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
            val description = view.contentDescription?.toString().orEmpty()
            val label = "$resource $description ${view.javaClass.simpleName}"
            if (MomentsImageCandidatePolicy.isExcluded(label)) return
            val customMedia = listOf(
                "QImageView", "QFadeImageView", "QPictureView", "TagImageView", "MaskImageView", "WeImageView",
            )
                .any(view.javaClass.name::contains)
            val imageLike = view is ImageView || customMedia
            if (imageLike && view.width > 0 && view.height > 0 &&
                MomentsImageCandidatePolicy.accepts(view.javaClass.simpleName, resource, description,
                    view.width / density, view.height / density)) found += view
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(root)
        val unique = mutableListOf<View>()
        found.distinctBy { System.identityHashCode(it) }
            .sortedByDescending { it.width.toLong() * it.height }
            .forEach { candidate ->
                val position = IntArray(2).also(candidate::getLocationOnScreen)
                val right = position[0] + candidate.width
                val bottom = position[1] + candidate.height
                val duplicate = unique.any { prior ->
                    val other = IntArray(2).also(prior::getLocationOnScreen)
                    val overlapWidth = (minOf(right, other[0] + prior.width) - maxOf(position[0], other[0])).coerceAtLeast(0)
                    val overlapHeight = (minOf(bottom, other[1] + prior.height) - maxOf(position[1], other[1])).coerceAtLeast(0)
                    overlapWidth.toLong() * overlapHeight >= minOf(candidate.width.toLong() * candidate.height,
                        prior.width.toLong() * prior.height) * 8 / 10
                }
                if (!duplicate) unique += candidate
            }
        return unique.sortedWith(compareBy<View> { IntArray(2).also(it::getLocationOnScreen)[1] }
            .thenBy { IntArray(2).also(it::getLocationOnScreen)[0] }).take(MAX_MOMENTS_IMAGES)
    }

    /** Small owned preview snapshot for the nine-cell range picker. */
    fun thumbnail(source: View, edge: Int): Bitmap? = runCatching {
        if (source.width <= 0 || source.height <= 0 || edge <= 0) return null
        val scale = minOf(1f, edge.toFloat() / maxOf(source.width, source.height))
        val width = (source.width * scale).roundToInt().coerceAtLeast(1)
        val height = (source.height * scale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.scale(width.toFloat() / source.width, height.toFloat() / source.height)
            source.draw(canvas)
            bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }.onFailure { MoodLog.w("MOMENTS_THUMBNAIL_FAILED ${it.javaClass.simpleName}") }.getOrNull()

    private val avatarLabels = listOf("avatar", "headimg", "head_img", "portrait", "头像")
    private val mediaLabels = listOf("emoji", "sticker", "thumb", "表情", "图片")

    suspend fun capture(bubble: View): String {
        val frame = snapshot(bubble)
        return try { withContext(Dispatchers.Default) { encode(frame) } }
        finally { frame.recycle() }
    }

    fun dataUriBytes(dataUri: String): Int = runCatching {
        Base64.decode(dataUri.substringAfter(',', ""), Base64.DEFAULT).size
    }.getOrDefault(0)

    fun drawableOf(source: View): Bitmap? = (source as? ImageView)?.drawable
        ?.let { it as? BitmapDrawable }?.bitmap?.takeUnless { it.isRecycled }
        ?: runCatching {
            source.javaClass.methods.firstOrNull { it.name == "getDrawable" && it.parameterCount == 0 }
                ?.invoke(source) as? BitmapDrawable
        }.getOrNull()?.bitmap?.takeUnless { it.isRecycled }

    private fun snapshot(bubble: View): Bitmap {
        require(bubble.width > 0 && bubble.height > 0) { "图片尚未显示" }
        val source = imageViewIn(bubble) ?: bubble
        val original = drawableOf(source)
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
