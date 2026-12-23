package dev.jev.wechatmood.glass

import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.hook.FrostedAnalysisView
import java.lang.ref.WeakReference

/**
 * Returns true when [target] is [source] itself or is below it in the View parent chain.
 *
 * Recording a source that already contains the target would copy the target's cached
 * RenderNode display list into the backdrop node. The target then draws that node again,
 * creating a RenderNode cycle in RenderThread. Keep this policy separate from window-token
 * checks: two views may share a window without one being in the other's subtree.
 */
internal fun <T : Any> isInAncestorChain(target: T, source: T, parent: (T) -> T?): Boolean {
    var ancestor: T? = target
    while (ancestor != null) {
        if (ancestor === source) return true
        ancestor = parent(ancestor)
    }
    return false
}

internal fun isDescendant(target: View, source: View): Boolean =
    isInAncestorChain(target, source) { it.parent as? View }

/** Local RenderNode backdrop. It never owns a Window, Drawable, Activity or worker thread. */
internal class GpuGlassBackdrop(
    target: View,
    source: View,
    private val radiusPx: Float,
    private val density: Float,
    private val excludeTarget: Boolean = false,
    private val scaleFactor: Float = 1f,
    private val materialProvider: () -> GlassMaterialSettings = { ModulePrefs.glassMaterial },
    private val onFallback: ((String) -> Unit)? = null,
) : AutoCloseable {
    private val targetReference = WeakReference(target)
    private val sourceReference = WeakReference(source)
    private var backend: Api31Backend? = null
    private var sourceObserver: ViewTreeObserver? = null
    private var targetObserver: ViewTreeObserver? = null
    private var attached = false
    private var geometryDirty = true
    private var recording = false
    private var closed = false
    private var fallbackNotified = false
    private var lastGeometry: GpuGlassGeometry.Geometry? = null
    private var lastReadyLogAt = -READY_LOG_INTERVAL_MS
    private var lastFailureLogAt = -FAILURE_LOG_INTERVAL_MS
    private var lastFallbackLogAt = -FAILURE_LOG_INTERVAL_MS
    private var pressProgress = 0f

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        onPreDraw()
        true
    }
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener { requestRecord() }
    private val targetLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        geometryDirty = true
        targetReference.get()?.invalidate()
    }
    private val sourceLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        geometryDirty = true
        targetReference.get()?.invalidate()
    }
    private val targetAttachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            updateVisibility()
            requestRecord()
        }

        override fun onViewDetachedFromWindow(v: View) {
            unregisterObservers()
        }
    }
    private val sourceAttachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            updateVisibility()
            requestRecord()
        }

        override fun onViewDetachedFromWindow(v: View) {
            unregisterObservers()
        }
    }

    init {
        require(GpuGlassGeometry.isSupportedScale(scaleFactor))
        require(radiusPx.isFinite() && radiusPx >= 0f)
        require(density.isFinite() && density > 0f)
    }

    fun attach() {
        if (closed || attached) return
        attached = true
        val target = targetReference.get()
        val source = sourceReference.get()
        if (target == null || source == null) return
        if (isDescendant(target, source)) {
            disableForFallback("target-in-source")
            return
        }
        target.addOnAttachStateChangeListener(targetAttachListener)
        source.addOnAttachStateChangeListener(sourceAttachListener)
        target.addOnLayoutChangeListener(targetLayoutListener)
        source.addOnLayoutChangeListener(sourceLayoutListener)
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                backend = Api31Backend(density, scaleFactor)
            } catch (error: OutOfMemoryError) {
                logFailure("effect", error)
                notifyFallback("oom")
            } catch (error: Throwable) {
                logFailure("effect", error)
                notifyFallback("effect-error")
            }
        }
        updateVisibility()
    }

    override fun close() {
        if (closed) return
        closed = true
        unregisterObservers()
        val target = targetReference.get()
        val source = sourceReference.get()
        target?.removeOnAttachStateChangeListener(targetAttachListener)
        source?.removeOnAttachStateChangeListener(sourceAttachListener)
        target?.removeOnLayoutChangeListener(targetLayoutListener)
        source?.removeOnLayoutChangeListener(sourceLayoutListener)
        backend?.close()
        backend = null
        lastGeometry = null
        targetReference.clear()
        sourceReference.clear()
    }

    fun requestRecord() {
        if (closed) return
        if (isTargetInSource()) {
            disableForFallback("target-in-source")
            return
        }
        geometryDirty = true
        if (isVisibleReady()) registerObservers()
        targetReference.get()?.invalidate()
    }

    fun invalidate() = targetReference.get()?.invalidate()

    /** Update effect uniforms from the installed geometry without recording the source subtree. */
    fun refreshMaterial(): Boolean {
        if (closed) return false
        val target = targetReference.get() ?: return false
        val geometry = lastGeometry ?: return false
        if (target.width <= 0 || target.height <= 0) return false
        val requiredBleed = GpuGlassGeometry.requiredCaptureBleedPx(
            density, materialProvider(), minimumBleedPx = MIN_CAPTURE_BLEED_DP * density,
        )
        val availableBleed = minOf(
            geometry.targetLeftInSource - geometry.region.left,
            geometry.targetTopInSource - geometry.region.top,
            geometry.region.right - geometry.targetLeftInSource - target.width,
            geometry.region.bottom - geometry.targetTopInSource - target.height,
        )
        if (availableBleed + .5f < requiredBleed) return false
        return try {
            backend?.updateEffect(GpuGlassGeometry.uniforms(
                target.width, target.height, geometry, radiusPx, density, scaleFactor,
                materialProvider(), pressProgress,
            )) ?: return false
            target.invalidate()
            true
        } catch (error: OutOfMemoryError) {
            logFailure("material", error)
            notifyFallback("oom")
            false
        } catch (error: Throwable) {
            logFailure("material", error)
            notifyFallback("effect-error")
            false
        }
    }

    fun setPressProgress(value: Float) {
        val next = value.coerceIn(0f, 1f)
        if (pressProgress == next || closed) return
        pressProgress = next
        if (!refreshMaterial()) requestRecord()
    }

    fun updateVisibility() {
        if (closed) return
        val target = targetReference.get()
        val source = sourceReference.get()
        if (target == null || source == null) {
            unregisterObservers()
            return
        }
        if (isDescendant(target, source)) {
            disableForFallback("target-in-source")
            return
        }
        if (!target.isAttachedToWindow || !source.isAttachedToWindow ||
            target.width <= 0 || target.height <= 0 || source.width <= 0 || source.height <= 0 ||
            !target.isShown || !source.isShown || target.windowVisibility != View.VISIBLE ||
            source.windowVisibility != View.VISIBLE) {
            unregisterObservers()
            return
        }
        if (!target.isHardwareAccelerated || !source.isHardwareAccelerated) {
            notifyFallback("software")
            unregisterObservers()
            return
        }
        if (backend == null) {
            notifyFallback("effect-error")
            unregisterObservers()
            return
        }
        registerObservers()
    }

    fun isGpuAvailable(): Boolean {
        if (closed || Build.VERSION.SDK_INT < 31 || backend == null) return false
        val target = targetReference.get() ?: return false
        val source = sourceReference.get() ?: return false
        if (isDescendant(target, source)) return false
        return target.isAttachedToWindow && source.isAttachedToWindow && target.width > 0 && target.height > 0 &&
            source.width > 0 && source.height > 0 && target.isShown && source.isShown &&
            target.windowVisibility == View.VISIBLE && source.windowVisibility == View.VISIBLE &&
            target.isHardwareAccelerated && source.isHardwareAccelerated
    }

    private fun isVisibleReady(): Boolean {
        val target = targetReference.get() ?: return false
        val source = sourceReference.get() ?: return false
        if (isDescendant(target, source)) return false
        return target.isAttachedToWindow && source.isAttachedToWindow && target.width > 0 && target.height > 0 &&
            source.width > 0 && source.height > 0 && target.isShown && source.isShown &&
            target.windowVisibility == View.VISIBLE && source.windowVisibility == View.VISIBLE
    }

    fun draw(canvas: Canvas): Boolean {
        if (closed || !canvas.isHardwareAccelerated || !isGpuAvailable()) {
            if (!closed && canvas.isHardwareAccelerated) {
                updateVisibility()
            } else if (!closed) {
                notifyFallback("software")
            }
            return false
        }
        val geometry = lastGeometry ?: return false
        val node = backend?.node ?: return false
        val target = targetReference.get() ?: return false
        try {
            val checkpoint = canvas.save()
            canvas.translate(geometry.drawX, geometry.drawY)
            if (scaleFactor != 1f) canvas.scale(1f / scaleFactor, 1f / scaleFactor)
            canvas.drawRenderNode(node)
            canvas.restoreToCount(checkpoint)
            if (geometryChanged(target)) geometryDirty = true
            return true
        } catch (error: OutOfMemoryError) {
            logFailure("draw", error)
            notifyFallback("oom")
            return false
        } catch (error: Throwable) {
            logFailure("draw", error)
            notifyFallback("draw-error")
            return false
        }
    }

    private fun onPreDraw() {
        if (closed || recording) {
            if (recording) geometryDirty = true
            return
        }
        val target = targetReference.get() ?: return
        val source = sourceReference.get() ?: return
        if (!isGpuAvailable()) {
            updateVisibility()
            return
        }
        registerObservers()
        val geometry = try { geometry(source, target) }
        catch (error: OutOfMemoryError) {
            logFailure("geometry", error)
            notifyFallback("oom")
            return
        } catch (error: Throwable) {
            logFailure("geometry", error)
            notifyFallback("geometry-error")
            return
        } ?: return
        val changed = geometryChanged(geometry, target)
        if (!geometryDirty && !changed && !source.isDirty) return
        if (recordSource(source, target, geometry)) {
            geometryDirty = false
            lastGeometry = geometry
            target.invalidate()
            logReady(geometry, target)
        }
    }

    private fun recordSource(source: View, target: View, geometry: GpuGlassGeometry.Geometry): Boolean {
        val backend = backend ?: return false
        if (isDescendant(target, source)) {
            disableForFallback("target-in-source")
            return false
        }
        val nodeSize = GpuGlassGeometry.nodeSize(geometry.region, scaleFactor) ?: return false
        val uniforms = GpuGlassGeometry.uniforms(
            target.width, target.height, geometry, radiusPx, density, scaleFactor,
            materialProvider(), pressProgress,
        )
        try {
            backend.updateEffect(uniforms)
        } catch (error: OutOfMemoryError) {
            logFailure("effect", error)
            notifyFallback("oom")
            return false
        } catch (error: Throwable) {
            logFailure("effect", error)
            notifyFallback("effect-error")
            return false
        }

        var began = false
        var failure: Throwable? = null
        recording = true
        try {
            backend.node.setPosition(0, 0, nodeSize.width, nodeSize.height)
            val recordingCanvas = backend.node.beginRecording(nodeSize.width, nodeSize.height)
            began = true
            recordingCanvas.scale(scaleFactor, scaleFactor)
            recordingCanvas.translate(-geometry.region.left, -geometry.region.top)
            withTargetExcluded(source, target) {
                FrostedAnalysisView.withGpuCaptureExcluded(source) { source.draw(recordingCanvas) }
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            if (began) {
                try {
                    backend.node.endRecording()
                } catch (error: Throwable) {
                    if (failure == null) failure = error
                }
            }
            recording = false
        }
        if (failure != null) {
            if (failure is OutOfMemoryError) {
                logFailure("record", failure!!)
                notifyFallback("oom")
            } else {
                logFailure("record", failure!!)
                notifyFallback("record-error")
            }
            return false
        }
        lastTargetWidth = target.width
        lastTargetHeight = target.height
        return true
    }

    private fun withTargetExcluded(source: View, target: View, block: () -> Unit) {
        if (!excludeTarget || source === target || !isDescendantOf(target, source)) {
            block()
            return
        }
        val originalAlpha = target.alpha
        try {
            target.alpha = 0f
            block()
        } finally {
            target.alpha = originalAlpha
        }
    }

    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    private fun geometry(source: View, target: View): GpuGlassGeometry.Geometry? {
        val sourceOrigin = IntArray(2)
        val targetOrigin = IntArray(2)
        try {
            source.getLocationOnScreen(sourceOrigin)
            target.getLocationOnScreen(targetOrigin)
        } catch (_: Throwable) {
            source.getLocationInWindow(sourceOrigin)
            target.getLocationInWindow(targetOrigin)
        }
        return GpuGlassGeometry.compute(
            source.width,
            source.height,
            target.width,
            target.height,
            (targetOrigin[0] - sourceOrigin[0]).toFloat(),
            (targetOrigin[1] - sourceOrigin[1]).toFloat(),
            GpuGlassGeometry.requiredCaptureBleedPx(
                density, materialProvider(), minimumBleedPx = MIN_CAPTURE_BLEED_DP * density,
            ),
        )
    }

    private fun geometryChanged(target: View): Boolean {
        val source = sourceReference.get() ?: return true
        val geometry = try { geometry(source, target) } catch (_: Throwable) { return true }
        return geometryChanged(geometry, target)
    }

    private fun geometryChanged(geometry: GpuGlassGeometry.Geometry?, target: View): Boolean =
        geometry != lastGeometry || target.width != lastTargetWidth || target.height != lastTargetHeight

    private var lastTargetWidth = -1
    private var lastTargetHeight = -1

    private fun isTargetInSource(): Boolean {
        val target = targetReference.get() ?: return false
        val source = sourceReference.get() ?: return false
        return isDescendant(target, source)
    }

    private fun disableForFallback(reason: String) {
        if (closed) return
        unregisterObservers()
        backend?.close()
        backend = null
        notifyFallback(reason)
    }

    private fun registerObservers() {
        val source = sourceReference.get() ?: return
        val target = targetReference.get() ?: return
        val sourceTree = source.viewTreeObserver.takeIf { it.isAlive }
        val targetTree = target.viewTreeObserver.takeIf { it.isAlive }
        if (sourceTree != null && sourceObserver !== sourceTree) {
            sourceObserver?.takeIf { it.isAlive }?.let {
                it.removeOnPreDrawListener(preDrawListener)
                it.removeOnScrollChangedListener(scrollListener)
            }
            sourceTree.addOnPreDrawListener(preDrawListener)
            sourceTree.addOnScrollChangedListener(scrollListener)
            sourceObserver = sourceTree
        }
        if (targetTree == null || targetTree === sourceTree) {
            targetObserver?.takeIf { it.isAlive }?.let {
                it.removeOnPreDrawListener(preDrawListener)
                it.removeOnScrollChangedListener(scrollListener)
            }
            targetObserver = null
        }
        if (targetTree != null && targetTree !== sourceTree && targetObserver !== targetTree) {
            targetObserver?.takeIf { it.isAlive }?.let {
                it.removeOnPreDrawListener(preDrawListener)
                it.removeOnScrollChangedListener(scrollListener)
            }
            targetTree.addOnPreDrawListener(preDrawListener)
            targetTree.addOnScrollChangedListener(scrollListener)
            targetObserver = targetTree
        }
    }

    private fun unregisterObservers() {
        sourceObserver?.takeIf { it.isAlive }?.let {
            it.removeOnPreDrawListener(preDrawListener)
            it.removeOnScrollChangedListener(scrollListener)
        }
        targetObserver?.takeIf { it.isAlive }?.let {
            it.removeOnPreDrawListener(preDrawListener)
            it.removeOnScrollChangedListener(scrollListener)
        }
        val source = sourceReference.get()
        val target = targetReference.get()
        source?.viewTreeObserver?.takeIf { it.isAlive }?.let {
            it.removeOnPreDrawListener(preDrawListener)
            it.removeOnScrollChangedListener(scrollListener)
        }
        target?.viewTreeObserver?.takeIf { it.isAlive && it !== source?.viewTreeObserver }?.let {
            it.removeOnPreDrawListener(preDrawListener)
            it.removeOnScrollChangedListener(scrollListener)
        }
        sourceObserver = null
        targetObserver = null
    }

    private fun logReady(geometry: GpuGlassGeometry.Geometry, target: View) {
        val now = SystemClock.uptimeMillis()
        if (now - lastReadyLogAt < READY_LOG_INTERVAL_MS) return
        lastReadyLogAt = now
        MoodLog.i(
            "GLASS_GPU_READY api=${Build.VERSION.SDK_INT} lens=${Build.VERSION.SDK_INT >= 33} " +
                "w=${target.width} h=${target.height} " +
                "region=${geometry.region.left},${geometry.region.top},${geometry.region.right},${geometry.region.bottom} " +
                "draw=${geometry.drawX},${geometry.drawY} scale=$scaleFactor",
        )
    }

    private fun logFailure(stage: String, error: Throwable) {
        val now = SystemClock.uptimeMillis()
        if (now - lastFailureLogAt < FAILURE_LOG_INTERVAL_MS) return
        lastFailureLogAt = now
        MoodLog.w("GLASS_GPU_RECORD_FAILED stage=$stage reason=${error.javaClass.simpleName}")
    }

    private fun notifyFallback(reason: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastFallbackLogAt >= FAILURE_LOG_INTERVAL_MS) {
            lastFallbackLogAt = now
            MoodLog.w("GLASS_GPU_FALLBACK reason=$reason")
        }
        if (fallbackNotified || closed) return
        fallbackNotified = true
        runCatching { onFallback?.invoke(reason) }
    }

    @RequiresApi(31)
    private class Api31Backend(private val density: Float, private val scaleFactor: Float) {
        val node = RenderNode("YanwaiGpuGlass")
        private val colorMatrix = RenderEffect.createColorFilterEffect(
            ColorMatrixColorFilter(ColorMatrix(AuraColorMatrix.values)),
        )
        private var blur: RenderEffect? = null
        private var lens: Api33Lens? = null
        private var lastBlurRadius = Float.NaN
        private var lastLensBlurRadius = Float.NaN

        fun updateEffect(uniforms: GpuGlassGeometry.Uniforms) {
            if (Build.VERSION.SDK_INT >= 33) {
                if (uniforms.refractionHeight <= 0f || uniforms.refractionAmount == 0f) {
                    val blurEffect = if (uniforms.blurRadius <= 0f) RenderEffect.createOffsetEffect(0f, 0f)
                        else RenderEffect.createBlurEffect(uniforms.blurRadius, uniforms.blurRadius,
                            Shader.TileMode.CLAMP)
                    check(node.setRenderEffect(RenderEffect.createChainEffect(blurEffect, colorMatrix)))
                    lastBlurRadius = uniforms.blurRadius
                    return
                }
                val current = if (lens == null || uniforms.blurRadius != lastLensBlurRadius) {
                    Api33Lens(uniforms.blurRadius, colorMatrix).also {
                        lens = it; lastLensBlurRadius = uniforms.blurRadius
                    }
                } else requireNotNull(lens)
                current.update(uniforms)
                check(node.setRenderEffect(current.effect))
            } else {
                val current = if (blur == null || uniforms.blurRadius != lastBlurRadius) blurEffect(uniforms.blurRadius)
                    .also { blur = it; lastBlurRadius = uniforms.blurRadius } else requireNotNull(blur)
                check(node.setRenderEffect(RenderEffect.createChainEffect(current, colorMatrix)))
            }
        }

        fun close() {
            runCatching { node.setRenderEffect(null) }
            runCatching { node.discardDisplayList() }
            lens = null
            blur = null
            lastBlurRadius = Float.NaN
            lastLensBlurRadius = Float.NaN
        }

        @RequiresApi(33)
        private class Api33Lens(blurRadius: Float, colorMatrix: RenderEffect) {
            private val shader = android.graphics.RuntimeShader(GlassLensShader.SOURCE)
            private val blur = if (blurRadius <= 0f) RenderEffect.createOffsetEffect(0f, 0f)
                else RenderEffect.createBlurEffect(blurRadius, blurRadius, Shader.TileMode.CLAMP)
            val effect: RenderEffect
            private var last = FloatArray(0)
            private var lastUniformLogAt = -500L

            init {
                val lensEffect = RenderEffect.createRuntimeShaderEffect(shader, "content")
                val matrixAndBlur = RenderEffect.createChainEffect(blur, colorMatrix)
                effect = RenderEffect.createChainEffect(lensEffect, matrixAndBlur)
            }

            fun update(uniforms: GpuGlassGeometry.Uniforms) {
                val values = floatArrayOf(
                    uniforms.sizeWidth, uniforms.sizeHeight, uniforms.offsetX, uniforms.offsetY,
                    uniforms.cornerRadius, uniforms.refractionHeight, uniforms.refractionAmount,
                    uniforms.depthEffect, uniforms.chromaticAberration, uniforms.density,
                )
                if (!values.contentEquals(last)) {
                    shader.setFloatUniform("size", uniforms.sizeWidth, uniforms.sizeHeight)
                    shader.setFloatUniform("offset", uniforms.offsetX, uniforms.offsetY)
                    shader.setFloatUniform(
                        "cornerRadii", uniforms.cornerRadius, uniforms.cornerRadius,
                        uniforms.cornerRadius, uniforms.cornerRadius,
                    )
                    shader.setFloatUniform("refractionHeight", uniforms.refractionHeight)
                    shader.setFloatUniform("refractionAmount", uniforms.refractionAmount)
                    shader.setFloatUniform("depthEffect", uniforms.depthEffect)
                    shader.setFloatUniform("chromaticAberration", uniforms.chromaticAberration)
                    last = values
                    val now = SystemClock.uptimeMillis()
                    if (now - lastUniformLogAt >= UNIFORM_LOG_INTERVAL_MS) {
                        lastUniformLogAt = now
                        MoodLog.d("GLASS_LENS_UNIFORMS h=${uniforms.refractionHeight} " +
                            "a=${uniforms.refractionAmount} chroma=${uniforms.chromaticAberration} " +
                        "density=${uniforms.density}")
                    }
                }
            }
        }

        private fun blurEffect(radius: Float): RenderEffect =
            if (radius <= 0f) RenderEffect.createOffsetEffect(0f, 0f)
            else RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
    }

    private companion object {
        const val MIN_CAPTURE_BLEED_DP = 24f
        const val UNIFORM_LOG_INTERVAL_MS = 500L
        const val READY_LOG_INTERVAL_MS = 10_000L
        const val FAILURE_LOG_INTERVAL_MS = 10_000L
    }
}
