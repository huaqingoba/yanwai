package dev.jev.wechatmood.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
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
    private const val MAX_EDGE = 768
    private const val MAX_BYTES = 512 * 1024
    private const val JPEG_QUALITY = 80

    sealed class MomentsImageRef {
        abstract suspend fun capture(): String?
        abstract fun thumbnail(edge: Int): Bitmap?
        open val view: View? = null

        data class ViewRef(override val view: View) : MomentsImageRef() {
            override suspend fun capture(): String = MediaImage.captureMomentsImage(view)
            override fun thumbnail(edge: Int): Bitmap? = MediaImage.thumbnail(view, edge)
        }

        data class DrawableRef(val drawable: Drawable) : MomentsImageRef() {
            override suspend fun capture(): String? = MediaImage.capture(drawable)
            override fun thumbnail(edge: Int): Bitmap? = MediaImage.thumbnail(drawable, edge)
        }
    }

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
        val wrappers = mutableListOf<View>()
        fun resourceName(view: View) = if (view.id == View.NO_ID) "" else
            runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
        fun imageLike(view: View): Boolean = view is ImageView || listOf(
            "QImageView", "QFadeImageView", "QPictureView", "TagImageView", "MaskImageView", "WeImageView",
        ).any(view.javaClass.name::contains)
        fun isCommentMediaContainer(view: View): Boolean = view.javaClass.name.endsWith("ImproveCommentView") ||
            resourceName(view) == "c8b"
        fun isDescendant(parent: View, candidate: View): Boolean {
            var current = candidate.parent
            while (current is View) {
                if (current === parent) return true
                current = current.parent
            }
            return false
        }
        fun visit(view: View) {
            if (view is FrostedAnalysisView || isCommentMediaContainer(view)) return
            val resource = resourceName(view)
            val description = view.contentDescription?.toString().orEmpty()
            val className = view.javaClass.name
            val widthDp = view.width / density
            val heightDp = view.height / density
            val insideVideo = isInsideVideoLayout(view)
            if (imageLike(view) && MomentsImageCandidatePolicy.accepts(className, resource, description, widthDp,
                    heightDp, visible = view.isShown, insideVideo = insideVideo,
                    gone = view.visibility == View.GONE, alpha = view.alpha)) found += view
            if (view.isShown && view.alpha > 0f && MomentsImageCandidatePolicy.acceptsLivePhotoWrapper(
                    className, resource, description, widthDp, heightDp)) wrappers += view
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(root)
        wrappers.forEach { wrapper ->
            val innerMedia = found.filter { isDescendant(wrapper, it) }
            val hasSmallMask = innerMedia.isEmpty() && wrapper is ViewGroup && runCatching {
                fun containsSmallMask(view: View): Boolean {
                    if (view !== wrapper && view.javaClass.name.contains("MaskImageView") &&
                        MomentsImageCandidatePolicy.rejectionReason(view.javaClass.name, resourceName(view),
                            view.contentDescription?.toString().orEmpty(), view.width / density,
                            view.height / density) == "below_72dp") return true
                    return view is ViewGroup && (0 until view.childCount).any { containsSmallMask(view.getChildAt(it)) }
                }
                containsSmallMask(wrapper)
            }.getOrDefault(false)
            if (hasSmallMask) {
                found.removeAll { isDescendant(wrapper, it) }
                found += wrapper
            }
        }
        val unique = mutableListOf<View>()
        found.distinctBy { System.identityHashCode(it) }
            .sortedWith(compareByDescending<View> {
                MomentsImageCandidatePolicy.dedupPriority(it.javaClass.name, resourceName(it),
                    it.contentDescription?.toString().orEmpty())
            }.thenByDescending { it.width.toLong() * it.height })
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

    fun isInsideVideoLayout(view: View): Boolean {
        val directParent = view.parent as? ViewGroup
        if (directParent != null && directParent.isShown && directParent.visibility != View.GONE &&
            (0 until directParent.childCount).any { index ->
                val sibling = directParent.getChildAt(index)
                sibling !== view && isVideoContainer(sibling) && sibling.isShown && sibling.visibility != View.GONE
            }) return true
        var current = view.parent
        while (current is View) {
            if (isVideoContainer(current) && current.isShown && current.visibility != View.GONE) return true
            current = current.parent
        }
        return false
    }

    fun isVideoCoverCandidate(view: View): Boolean = MomentsImageCandidatePolicy.isVideoCover(
        view.javaClass.name, view.contentDescription?.toString().orEmpty(), isInsideVideoLayout(view),
        gone = view.visibility == View.GONE,
    )

    private fun isVideoContainer(view: View): Boolean = listOf(
        "ImproveVideoFrameLayout", "SnsTimelineVideoView", "ThumbPlayerVideoView",
    ).any(view.javaClass.name::contains)

    private fun videoFallbackViews(source: View): List<View> = buildList {
        (source.parent as? ViewGroup)?.let { parent ->
            for (index in 0 until parent.childCount) {
                val sibling = parent.getChildAt(index)
                if (sibling !== source && isVideoContainer(sibling)) add(sibling)
            }
        }
        var parent = source.parent
        while (parent is View) {
            if (isVideoContainer(parent)) add(parent)
            parent = parent.parent
        }
        add(source)
    }.distinctBy { System.identityHashCode(it) }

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
            FrostedAnalysisView.withGpuCaptureExcluded(source) { source.draw(canvas) }
            bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }.onFailure { MoodLog.w("MOMENTS_THUMBNAIL_FAILED ${it.javaClass.simpleName}") }.getOrNull()

    private fun thumbnail(source: Drawable, edge: Int): Bitmap? = runCatching {
        if (edge <= 0) return null
        drawDrawable(source, edge)
    }.onFailure { MoodLog.w("MOMENTS_THUMBNAIL_FAILED ${it.javaClass.simpleName}") }.getOrNull()

    private val avatarLabels = listOf("avatar", "headimg", "head_img", "portrait", "头像")
    private val mediaLabels = listOf("emoji", "sticker", "thumb", "表情", "图片")

    suspend fun capture(bubble: View): String {
        return captureSnapshot(bubble)
    }

    suspend fun captureMomentsImage(view: View): String {
        captureRenderedOrDrawable(view)?.let { return it }
        for (candidate in videoFallbackViews(view)) {
            if (candidate === view) continue
            captureRenderedOrDrawable(candidate)?.let { return it }
        }
        throw IllegalStateException("Unable to capture Moments image")
    }

    private suspend fun captureRenderedOrDrawable(source: View): String? {
        val rendered = runCatching { snapshot(source) }.getOrNull()
        if (rendered != null) {
            val renderedQuality = visualQuality(rendered)
            val drawable = if (renderedQuality?.needsDrawableFallback == true) drawableFrame(source) else null
            val useDrawable = drawable != null && renderedQuality != null &&
                !MediaImageCapturePolicy.prefersRenderedView(renderedQuality, visualQuality(drawable))
            if (useDrawable) {
                rendered.recycle()
                return encodeAndRecycle(drawable!!)
            }
            drawable?.recycle()
            return encodeAndRecycle(rendered)
        }
        return drawableFrame(source)?.let { encodeAndRecycle(it) }
    }

    private suspend fun captureSnapshot(bubble: View): String = encodeAndRecycle(snapshot(bubble))

    private suspend fun encodeAndRecycle(frame: Bitmap): String {
        return try { withContext(Dispatchers.Default) { encode(frame) } }
        finally { frame.recycle() }
    }

    private suspend fun capture(source: Drawable): String? {
        val frame = drawDrawable(source, MAX_EDGE) ?: return null
        return encodeAndRecycle(frame)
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
        val source = if (bubble.javaClass.name.contains("MaskImageWithLivePhotoTagView")) bubble
            else imageViewIn(bubble) ?: bubble
        val width = source.width
        val height = source.height
        val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(width, height))
        val w = (width * scale).roundToInt().coerceAtLeast(1)
        val h = (height * scale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            canvas.scale(w.toFloat() / width, h.toFloat() / height)
            FrostedAnalysisView.withGpuCaptureExcluded(source) { source.draw(canvas) }
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            return drawableOf(source)?.let { bitmapSnapshot(it) } ?: throw error
        }
    }

    private fun bitmapSnapshot(original: Bitmap): Bitmap {
        require(!original.isRecycled && original.width > 0 && original.height > 0)
        val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(original.width, original.height))
        val width = (original.width * scale).roundToInt().coerceAtLeast(1)
        val height = (original.height * scale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var scaled: Bitmap? = null
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val scaledBitmap = Bitmap.createScaledBitmap(original, width, height, true)
            scaled = scaledBitmap
            val pixels = if (scaledBitmap.config == Bitmap.Config.HARDWARE)
                scaledBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: throw IllegalStateException("图片无法读取")
            else scaledBitmap
            try {
                canvas.drawBitmap(pixels, null, android.graphics.Rect(0, 0, width, height), null)
            } finally {
                if (pixels !== scaledBitmap) pixels.recycle()
            }
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        } finally {
            if (scaled != null && scaled !== original) scaled.recycle()
        }
    }

    private fun drawDrawable(source: Drawable, maxEdge: Int): Bitmap? {
        val sourceWidth = source.intrinsicWidth
        val sourceHeight = source.intrinsicHeight
        if (sourceWidth <= 0 || sourceHeight <= 0 || maxEdge <= 0) return null
        val scale = minOf(1f, maxEdge.toFloat() / maxOf(sourceWidth, sourceHeight))
        val width = (sourceWidth * scale).roundToInt().coerceAtLeast(1)
        val height = (sourceHeight * scale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val previousBounds = Rect(source.bounds)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            canvas.scale(width.toFloat() / sourceWidth, height.toFloat() / sourceHeight)
            source.setBounds(0, 0, sourceWidth, sourceHeight)
            source.draw(canvas)
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        } finally {
            source.bounds = previousBounds
        }
    }

    private fun drawableFrame(source: View): Bitmap? = drawableOf(source)?.let { bitmap ->
        runCatching { drawDrawable(BitmapDrawable(source.resources, bitmap), MAX_EDGE) }.getOrNull()
    }

    private fun visualQuality(frame: Bitmap): MediaImageCapturePolicy.VisualQuality? = runCatching {
        val width = minOf(frame.width, 32)
        val height = minOf(frame.height, 32)
        val sample = if (width == frame.width && height == frame.height) frame
            else Bitmap.createScaledBitmap(frame, width, height, true)
        try {
            MediaImageCapturePolicy.visualQuality(IntArray(width * height).also {
                sample.getPixels(it, 0, width, 0, 0, width, height)
            })
        } finally {
            if (sample !== frame) sample.recycle()
        }
    }.getOrNull()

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

internal object MediaImageCapturePolicy {
    data class VisualQuality(
        val meanLuminance: Double,
        val colorVariance: Double,
        val opaquePixelRatio: Double,
        val needsDrawableFallback: Boolean,
    )

    fun visualQuality(pixels: IntArray): VisualQuality {
        if (pixels.isEmpty()) return VisualQuality(0.0, 0.0, 0.0, needsDrawableFallback = true)
        var visiblePixels = 0
        var redSum = 0.0
        var greenSum = 0.0
        var blueSum = 0.0
        var redSquareSum = 0.0
        var greenSquareSum = 0.0
        var blueSquareSum = 0.0
        var luminanceSum = 0.0
        for (pixel in pixels) {
            if (pixel ushr 24 < 0x20) continue
            val red = (pixel ushr 16 and 0xff).toDouble()
            val green = (pixel ushr 8 and 0xff).toDouble()
            val blue = (pixel and 0xff).toDouble()
            visiblePixels++
            redSum += red
            greenSum += green
            blueSum += blue
            redSquareSum += red * red
            greenSquareSum += green * green
            blueSquareSum += blue * blue
            luminanceSum += red * 0.2126 + green * 0.7152 + blue * 0.0722
        }
        if (visiblePixels == 0) return VisualQuality(0.0, 0.0, 0.0, needsDrawableFallback = true)
        val count = visiblePixels.toDouble()
        val meanLuminance = luminanceSum / count
        val colorVariance = listOf(
            redSquareSum - redSum * redSum / count,
            greenSquareSum - greenSum * greenSum / count,
            blueSquareSum - blueSum * blueSum / count,
        ).sum() / (count * 3.0)
        val opaquePixelRatio = count / pixels.size
        val needsDrawableFallback = opaquePixelRatio < 0.75 || colorVariance < 16.0 ||
            meanLuminance < 24.0 && colorVariance < 128.0
        return VisualQuality(meanLuminance, colorVariance, opaquePixelRatio, needsDrawableFallback)
    }

    fun prefersRenderedView(rendered: VisualQuality, drawable: VisualQuality?): Boolean =
        !rendered.needsDrawableFallback || drawable?.needsDrawableFallback != false
}
