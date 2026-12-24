package dev.jev.wechatmood.glass

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.navigation.NavigationBarMenuView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputLayout
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.core.ModulePrefs

internal interface GlassSceneOwner { val glassScene: GlassScene }

/** App toolbar surface shares the same sampled scene as cards and navigation. */
internal class LiquidGlassToolbar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    MaterialToolbar(context, attrs) {
    init { background = LiquidGlass.surface(this, radiusDp = 0f, tintAlpha = GlassMaterial.TOP_BAR_TINT_ALPHA) }
}

/** Filled-box Material fields keep their focus/label behavior over the shared glass surface. */
internal class LiquidGlassTextInputLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TextInputLayout(context, attrs) {
    init {
        val glass = LiquidGlass.surface(this, radiusDp = 16f, tintAlpha = GlassMaterial.SURFACE_TINT_ALPHA,
            border = if (context.glassDark()) 0x664F7263 else 0x665C786D)
        background = glass
        setBoxBackgroundColor(Color.TRANSPARENT)
    }
}

/** Popup and selected-value surfaces for the native host-side range selectors. */
internal class LiquidGlassSpinner @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    Spinner(context, attrs) {
    private val density = resources.displayMetrics.density
    private val dark = context.glassDark()
    private val glass = LiquidGlass.surface(this, radiusDp = 14f,
        fill = if (dark) 0xFF1B2B24.toInt() else 0xFFF3F8F5.toInt(),
        tintAlpha = GlassMaterial.SURFACE_TINT_ALPHA,
        border = if (dark) 0x66527768 else 0x665C786D)
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (dark) 0xFFB8CBBF.toInt() else 0xFF53665D.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    init {
        val end = paddingEnd
        background = glass
        setPaddingRelative(paddingStart, paddingTop, end + dp(22), paddingBottom)
        minimumHeight = maxOf(minimumHeight, dp(48))
        setPopupBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
            setColor(if (dark) 0xE61A2923.toInt() else 0xE6F0F7F3.toInt())
            setStroke(dp(1), if (dark) 0xFF394B40.toInt() else 0xFFD1DDD5.toInt())
            cornerRadius = dp(16).toFloat()
        })
        LiquidGlass.bindActivityBackdrop(this, glass)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val half = dp(4).toFloat()
        val centerX = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) dp(14).toFloat() else width - dp(14).toFloat()
        val centerY = height / 2f
        val direction = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) -1f else 1f
        canvas.drawPath(Path().apply {
            moveTo(centerX - half * direction, centerY - half * .45f)
            lineTo(centerX, centerY + half * .45f)
            lineTo(centerX + half * direction, centerY - half * .45f)
        }, arrowPaint)
    }

    private fun dp(value: Int) = (value * density).toInt()
}

/** Sibling composition: page content is sampled, navigation is outside that subtree. */
internal class LiquidGlassSceneLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    FrameLayout(context, attrs), GlassSceneOwner {
    override val glassScene = GlassScene(this)
    init { background = glassScene.background }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); glassScene.updateTheme() }
    override fun onDetachedFromWindow() { glassScene.release(); super.onDetachedFromWindow() }
}

/** A vertical page variant preserves reader measurement, fullscreen and system-inset contracts. */
internal class LiquidGlassPageLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs), GlassSceneOwner {
    override val glassScene = GlassScene(this)
    init { background = glassScene.background }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); glassScene.updateTheme() }
    override fun onDetachedFromWindow() { glassScene.release(); super.onDetachedFromWindow() }
}

/** Clickable settings entry whose ripple remains above the shared glass surface. */
internal class LiquidGlassEntryLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    init {
        val surface = LiquidGlass.surface(this, radiusDp = 18f, tintAlpha = GlassMaterial.SURFACE_TINT_ALPHA)
        background = surface
        foreground = RippleDrawable(ColorStateList.valueOf(if (context.glassDark()) 0x24FFFFFF else 0x24306054),
            null, GradientDrawable().apply { cornerRadius = 18f * resources.displayMetrics.density; setColor(Color.WHITE) })
        elevation = resources.displayMetrics.density * 2f
    }
}

/** Material still owns its ripple, check state, children, measurement and accessibility. */
internal class LiquidGlassCardView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.materialCardViewStyle) : MaterialCardView(context, attrs, defStyleAttr) {
    private val glass = LiquidGlass.surface(this, radiusDp = radius / resources.displayMetrics.density,
        tintAlpha = GlassMaterial.SURFACE_TINT_ALPHA)
    init {
        setCardBackgroundColor(Color.TRANSPARENT)
        strokeWidth = 0
        cardElevation = resources.displayMetrics.density * 3f
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                glass.setBounds(0, 0, width, height)
                glass.getOutline(outline)
            }
        }
        clipToOutline = true
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        glass.setRadius(radius)
        glass.setBounds(0, 0, w, h)
        invalidateOutline()
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (glass.setRadius(radius)) invalidateOutline()
        glass.state = drawableState
        glass.draw(canvas)
    }
}

/** Floating navigation surface with real-time GPU capture and a bounded CPU fallback. */
internal class LiquidGlassBottomNavigationView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.bottomNavigationStyle) : BottomNavigationView(context, attrs, defStyleAttr) {
    private val density = resources.displayMetrics.density
    private val glass = LiquidGlass.surface(this, radiusDp = FloatingNavigationGeometry.CORNER_RADIUS_DP.toFloat(),
        tintAlpha = .40f, liquidLens = true,
        minimumTintAlpha = FloatingNavigationGeometry.MIN_TINT_ALPHA)
    private var source: View? = null
    private var gpuBackdrop: GpuGlassBackdrop? = null
    private var cpuBackdrop: LiveGlassBackdropBinding? = null
    private var bottomInset = 0
    private var indicatorPosition = 0f
    private var indicatorAnimator: ValueAnimator? = null
    private var pressAnimator: ValueAnimator? = null
    private var pressProgress = 0f
    private val indicatorFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val indicatorRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private val indicatorHighlight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
    }

    init {
        setWillNotDraw(false)
        backgroundTintList = null
        background = glass
        elevation = density * FloatingNavigationGeometry.ELEVATION_DP
        translationZ = density * 3f
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = glass.getOutline(outline)
        }
        clipToOutline = true
        setItemActiveIndicatorEnabled(false)
        glass.setMaterial(readMaterial(context))
        indicatorRim.color = if (context.glassDark()) 0x66FFFFFF else 0x6680B5A3
        indicatorHighlight.color = if (context.glassDark()) 0x80FFFFFF.toInt() else 0xB3FFFFFF.toInt()
    }

    fun bindBackdrop(content: View) {
        releaseBackdrop()
        source = sceneSource(content)
        glass.setBackdropExpected(true)
        if (isAttachedToWindow) bindBackdropBackend()
    }

    fun setMaterial(value: GlassMaterialSettings) = glass.setMaterial(value)

    fun updateSystemBottomInset(inset: Int) {
        val normalized = inset.coerceAtLeast(0)
        if (bottomInset == normalized) return
        bottomInset = normalized
        val params = layoutParams as? FrameLayout.LayoutParams ?: return
        val desired = FloatingNavigationGeometry.bottomMarginPx(density, normalized)
        if (params.bottomMargin != desired) {
            params.bottomMargin = desired
            layoutParams = params
        }
    }

    fun refreshBackdrop() {
        gpuBackdrop?.requestRecord()
        cpuBackdrop?.updateVisibility()
    }

    private fun bindBackdropBackend() {
        val content = source ?: return
        releaseBackdrop()
        var fallbackPending: String? = null
        val gpu = LiquidGlass.gpuBackdrop(
            target = this,
            source = content,
            drawable = glass,
            excludeTarget = true,
            materialProvider = glass::currentMaterial,
            onFallback = { reason ->
                fallbackPending = reason
                if (gpuBackdrop != null) switchToCpuBackdrop()
            },
        )
        gpuBackdrop = gpu
        if (gpu == null || fallbackPending != null) switchToCpuBackdrop()
        else gpu.updateVisibility()
    }

    private fun switchToCpuBackdrop() {
        gpuBackdrop?.close()
        gpuBackdrop = null
        glass.setGpuBackdrop(null)
        if (cpuBackdrop == null) {
            source?.let { cpuBackdrop = LiquidGlass.liveBackdrop(this, it, glass, intervalMs = 800L) }
        }
        cpuBackdrop?.updateVisibility()
        invalidate()
    }

    private fun releaseBackdrop() {
        gpuBackdrop?.close()
        gpuBackdrop = null
        cpuBackdrop?.close()
        cpuBackdrop = null
        glass.setGpuBackdrop(null)
        glass.setBackdrop(null)
    }

    private fun sceneSource(content: View): View {
        var current: View? = content
        while (current != null) {
            if (current is GlassSceneOwner) return current
            current = current.parent as? View
        }
        return content
    }

    private fun readMaterial(context: Context): GlassMaterialSettings {
        val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        return GlassMaterialSettings.read { prefs.all[it] }
    }

    override fun setOnItemSelectedListener(listener: com.google.android.material.navigation.NavigationBarView.OnItemSelectedListener?) {
        if (listener == null) {
            super.setOnItemSelectedListener(null)
            return
        }
        super.setOnItemSelectedListener(com.google.android.material.navigation.NavigationBarView.OnItemSelectedListener { item ->
            val accepted = listener.onNavigationItemSelected(item)
            if (accepted) animateIndicatorTo(item.itemId)
            accepted
        })
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawIndicator(canvas)
    }

    private fun drawIndicator(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val items = indicatorItemViews()
        if (items.isEmpty()) return
        val position = indicatorPosition.coerceIn(0f, (items.size - 1).toFloat())
        val lower = position.toInt().coerceIn(0, items.size - 1)
        val upper = (lower + 1).coerceAtMost(items.size - 1)
        val lowerCenter = centerXInBar(items[lower])
        val upperCenter = centerXInBar(items[upper])
        val centerX = NavigationIndicatorMotion.centerX(lowerCenter, upperCenter, position - lower)
        val indicatorWidth = NavigationIndicatorMotion.indicatorWidthPx(items[lower].width, density)
        val indicatorHeight = dp(NavigationIndicatorMotion.HEIGHT_DP)
        val centerY = dp(22f)
        val bounds = RectF(centerX - indicatorWidth / 2f, centerY - indicatorHeight / 2f,
            centerX + indicatorWidth / 2f, centerY + indicatorHeight / 2f)
        val radius = dp(NavigationIndicatorMotion.CORNER_RADIUS_DP)
        val brand = ContextCompat.getColor(context, R.color.brand_primary)
        indicatorFill.shader = LinearGradient(bounds.left, bounds.top, bounds.left, bounds.bottom,
            GlassMaterial.alpha(GlassMaterial.mix(brand, Color.WHITE, .34f), if (context.glassDark()) .42f else .48f),
            GlassMaterial.alpha(GlassMaterial.mix(brand, Color.WHITE, .06f), if (context.glassDark()) .28f else .34f),
            Shader.TileMode.CLAMP)
        canvas.drawRoundRect(bounds, radius.toFloat(), radius.toFloat(), indicatorFill)
        indicatorFill.shader = null
        canvas.drawRoundRect(bounds, radius.toFloat(), radius.toFloat(), indicatorRim)
        val highlight = RectF(bounds.left + density, bounds.top + density,
            bounds.right - density, bounds.bottom - density)
        canvas.drawRoundRect(highlight, radius - density, radius - density, indicatorHighlight)
    }

    private fun indicatorItemViews(): List<View> {
        if (childCount == menu.size()) return (0 until childCount).map(::getChildAt)
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child is NavigationBarMenuView && child.childCount == menu.size()) {
                return (0 until child.childCount).map(child::getChildAt)
            }
            if (child is ViewGroup && child.childCount == menu.size()) {
                return (0 until child.childCount).map(child::getChildAt)
            }
        }
        return emptyList()
    }

    private fun centerXInBar(item: View): Float {
        var centerX = item.left + item.width / 2f
        var parent = item.parent
        while (parent is View && parent !== this) {
            centerX += parent.left
            parent = parent.parent
        }
        return centerX
    }

    private fun animateIndicatorTo(itemId: Int) {
        val target = itemIndex(itemId) ?: return
        if (!isLaidOut || indicatorItemViews().isEmpty()) {
            indicatorAnimator?.cancel()
            indicatorPosition = target.toFloat()
            invalidate()
            return
        }
        val start = indicatorPosition
        indicatorAnimator?.cancel()
        indicatorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = NavigationIndicatorMotion.DURATION_MS
            addUpdateListener { animation ->
                indicatorPosition = NavigationIndicatorMotion.interpolate(start, target.toFloat(),
                    animation.animatedValue as Float)
                invalidate()
            }
            start()
        }
    }

    private fun itemIndex(itemId: Int): Int? {
        for (index in 0 until menu.size()) if (menu.getItem(index).itemId == itemId) return index
        return null
    }

    private fun dp(value: Float) = (value * density + .5f).toInt()

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> animatePressTo(1f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animatePressTo(0f)
        }
        return super.dispatchTouchEvent(event)
    }

    private fun animatePressTo(target: Float) {
        pressAnimator?.cancel()
        pressAnimator = ValueAnimator.ofFloat(pressProgress, target).apply {
            duration = if (target > pressProgress) 100L else 180L
            addUpdateListener { animation ->
                pressProgress = animation.animatedValue as Float
                glass.setPressProgress(pressProgress)
            }
            start()
        }
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        indicatorAnimator?.cancel()
        itemIndex(selectedItemId)?.let { indicatorPosition = it.toFloat() }
        invalidateOutline()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); bindBackdropBackend() }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        gpuBackdrop?.updateVisibility()
        cpuBackdrop?.updateVisibility()
    }
    override fun onDetachedFromWindow() {
        pressAnimator?.cancel(); pressAnimator = null
        pressProgress = 0f; glass.setPressProgress(0f)
        releaseBackdrop(); super.onDetachedFromWindow()
    }
}

/** Factory shared by app pages and host-injected native controls. */
internal object LiquidGlass {
    private val drawables = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<LiquidGlassDrawable, Boolean>(),
    )

    internal fun register(drawable: LiquidGlassDrawable) = synchronized(drawables) { drawables.add(drawable) }

    internal fun refreshAll() {
        val values = synchronized(drawables) { drawables.toList() }
        values.forEach(LiquidGlassDrawable::refreshMaterial)
    }

    fun surface(view: View, radiusDp: Float = 20f, fill: Int? = null, tintAlpha: Float = GlassMaterial.SURFACE_TINT_ALPHA,
        border: Int? = null, liquidLens: Boolean = false, minimumTintAlpha: Float = 0f,
        washAlphaOverride: Float? = null, minimumHighlightAlpha: Float = 0f): LiquidGlassDrawable =
        drawable(view.context, radiusDp, fill, tintAlpha, border, liquidLens, minimumTintAlpha, washAlphaOverride,
            minimumHighlightAlpha)
            .also { it.owner = view }

    fun drawable(context: Context, radiusDp: Float = 20f, fill: Int? = null, tintAlpha: Float = GlassMaterial.SURFACE_TINT_ALPHA,
        border: Int? = null, liquidLens: Boolean = false, minimumTintAlpha: Float = 0f,
        washAlphaOverride: Float? = null, minimumHighlightAlpha: Float = 0f) = LiquidGlassDrawable(context.glassDark(), context.resources.displayMetrics.density,
        context.resources.displayMetrics.density * radiusDp,
        ColorStateList.valueOf(fill ?: if (context.glassDark()) 0xFF192A24.toInt() else 0xFFF8FFFC.toInt()),
        tintAlpha, border, liquidLens = liquidLens, minimumTintAlpha = minimumTintAlpha,
        washAlphaOverride = washAlphaOverride, minimumHighlightAlpha = minimumHighlightAlpha).also { register(it) }

    /** Dialog and Activity use different windows, so this snapshot cannot include its glass. */
    fun frozenBackdrop(target: View, source: View, drawable: LiquidGlassDrawable) {
        target.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            private val capture = Runnable {
                if (target.isAttachedToWindow) drawable.setBackdrop(GlassBackdrop.capture(source, target))
            }
            override fun onViewAttachedToWindow(v: View) { v.post(capture) }
            override fun onViewDetachedFromWindow(v: View) { v.removeCallbacks(capture); drawable.setBackdrop(null) }
        })
        if (target.isAttachedToWindow) target.post {
            if (target.isAttachedToWindow) drawable.setBackdrop(GlassBackdrop.capture(source, target))
        }
    }

    /** A separate-window surface tracks the host while attached and visible, with one frame in flight. */
    fun liveBackdrop(target: View, source: View, drawable: LiquidGlassDrawable,
        intervalMs: Long = 600L): LiveGlassBackdropBinding? {
        // Snapshot + software blur also provide the fallback on Android 28-30.
        return LiveGlassBackdropBinding(target, source, drawable, intervalMs)
    }

    /** Bind the local GPU backend; callers create the CPU binding only when this returns null or falls back. */
    fun gpuBackdrop(
        target: View,
        source: View,
        drawable: LiquidGlassDrawable,
        excludeTarget: Boolean = false,
        intervalMs: Long = 0L,
        onFallback: ((String) -> Unit)? = null,
        materialProvider: () -> GlassMaterialSettings = { ModulePrefs.glassMaterial },
        diagnosticTag: String? = null,
    ): GpuGlassBackdrop? {
        @Suppress("UNUSED_VARIABLE")
        val ignoredIntervalMs = intervalMs
        if (android.os.Build.VERSION.SDK_INT < 33) return null
        return try {
            GpuGlassBackdrop(
                target = target,
                source = source,
                radiusPx = drawable.gpuRadiusPx(),
                density = target.resources.displayMetrics.density,
                excludeTarget = excludeTarget,
                materialProvider = materialProvider,
                onFallback = onFallback,
                diagnosticTag = diagnosticTag,
            ).also {
                drawable.setGpuBackdrop(it)
                it.attach()
            }
        } catch (error: OutOfMemoryError) {
            onFallback?.invoke("oom")
            null
        } catch (error: Throwable) {
            onFallback?.invoke("effect-error")
            null
        }
    }

    /** Use the Activity image for injected windows; a scene owner already supplies its own sample. */
    fun bindActivityBackdrop(target: View, drawable: LiquidGlassDrawable) {
        var view: View? = target
        while (view != null) {
            if (view is GlassSceneOwner) return
            view = view.parent as? View
        }
        var context = target.context
        while (context is ContextWrapper) {
            if (context is Activity) {
                val source = context.window.decorView
                var parent: View? = target
                while (parent != null) {
                    if (parent === source) return
                    parent = parent.parent as? View
                }
                frozenBackdrop(target, source, drawable)
                return
            }
            val next = context.baseContext
            if (next === context) return
            context = next
        }
    }
}
