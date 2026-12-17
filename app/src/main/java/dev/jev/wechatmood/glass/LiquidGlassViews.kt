package dev.jev.wechatmood.glass

import android.content.Context
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.util.AttributeSet
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.card.MaterialCardView

internal interface GlassSceneOwner { val glassScene: GlassScene }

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
        val surface = LiquidGlass.surface(this, radiusDp = 18f, tintAlpha = .75f)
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
        tintAlpha = if (context.glassDark()) .84f else .72f)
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
    private val glass = LiquidGlass.surface(this, radiusDp = 28f, tintAlpha = if (context.glassDark()) .85f else .76f)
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
    fun surface(view: View, radiusDp: Float = 20f, fill: Int? = null, tintAlpha: Float = .86f,
        border: Int? = null): LiquidGlassDrawable = drawable(view.context, radiusDp, fill, tintAlpha, border).also { it.owner = view }

    fun drawable(context: Context, radiusDp: Float = 20f, fill: Int? = null, tintAlpha: Float = .86f,
        border: Int? = null) = LiquidGlassDrawable(context.glassDark(), context.resources.displayMetrics.density,
        context.resources.displayMetrics.density * radiusDp,
        ColorStateList.valueOf(fill ?: if (context.glassDark()) 0xFF192A24.toInt() else 0xFFF8FFFC.toInt()),
        tintAlpha, border)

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
}
