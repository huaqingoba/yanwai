package dev.jev.wechatmood.glass

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ModulePrefs
import java.io.Closeable
import kotlin.math.ceil

internal fun Context.glassDark() = resources.configuration.uiMode and
    Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

/** Published bitmaps are immutable and GC-owned: several drawables may share a frame. */
internal class GlassBackdrop(val levels: List<Bitmap>, val area: RectF, val blurRadius: Int) {
    val image get() = levels[0] // Fully blurred at capture resolution; avoid enlarging half-size texels.
    fun recycle() { levels.forEach { if (!it.isRecycled) it.recycle() } }

    /** Owns only a software bitmap/geometry: filtering and blur may safely run off the UI thread. */
    class Capture internal constructor(private val bitmap: Bitmap, private val area: RectF,
        private val width: Int, private val height: Int, private val sigmaScreenPx: Float,
        private val inputOwner: Closeable? = null) : Closeable {
        fun prepare(): GlassBackdrop {
            var filtered: Bitmap? = null
            try {
                val input = if (bitmap.width == width && bitmap.height == height) bitmap else {
                    val scaled = try {
                        Bitmap.createScaledBitmap(bitmap, width, height, true)
                    } catch (_: Exception) {
                        filteredCopy()
                    } catch (_: OutOfMemoryError) {
                        filteredCopy()
                    }
                    filtered = scaled
                    scaled
                }
                return GlassBackdrop.prepare(input, area, sigmaScreenPx)
            } finally {
                filtered?.takeUnless { it === bitmap }?.recycle()
            }
        }

        /** Bounded software-canvas fallback if the platform scaling helper rejects the frame. */
        private fun filteredCopy(): Bitmap {
            val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                Canvas(result).drawBitmap(bitmap, null, RectF(0f, 0f, width.toFloat(), height.toFloat()),
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                return result
            } catch (error: Throwable) {
                result.recycle()
                throw error
            }
        }

        override fun close() {
            if (inputOwner != null) inputOwner.close() else if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    companion object {
        private const val FAILURE_LOG_INTERVAL_MS = 10_000L
        private var lastFailureLogAt = -FAILURE_LOG_INTERVAL_MS

        @Synchronized private fun logSnapshotFailure(stage: String, error: Throwable) {
            val now = SystemClock.uptimeMillis()
            if (now - lastFailureLogAt < FAILURE_LOG_INTERVAL_MS) return
            lastFailureLogAt = now
            MoodLog.w("GLASS_SNAPSHOT_FAILED stage=$stage reason=${error.javaClass.simpleName}: ${error.message}")
        }

        fun prepare(bitmap: Bitmap, area: RectF, sigmaScreenPx: Float): GlassBackdrop {
            val areaWidth = area.width()
            val blurRadius = GlassBlur.radius(sigmaScreenPx, bitmap.width / areaWidth)
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            AuraColorMatrix.applyInPlace(pixels)
            val levels = ArrayList<Bitmap>(3)
            try {
                // Recompute the radius from each level's actual width, including odd-size rounding.
                val pyramid = GlassBlur.pyramid(pixels, bitmap.width, bitmap.height) { width ->
                    GlassBlur.radius(sigmaScreenPx, width / areaWidth)
                }
                for (level in pyramid) {
                    levels += Bitmap.createBitmap(level.pixels, level.width, level.height, Bitmap.Config.ARGB_8888)
                }
                return GlassBackdrop(levels, area, blurRadius)
            } catch (error: Throwable) {
                levels.forEach { it.recycle() } // None have been published to a drawable yet.
                throw error
            }
        }

        /** Synchronous entry for existing static surfaces. Live surfaces split snapshot/prepare. */
        fun capture(source: View, target: View, excludeTarget: Boolean = false): GlassBackdrop? {
            return try {
                snapshot(source, target, excludeTarget)?.use { it.prepare() }
            } catch (error: Exception) { logSnapshotFailure("capture", error); null }
            catch (error: OutOfMemoryError) { logSnapshotFailure("capture", error); null }
        }

        /** UI thread only: record target + bleed, never the full decor, and never its own glass. */
        fun snapshot(source: View, target: View, excludeTarget: Boolean = false): Capture? {
            return snapshot(source, target, excludeTarget, allowUnsupportedApi = false)
        }

        /** Separate-window CPU fallback remains available below API 31 when RenderEffect is unavailable. */
        fun snapshotForLiveFallback(source: View, target: View, excludeTarget: Boolean = false): Capture? =
            snapshot(source, target, excludeTarget, allowUnsupportedApi = true)

        /** UI-thread View draw only; the worker returns the reusable input after copying/blur. */
        fun snapshotAnalysisRoot(source: View, width: Int, height: Int,
            buffer: AnalysisRootCaptureBuffer<AnalysisRootCaptureRaster>): Capture? {
            if (source.width <= 0 || source.height <= 0 || !source.isAttachedToWindow || !source.isShown ||
                source.windowVisibility != View.VISIBLE ||
                width <= 0 || height <= 0 || width > source.width || height > source.height) return null
            var input: AnalysisRootCaptureBuffer.Lease<AnalysisRootCaptureRaster>? = null
            return try {
                val area = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat())
                val lease = buffer.acquire(width, height)
                input = lease
                val bitmap = lease.value.bitmap
                bitmap.eraseColor(if (source.context.glassDark()) 0xFF15251F.toInt() else 0xFFF0F6F3.toInt())
                val canvas = lease.value.canvas
                val checkpoint = canvas.save()
                try {
                    canvas.scale(width / area.width(), height / area.height())
                    dev.jev.wechatmood.hook.FrostedAnalysisView.withGpuCaptureExcluded(source) {
                        source.draw(canvas)
                    }
                } finally { canvas.restoreToCount(checkpoint) }
                val sigmaScreenPx = source.resources.displayMetrics.density * ModulePrefs.glassMaterial.blurSigmaDp()
                Capture(bitmap, area, width, height, sigmaScreenPx, inputOwner = lease).also { input = null }
            } catch (error: Exception) {
                logSnapshotFailure("analysis-root", error)
                null
            } catch (error: OutOfMemoryError) {
                logSnapshotFailure("analysis-root", error)
                null
            } finally {
                input?.close() // Failed draws return the lease too; the next capture erases every pixel.
            }
        }

        private fun snapshot(source: View, target: View, excludeTarget: Boolean,
            allowUnsupportedApi: Boolean): Capture? {
            if (!allowUnsupportedApi && !GlassMaterial.supportsBlur(Build.VERSION.SDK_INT)) return null
            if (source.width <= 0 || source.height <= 0 || !source.isAttachedToWindow || !source.isShown ||
                source.windowVisibility != View.VISIBLE || target.width <= 0 || target.height <= 0 ||
                !target.isAttachedToWindow || !target.isShown || target.windowVisibility != View.VISIBLE) return null
            var ancestor: View? = target
            var targetInsideSource = false
            while (ancestor != null) {
                if (ancestor === source) {
                    targetInsideSource = true
                    if (!excludeTarget) return null // Never sample a surface into itself.
                    break
                }
                ancestor = ancestor.parent as? View
            }
            return try {
                val sourceOrigin = IntArray(2); val targetOrigin = IntArray(2)
                source.getLocationOnScreen(sourceOrigin); target.getLocationOnScreen(targetOrigin)
                val x = (targetOrigin[0] - sourceOrigin[0]).toFloat()
                val y = (targetOrigin[1] - sourceOrigin[1]).toFloat()
                val density = target.resources.displayMetrics.density
                val material = ModulePrefs.glassMaterial.normalized
                val bleed = GpuGlassGeometry.requiredCaptureBleedPx(
                    density, material, pressProgress = 1f,
                    minimumBleedPx = density * GlassMaterial.SAMPLE_BLEED_DP,
                )
                val sigmaScreenPx = density * ModulePrefs.glassMaterial.blurSigmaDp()
                val area = RectF(x - bleed, y - bleed, x + target.width + bleed, y + target.height + bleed)
                // Keep the expanded source rectangle even at screen edges. The backdrop shader
                // clamps its actual edge pixels; no transparent/black padding enters the blur.
                if (!area.intersect(0f, 0f, source.width.toFloat(), source.height.toFloat())) return null
                val size = GlassMaterial.captureSize(area.width(), area.height()) ?: return null
                val rasterWidth = size.width
                val rasterHeight = size.height
                val omitTarget = excludeTarget && targetInsideSource
                val bitmap = render(source, target, area, rasterWidth, rasterHeight, omitTarget)
                    ?: if (rasterWidth != size.width || rasterHeight != size.height)
                        render(source, target, area, size.width, size.height, omitTarget) else null
                bitmap ?: return null
                area.offset(-x, -y) // Store in target-local coordinates, including bleed.
                Capture(bitmap, area, size.width, size.height, sigmaScreenPx)
            } catch (error: Exception) {
                logSnapshotFailure("snapshot", error)
                null // Hardware-only host images may reject a software canvas. Keep the readable fill.
            } catch (error: OutOfMemoryError) {
                logSnapshotFailure("snapshot", error)
                null
            }
        }

        private fun render(source: View, target: View, area: RectF, width: Int, height: Int,
            omitTarget: Boolean): Bitmap? {
            var bitmap: Bitmap? = null
            return try {
                val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap = image
                image.eraseColor(if (target.context.glassDark()) 0xFF15251F.toInt() else 0xFFF0F6F3.toInt())
                val canvas = Canvas(image)
                canvas.scale(width / area.width(), height / area.height())
                canvas.translate(-area.left, -area.top)
                val originalAlpha = target.alpha
                try {
                    if (omitTarget) target.alpha = 0f
                    dev.jev.wechatmood.hook.FrostedAnalysisView.withGpuCaptureExcluded(source) {
                        source.draw(canvas)
                    }
                } finally {
                    if (omitTarget) target.alpha = originalAlpha
                }
                image
            } catch (error: Exception) {
                bitmap?.recycle()
                logSnapshotFailure("render", error)
                null
            } catch (error: OutOfMemoryError) {
                bitmap?.recycle()
                logSnapshotFailure("render", error)
                null
            }
        }
    }
}

/** View capture Surface held behind an exclusive lease; neither Bitmap nor Canvas is published. */
internal class AnalysisRootCaptureRaster(val bitmap: Bitmap) {
    val canvas = Canvas(bitmap)
}

/** Prepared, shared background input. No UI subtree is recorded to make ordinary cards. */
internal class GlassScene(private val owner: View) {
    val background = GlassAmbientDrawable(owner.context.glassDark())
    private var cached: GlassBackdrop? = null
    private var width = 0
    private var height = 0
    private var dark = owner.context.glassDark()

    fun frame(): GlassBackdrop? {
        if (!GlassMaterial.supportsBlur(Build.VERSION.SDK_INT) || owner.width <= 0 || owner.height <= 0) return null
        if (width == owner.width && height == owner.height && dark == owner.context.glassDark()) return cached
        width = owner.width; height = owner.height; dark = owner.context.glassDark()
        background.dark = dark
        var bitmap: Bitmap? = null
        cached = try {
            val scale = minOf(1f, GlassMaterial.SCENE_EDGE.toFloat() / maxOf(width, height))
            bitmap = Bitmap.createBitmap(ceil(width * scale).toInt().coerceAtLeast(1),
                ceil(height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(bitmap.width.toFloat() / width, bitmap.height.toFloat() / height)
            background.setBounds(0, 0, width, height)
            background.draw(canvas)
            GlassBackdrop.prepare(bitmap, RectF(0f, 0f, width.toFloat(), height.toFloat()),
                owner.resources.displayMetrics.density * ModulePrefs.glassMaterial.blurSigmaDp())
        } catch (_: Exception) { null }
        catch (_: OutOfMemoryError) { null }
        finally { bitmap?.recycle() }
        return cached
    }

    fun updateTheme() { background.dark = owner.context.glassDark(); width = 0; owner.invalidate() }
    fun release() { cached = null; width = 0; height = 0 }
}

/** Large, quiet color fields give transparent surfaces depth without competing with text. */
internal class GlassAmbientDrawable(var dark: Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var gradients = emptyArray<Shader>()
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastDark = !dark
    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
        if (w <= 0 || h <= 0) return
        if (lastWidth != bounds.width() || lastHeight != bounds.height() || lastDark != dark) {
            lastWidth = bounds.width(); lastHeight = bounds.height(); lastDark = dark
            gradients = arrayOf(
                RadialGradient(w * .04f, h * .12f, w * .95f,
                    if (dark) 0x6B247965 else 0x7056D6B5, 0, Shader.TileMode.CLAMP),
                RadialGradient(w * 1.08f, h * .48f, w * .9f,
                    if (dark) 0x3D596DAB else 0x6288A8DF, 0, Shader.TileMode.CLAMP),
                RadialGradient(w * .22f, h * .96f, w * .85f,
                    if (dark) 0x3238877C else 0x55D9C895, 0, Shader.TileMode.CLAMP))
        }
        canvas.drawColor(if (dark) 0xFF101B18.toInt() else 0xFFF1F6F4.toInt())
        for (shader in gradients) { paint.shader = shader; canvas.drawRect(bounds, paint) }
        paint.shader = null
    }
    override fun setAlpha(alpha: Int) { /* The scene is always opaque. Surface alpha is separate. */ }
    override fun setColorFilter(colorFilter: ColorFilter?) { }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.OPAQUE
}
