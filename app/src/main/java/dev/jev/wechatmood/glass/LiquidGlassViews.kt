package dev.jev.wechatmood.glass

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputLayout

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

/** Real bounded backdrop capture on attach/layout and after scrolling settles, never per draw. */
internal class LiquidGlassBottomNavigationView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.bottomNavigationStyle) : BottomNavigationView(context, attrs, defStyleAttr) {
    private val glass = LiquidGlass.surface(this, radiusDp = 28f, tintAlpha = GlassMaterial.SURFACE_TINT_ALPHA)
    private var source: View? = null
    private var observer: ViewTreeObserver? = null
    private val capture = Runnable {
        if (isAttachedToWindow && isShown) source?.let { glass.setBackdrop(GlassBackdrop.capture(it, this)) }
    }
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener { refreshBackdrop() }
    private val layoutListener = OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        if (l != ol || t != ot || r != or || b != ob) refreshBackdrop()
    }
    private val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener { refreshBackdrop() }

    init {
        backgroundTintList = null
        background = glass
        elevation = resources.displayMetrics.density * 8f
        clipToOutline = true
    }
    fun bindBackdrop(content: View) {
        unlisten()
        source = content
        if (isAttachedToWindow) listen()
    }
    fun refreshBackdrop() {
        removeCallbacks(capture)
        if (isAttachedToWindow && isShown) postDelayed(capture, GlassMaterial.SETTLE_MS)
    }
    private fun listen() {
        val content = source ?: return
        observer = content.viewTreeObserver.also {
            it.addOnScrollChangedListener(scrollListener)
            it.addOnGlobalLayoutListener(globalLayoutListener)
        }
        addOnLayoutChangeListener(layoutListener)
        refreshBackdrop()
    }
    private fun unlisten() {
        removeCallbacks(capture)
        observer?.takeIf { it.isAlive }?.let {
            it.removeOnScrollChangedListener(scrollListener)
            it.removeOnGlobalLayoutListener(globalLayoutListener)
        }
        observer = null
        removeOnLayoutChangeListener(layoutListener)
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); listen() }
    override fun onDetachedFromWindow() { unlisten(); glass.setBackdrop(null); super.onDetachedFromWindow() }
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
        border: Int? = null, liquidLens: Boolean = false): LiquidGlassDrawable =
        drawable(view.context, radiusDp, fill, tintAlpha, border, liquidLens).also { it.owner = view }

    fun drawable(context: Context, radiusDp: Float = 20f, fill: Int? = null, tintAlpha: Float = GlassMaterial.SURFACE_TINT_ALPHA,
        border: Int? = null, liquidLens: Boolean = false) = LiquidGlassDrawable(context.glassDark(), context.resources.displayMetrics.density,
        context.resources.displayMetrics.density * radiusDp,
        ColorStateList.valueOf(fill ?: if (context.glassDark()) 0xFF192A24.toInt() else 0xFFF8FFFC.toInt()),
        tintAlpha, border, liquidLens = liquidLens).also { register(it) }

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
        intervalMs: Long = 300L): LiveGlassBackdropBinding? {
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
    ): GpuGlassBackdrop? {
        @Suppress("UNUSED_VARIABLE")
        val ignoredIntervalMs = intervalMs
        if (android.os.Build.VERSION.SDK_INT < 31) return null
        return try {
            GpuGlassBackdrop(
                target = target,
                source = source,
                radiusPx = drawable.gpuRadiusPx(),
                density = target.resources.displayMetrics.density,
                excludeTarget = excludeTarget,
                onFallback = onFallback,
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
