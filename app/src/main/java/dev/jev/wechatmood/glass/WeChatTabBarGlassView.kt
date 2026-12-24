package dev.jev.wechatmood.glass

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.LinearGradient
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.jev.wechatmood.core.ModulePrefs

internal class WeChatTabBarGlassView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val glass = LiquidGlass.surface(this, radiusDp = WeChatTabBarGlassGeometry.CORNER_RADIUS_DP,
        tintAlpha = .40f, liquidLens = true, minimumTintAlpha = .62f)
    private val indicator = Paint(Paint.ANTI_ALIAS_FLAG)
    private val indicatorRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private var source: View? = null
    private var forceCpuBackdrop = false
    private var gpuBackdrop: GpuGlassBackdrop? = null
    private var cpuBackdrop: LiveGlassBackdropBinding? = null
    private var indicatorCenter = 0f
    private var indicatorTarget = 0f
    private var indicatorAnimator: ValueAnimator? = null
    private var tabCount = 0
    private var selectedIndex = 0
    private var bottomInsetPx = 0

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        indicator.color = if (context.glassDark()) 0x32FFFFFF else 0x46FFFFFF
        indicatorRim.color = if (context.glassDark()) 0x66FFFFFF else 0x80FFFFFF.toInt()
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            updateBottomInset(insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom)
            insets
        }
    }

    fun bindBackdrop(content: View, forceCpu: Boolean = false) {
        source = content
        forceCpuBackdrop = forceCpu
        if (isAttachedToWindow) bindBackend()
    }

    fun selectTab(index: Int, count: Int, animate: Boolean) {
        if (count <= 0) return
        tabCount = count
        selectedIndex = index.coerceIn(0, count - 1)
        val next = WeChatTabBarGlassGeometry.indicatorCenterX(width, density, tabCount, selectedIndex) ?: return
        indicatorAnimator?.cancel()
        indicatorTarget = next
        if (!animate || indicatorCenter == 0f) {
            indicatorCenter = next
            invalidate()
            return
        }
        val start = indicatorCenter
        indicatorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = WeChatTabBarGlassGeometry.INDICATOR_DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                indicatorCenter = WeChatTabBarGlassGeometry.interpolate(start, next, it.animatedValue as Float)
                invalidate()
            }
            start()
        }
    }

    fun refreshBackdrop() {
        gpuBackdrop?.requestRecord()
        cpuBackdrop?.updateVisibility()
        invalidate()
    }

    private fun updateBottomInset(inset: Int) {
        val normalized = inset.coerceAtLeast(0)
        if (bottomInsetPx == normalized) return
        bottomInsetPx = normalized
        invalidate()
    }

    private fun bindBackend() {
        releaseBackend()
        val content = source ?: return
        if (forceCpuBackdrop) {
            switchToCpuBackdrop()
            return
        }
        var fallbackPending = false
        val gpu = LiquidGlass.gpuBackdrop(target = this, source = content, drawable = glass,
            excludeTarget = false, materialProvider = { ModulePrefs.glassMaterial },
            onFallback = {
                fallbackPending = true
                if (gpuBackdrop != null) switchToCpuBackdrop()
            })
        gpuBackdrop = gpu
        if (gpu == null || fallbackPending) switchToCpuBackdrop() else gpu.updateVisibility()
    }

    private fun switchToCpuBackdrop() {
        gpuBackdrop?.close()
        gpuBackdrop = null
        glass.setGpuBackdrop(null)
        if (cpuBackdrop == null) source?.let {
            cpuBackdrop = LiquidGlass.liveBackdrop(this, it, glass, intervalMs = 800L)
        }
        cpuBackdrop?.updateVisibility()
        invalidate()
    }

    private fun releaseBackend() {
        gpuBackdrop?.close()
        gpuBackdrop = null
        cpuBackdrop?.close()
        cpuBackdrop = null
        glass.setGpuBackdrop(null)
        glass.setBackdrop(null)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        bindBackend()
        ViewCompat.requestApplyInsets(this)
    }

    override fun onDetachedFromWindow() {
        indicatorAnimator?.cancel()
        indicatorAnimator = null
        releaseBackend()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        if (tabCount > 0) {
            val index = WeChatTabBarGlassGeometry.indicatorCenterX(width, density, tabCount, selectedIndex)
            if (index != null) {
                indicatorAnimator?.cancel()
                indicatorCenter = index
                indicatorTarget = index
            }
        }
        refreshBackdrop()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val capsule = WeChatTabBarGlassGeometry.capsule(width, height, density, bottomInsetPx) ?: return
        val left = capsule.left.toInt()
        val top = capsule.top.toInt()
        val right = capsule.right.toInt()
        val bottom = capsule.bottom.toInt()
        glass.bounds = Rect(left, top, right, bottom)
        glass.draw(canvas)
        if (tabCount <= 0 || indicatorCenter == 0f) return
        val availableWidth = capsule.right - capsule.left
        val slotWidth = availableWidth / tabCount
        val indicatorWidth = minOf(WeChatTabBarGlassGeometry.INDICATOR_WIDTH_DP * density, slotWidth * .8f)
        val indicatorHeight = minOf(WeChatTabBarGlassGeometry.INDICATOR_HEIGHT_DP * density,
            (capsule.bottom - capsule.top) * .66f)
        if (indicatorWidth <= 0f || indicatorHeight <= 0f) return
        val indicatorBounds = RectF(indicatorCenter - indicatorWidth / 2f,
            capsule.bottom / 2f - indicatorHeight / 2f,
            indicatorCenter + indicatorWidth / 2f,
            capsule.bottom / 2f + indicatorHeight / 2f)
        indicator.shader = LinearGradient(0f, indicatorBounds.top, 0f, indicatorBounds.bottom,
            if (context.glassDark()) 0x36FFFFFF else 0x52FFFFFF,
            if (context.glassDark()) 0x16FFFFFF else 0x28FFFFFF, Shader.TileMode.CLAMP)
        val radius = indicatorHeight / 2f
        canvas.drawRoundRect(indicatorBounds, radius, radius, indicator)
        indicator.shader = null
        canvas.drawRoundRect(indicatorBounds, radius, radius, indicatorRim)
    }
}
