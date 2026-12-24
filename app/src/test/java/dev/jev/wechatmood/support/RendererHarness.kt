@file:Suppress("UNUSED_PARAMETER")

package dev.jev.wechatmood.support

import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.EmotionIndicator
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.core.RuntimeSettings
import dev.jev.wechatmood.glass.GlassMaterial
import dev.jev.wechatmood.hook.AnalysisCardMotion
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.lang.reflect.InvocationTargetException
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Runs the compiled production View with recording Android boundaries. Only framework types,
 * the settings reader and native span formatting are replaced; render/draw/capture/animation
 * control flow is the application's bytecode. This is not an Android font or GPU emulator.
 */
class RendererHarness(dark: Boolean = true, fontScale: Float = 1f,
    layoutWidth: Int = 300) : AutoCloseable {
    val context = RenderContext().apply {
        resources.configuration.uiMode = if (dark) 0x20 else 0x10
        resources.configuration.fontScale = fontScale
    }
    private val loader = RendererLoader(requireNotNull(javaClass.classLoader))
    private val type = loader.loadClass(VIEW)
    val view: RenderTextView
    private val presentation = AnalysisCardMotion.Presentation()

    init {
        RenderClock.reset()
        RenderText.widths.clear()
        RenderSettings.current = null
        RenderLog.errors.clear()
        view = type.getConstructor(RenderContext::class.java).newInstance(context) as RenderTextView
        view.layoutParams = RenderLayoutParams(layoutWidth)
    }

    fun show(content: AnalysisCardMotion.Content, cached: Boolean = false): AnalysisCardMotion.Change {
        val change = presentation.bind(content, cached)
        type.getMethod("render", AnalysisCardMotion.Content::class.java, AnalysisCardMotion.Change::class.java)
            .invokeChecked(view, content, change)
        measure()
        return change
    }

    fun measure(width: Int = 300) {
        view.onMeasure(width, 0)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    fun attach() { view.attached = true; view.onAttachedToWindow() }
    fun detach() { view.onDetachedFromWindow(); view.attached = false }
    fun palette(value: CardPalette = CardPalette.DARK) {
        type.getMethod("updatePalette", CardPalette::class.java).invokeChecked(view, value)
    }
    fun material(value: GlassMaterialSettings, palette: CardPalette = CardPalette.DARK) {
        RenderSettings.current = RuntimeSettings(1, false, "render-test", cardPalette = palette, glassMaterial = value)
        view.invalidate()
    }
    fun configuration(dark: Boolean) {
        context.resources.configuration.uiMode = if (dark) 0x20 else 0x10
        view.onConfigurationChanged(context.resources.configuration)
    }
    fun refresh() { type.getMethod("refreshBackdrop").invokeChecked(view) }
    fun finish() { type.getMethod("finishAnimations").invokeChecked(view) }
    fun close(after: () -> Unit) { type.getMethod("close", Function0::class.java).invokeChecked(view, after) }
    fun draw() = RenderCanvas().also(view::draw)
    fun backdrop(image: RenderBitmap, area: RenderRect) {
        val snapshot = type.declaredClasses.single { it.simpleName == "Snapshot" }
        val constructor = snapshot.declaredConstructors.single()
        constructor.isAccessible = true
        val frame = constructor.newInstance(image, area, null, null, 0, 0)
        type.getDeclaredField("snapshot").apply { isAccessible = true }.set(view, frame)
    }
    fun captureFrame(frame: Long) {
        RenderChoreographer.shared.frame(frame)
        view.rootView.viewTreeObserver.preDraw()
    }
    override fun close() {
        if (view.attached) detach()
        RenderClock.reset()
        RenderSettings.current = null
    }

    companion object { private const val VIEW = "dev.jev.wechatmood.hook.FrostedAnalysisView" }
}

private fun java.lang.reflect.Method.invokeChecked(receiver: Any, vararg args: Any?) {
    try { invoke(receiver, *args) } catch (error: InvocationTargetException) { throw error.targetException }
}

private class RendererLoader(parent: ClassLoader) : ClassLoader(parent) {
    private val remappedRoots = listOf(
        "dev.jev.wechatmood.hook.FrostedAnalysisView",
        "dev.jev.wechatmood.glass.GlassShape",
        "dev.jev.wechatmood.glass.GlassEdges",
    )
    private val replacements = mapOf(
        "android/content/Context" to RenderContext::class.java,
        "android/content/res/Resources" to RenderResources::class.java,
        "android/content/res/Configuration" to RenderConfiguration::class.java,
        "android/util/DisplayMetrics" to RenderMetrics::class.java,
        "android/view/View" to RenderView::class.java,
        "android/view/ViewParent" to RenderView::class.java,
        "android/view/ViewGroup" to RenderViewGroup::class.java,
        "android/widget/TextView" to RenderTextView::class.java,
        "android/view/ViewGroup\$LayoutParams" to RenderLayoutParams::class.java,
        "android/view/ViewGroup\$MarginLayoutParams" to RenderLayoutParams::class.java,
        "android/view/ViewPropertyAnimator" to RenderViewAnimator::class.java,
        "android/view/ViewTreeObserver" to RenderObserver::class.java,
        "android/view/ViewTreeObserver\$OnPreDrawListener" to RenderObserver.Listener::class.java,
        "android/view/Choreographer" to RenderChoreographer::class.java,
        "android/view/Choreographer\$FrameCallback" to RenderChoreographer.FrameCallback::class.java,
        "android/animation/Animator" to RenderAnimator::class.java,
        "android/animation/Animator\$AnimatorListener" to RenderAnimator.Listener::class.java,
        "android/animation/AnimatorListenerAdapter" to RenderAnimatorAdapter::class.java,
        "android/animation/ValueAnimator" to RenderValueAnimator::class.java,
        "android/animation/ValueAnimator\$AnimatorUpdateListener" to RenderValueAnimator.UpdateListener::class.java,
        "android/animation/TimeInterpolator" to RenderInterpolator::class.java,
        "android/view/animation/DecelerateInterpolator" to RenderDecelerate::class.java,
        "android/graphics/Paint" to RenderPaint::class.java,
        "android/graphics/Paint\$Style" to RenderPaint.Style::class.java,
        "android/graphics/RectF" to RenderRect::class.java,
        "android/graphics/Path" to RenderPath::class.java,
        "android/graphics/Path\$Direction" to RenderPath.Direction::class.java,
        "android/graphics/Matrix" to RenderMatrix::class.java,
        "android/graphics/Shader" to RenderShader::class.java,
        "android/graphics/Shader\$TileMode" to RenderShader.TileMode::class.java,
        "android/graphics/LinearGradient" to RenderGradient::class.java,
        "android/graphics/Color" to RenderColor::class.java,
        "android/graphics/Canvas" to RenderCanvas::class.java,
        "android/graphics/Bitmap" to RenderBitmap::class.java,
        "android/graphics/BitmapShader" to RenderBitmapShader::class.java,
        "dev/jev/wechatmood/glass/GlassLensShader" to RenderGlassLens::class.java,
        "dev/jev/wechatmood/hook/AnalysisCardBackdropCapture" to RenderBackdropCapture::class.java,
        "android/graphics/Bitmap\$Config" to RenderBitmap.Config::class.java,
        "android/text/Spanned" to RenderSpanned::class.java,
        "dev/jev/wechatmood/hook/AnalysisCardText" to RenderText::class.java,
        "dev/jev/wechatmood/hook/EmotionRingSpan" to RenderRing::class.java,
        "dev/jev/wechatmood/hook/AnalysisCardLabelSpan" to RenderLabel::class.java,
        "dev/jev/wechatmood/core/ModulePrefs" to RenderSettings::class.java,
        "dev/jev/wechatmood/core/MoodLog" to RenderLog::class.java,
    ).mapValues { it.value.name.replace('.', '/') }

    override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
        if (remappedRoots.none { name == it || name.startsWith("$it\$") }) return super.loadClass(name, resolve)
        val result = findLoadedClass(name) ?: run {
            val bytes = requireNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class")).use { it.readBytes() }
            val writer = ClassWriter(0)
            ClassReader(bytes).accept(ClassRemapper(writer, object : Remapper() {
                override fun map(internalName: String) = replacements[internalName] ?: internalName
            }), 0)
            val remapped = writer.toByteArray()
            defineClass(name, remapped, 0, remapped.size)
        }
        if (resolve) resolveClass(result)
        result
    }
}

class RenderConfiguration { @JvmField var uiMode = 0x20; @JvmField var fontScale = 1f }
class RenderMetrics { @JvmField var density = 1f }
class RenderResources { val configuration = RenderConfiguration(); val displayMetrics = RenderMetrics() }
class RenderContext { val resources = RenderResources() }
class RenderLayoutParams(@JvmField var width: Int = 300) {
    @JvmField var leftMargin: Int = 0
    @JvmField var rightMargin: Int = 0
}

open class RenderView(val context: RenderContext) {
    val resources get() = context.resources
    var width = 300; var height = 100
    var measuredWidth = 300; var measuredHeight = 100
    var attached = false
    val isAttachedToWindow get() = attached
    val isShown get() = true
    var alpha = 1f; var scaleX = 1f; var scaleY = 1f; var translationY = 0f
    var contentDescription: CharSequence = ""
    var layoutParams: RenderLayoutParams? = RenderLayoutParams()
    var parentView: RenderView? = null
    val parent: RenderView? get() = parentView
    var paddingLeft = 12; var paddingRight = 12
    var invalidations = 0; var layouts = 0; var attachments = 0
    var root: RenderView? = null
    val rootView get() = root ?: this
    val viewTreeObserver = RenderObserver()
    val animation = RenderViewAnimator(this)
    var failDraw = false
    var draws = 0
    fun animate() = animation
    fun invalidate() { invalidations++ }
    fun requestLayout() { layouts++ }
    fun setMeasuredDimension(w: Int, h: Int) { measuredWidth = w; measuredHeight = h }
    fun layout(l: Int, t: Int, r: Int, b: Int) {
        val oldW = width; val oldH = height
        width = r - l; height = b - t
        if (oldW != width || oldH != height) onSizeChanged(width, height, oldW, oldH)
        onLayout(true, l, t, r, b)
    }
    open fun onAttachedToWindow() { attachments++ }
    open fun onDetachedFromWindow() {}
    open fun onConfigurationChanged(config: RenderConfiguration) {}
    open fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {}
    open fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {}
    open fun onMeasure(w: Int, h: Int) { setMeasuredDimension(w, h) }
    open fun onDraw(canvas: RenderCanvas) {}
    open fun draw(canvas: RenderCanvas) {
        draws++
        if (failDraw) error("snapshot unavailable")
        onDraw(canvas)
    }
}

open class RenderViewGroup(context: RenderContext) : RenderView(context)

open class RenderTextView(context: RenderContext) : RenderView(context) {
    var text: CharSequence = ""
    var inkColor = 0
    fun setTextColor(value: Int) { inkColor = value }
    override fun onMeasure(w: Int, h: Int) {
        // Deliberately simple font-metrics double; the production View owns height reservation.
        val em = 14f * resources.configuration.fontScale
        val columns = ((w - paddingLeft - paddingRight) / em).toInt().coerceAtLeast(1)
        val rows = text.lines().sumOf { ceil(it.length.toDouble() / columns).toInt().coerceAtLeast(1) }
        setMeasuredDimension(w, ceil(rows * (em * 1.25f + 3f) + 24f).toInt())
    }
    override fun onDraw(canvas: RenderCanvas) { canvas.events += RenderCanvas.Text(text.toString(), canvas.layerAlpha) }
}

class RenderObserver {
    fun interface Listener { fun onPreDraw(): Boolean }
    val listeners = linkedSetOf<Listener>()
    val isAlive get() = true
    fun addOnPreDrawListener(value: Listener) { listeners += value }
    fun removeOnPreDrawListener(value: Listener) { listeners -= value }
    fun preDraw() { listeners.toList().forEach { it.onPreDraw() } }
}

class RenderChoreographer {
    fun interface FrameCallback { fun doFrame(frameTimeNanos: Long) }
    val callbacks = linkedSetOf<FrameCallback>()
    fun postFrameCallback(value: FrameCallback) { callbacks += value }
    fun removeFrameCallback(value: FrameCallback) { callbacks -= value }
    fun frame(time: Long) { val work = callbacks.toList(); callbacks.clear(); work.forEach { it.doFrame(time) } }
    companion object {
        val shared = RenderChoreographer()
        @JvmStatic fun getInstance() = shared
    }
}

fun interface RenderInterpolator { fun getInterpolation(value: Float): Float }
class RenderDecelerate : RenderInterpolator { override fun getInterpolation(value: Float) = 1f - (1f - value) * (1f - value) }
interface RenderAnimation { fun advance(fraction: Float) }
object RenderClock {
    val active = linkedSetOf<RenderAnimation>()
    fun advance(fraction: Float) { active.toList().forEach { it.advance(fraction) } }
    fun finish() { repeat(10) { if (active.isEmpty()) return; advance(1f) }; check(active.isEmpty()) }
    fun reset() { active.clear(); RenderChoreographer.shared.callbacks.clear() }
}
open class RenderAnimator { fun interface Listener { fun onAnimationEnd(animation: RenderAnimator) } }
open class RenderAnimatorAdapter : RenderAnimator.Listener { override fun onAnimationEnd(animation: RenderAnimator) {} }
class RenderValueAnimator(private val values: FloatArray) : RenderAnimator(), RenderAnimation {
    fun interface UpdateListener { fun onAnimationUpdate(animation: RenderValueAnimator) }
    private val updates = mutableListOf<UpdateListener>()
    private val listeners = mutableListOf<Listener>()
    private var curve: RenderInterpolator = RenderInterpolator { it }
    val animatedValue: Any get() = current
    private var current = values.first()
    fun setDuration(value: Long) = this
    fun setInterpolator(value: RenderInterpolator) { curve = value }
    fun addUpdateListener(value: UpdateListener) { updates += value }
    fun addListener(value: Listener) { listeners += value }
    fun removeAllListeners() { listeners.clear() }
    fun cancel() { RenderClock.active -= this }
    fun start() { RenderClock.active += this }
    override fun advance(fraction: Float) {
        current = values.first() + (values.last() - values.first()) * curve.getInterpolation(fraction)
        updates.toList().forEach { it.onAnimationUpdate(this) }
        if (fraction == 1f) { RenderClock.active -= this; listeners.toList().forEach { it.onAnimationEnd(this) } }
    }
    companion object {
        @JvmStatic fun ofFloat(vararg values: Float) = RenderValueAnimator(values)
        @JvmStatic fun areAnimatorsEnabled() = true
    }
}
class RenderViewAnimator(private val view: RenderView) : RenderAnimation {
    private val targets = linkedMapOf<String, Float>()
    private var starts = emptyMap<String, Float>()
    private var after: Runnable? = null
    private var curve: RenderInterpolator = RenderInterpolator { it }
    var startsCount = 0
    fun alpha(value: Float) = apply { targets["alpha"] = value }
    fun scaleX(value: Float) = apply { targets["scaleX"] = value }
    fun scaleY(value: Float) = apply { targets["scaleY"] = value }
    fun translationY(value: Float) = apply { targets["translationY"] = value }
    fun setDuration(value: Long) = this
    fun setInterpolator(value: RenderInterpolator) = apply { curve = value }
    fun withEndAction(value: Runnable?) = apply { after = value }
    fun cancel() { RenderClock.active -= this; targets.clear() }
    private fun get(name: String) = when (name) { "alpha" -> view.alpha; "scaleX" -> view.scaleX; "scaleY" -> view.scaleY; else -> view.translationY }
    fun start() { startsCount++; starts = targets.mapValues { get(it.key) }; RenderClock.active += this }
    override fun advance(fraction: Float) {
        for ((key, target) in targets) {
            val start = starts.getValue(key)
            val value = start + (target - start) * curve.getInterpolation(fraction)
            when (key) { "alpha" -> view.alpha = value; "scaleX" -> view.scaleX = value; "scaleY" -> view.scaleY = value; else -> view.translationY = value }
        }
        if (fraction == 1f) { RenderClock.active -= this; targets.clear(); val action = after; after = null; action?.run() }
    }
}

data class RenderRect(@JvmField var left: Float = 0f, @JvmField var top: Float = 0f,
    @JvmField var right: Float = 0f, @JvmField var bottom: Float = 0f) {
    fun set(l: Float, t: Float, r: Float, b: Float) { left = l; top = t; right = r; bottom = b }
    fun set(value: RenderRect) = set(value.left, value.top, value.right, value.bottom)
    fun inset(x: Float, y: Float) { left += x; right -= x; top += y; bottom -= y }
    fun width() = right - left
    fun height() = bottom - top
}
class RenderPath {
    enum class Direction { CW }
    var bounds = RenderRect()
    var radius = 0f
    private var currentX = 0f
    private var currentY = 0f
    private var hasPoint = false
    private var minX = Float.POSITIVE_INFINITY
    private var minY = Float.POSITIVE_INFINITY
    private var maxX = Float.NEGATIVE_INFINITY
    private var maxY = Float.NEGATIVE_INFINITY
    private var hasCorner = false
    fun reset() = rewind()
    fun rewind() {
        radius = 0f; currentX = 0f; currentY = 0f; hasPoint = false; hasCorner = false
        minX = Float.POSITIVE_INFINITY; minY = Float.POSITIVE_INFINITY
        maxX = Float.NEGATIVE_INFINITY; maxY = Float.NEGATIVE_INFINITY
    }
    private fun point(x: Float, y: Float) {
        minX = minOf(minX, x); minY = minOf(minY, y); maxX = maxOf(maxX, x); maxY = maxOf(maxY, y)
    }
    fun moveTo(x: Float, y: Float) { currentX = x; currentY = y; hasPoint = true; point(x, y) }
    fun lineTo(x: Float, y: Float) { currentX = x; currentY = y; hasPoint = true; point(x, y) }
    fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
        if (!hasCorner && y1 == currentY && x1 > currentX && GlassMaterial.SHOULDER > 0f) {
            radius = ((x1 - currentX) / GlassMaterial.SHOULDER).roundToInt().toFloat()
            hasCorner = true
        }
        point(x1, y1); point(x2, y2); point(x3, y3)
        currentX = x3; currentY = y3; hasPoint = true
    }
    fun close() { if (minX.isFinite()) bounds.set(minX, minY, maxX, maxY) }
    fun addRoundRect(rect: RenderRect, x: Float, y: Float, direction: Direction) { bounds = rect.copy(); radius = x }
}
class RenderMatrix {
    var sx = 1f; var sy = 1f; var tx = 0f; var ty = 0f
    fun setScale(x: Float, y: Float) { sx = x; sy = y; tx = 0f; ty = 0f }
    fun postTranslate(x: Float, y: Float): Boolean { tx += x; ty += y; return true }
}
open class RenderShader { enum class TileMode { CLAMP } }
class RenderBitmapShader(val image: RenderBitmap, x: RenderShader.TileMode, y: RenderShader.TileMode) : RenderShader() {
    var matrix: RenderMatrix? = null
    fun setLocalMatrix(value: RenderMatrix) { matrix = value }
}
class RenderGlassLens {
    fun draw(canvas: RenderCanvas, bounds: RenderRect, paint: RenderPaint, texture: RenderShader,
        source: RenderBitmap, sourceArea: RenderRect, radius: Float, density: Float,
        material: GlassMaterialSettings = GlassMaterialSettings.DEFAULT, pressProgress: Float = 0f) = false
    fun release() {}
}
class RenderBackdropCapture(root: RenderView, card: RenderView) {
    fun updateVisibility() {}
    fun refresh() {}
    fun stopForTrim() {}
    fun drawGpu(canvas: RenderCanvas): Boolean = false
    fun isGpuMode(): Boolean = false
    fun close() {}
}
class RenderGradient(val x0: Float, val y0: Float, val x1: Float, val y1: Float,
    val top: Int, val bottom: Int, val tileMode: RenderShader.TileMode) : RenderShader() {
    constructor(x0: Float, y0: Float, x1: Float, y1: Float, colors: IntArray, positions: FloatArray?, tileMode: RenderShader.TileMode) :
        this(x0, y0, x1, y1, colors.first(), colors.last(), tileMode)
}
object RenderColor { const val TRANSPARENT = 0 }
class RenderPaint(flags: Int) {
    enum class Style { FILL, STROKE }
    var style = Style.FILL
    var strokeWidth = 0f
    var alpha = 255
    var color = 0
        set(value) { field = value; alpha = value ushr 24 }
    private var shader: RenderShader? = null
    fun setShader(value: RenderShader?): RenderShader? { shader = value; return value }
    fun snapshot() = Ink(color, alpha, style, strokeWidth, shader)
    data class Ink(val color: Int, val alpha: Int, val style: Style, val stroke: Float, val shader: RenderShader?)
}
class RenderBitmap(val width: Int, val height: Int) {
    enum class Config { ARGB_8888 }
    var isRecycled = false
    val pixels = IntArray(width * height)
    fun eraseColor(color: Int) { pixels.fill(color) }
    fun recycle() { isRecycled = true }
    fun getPixels(target: IntArray, offset: Int, stride: Int, x: Int, y: Int, w: Int, h: Int) {
        for (row in 0 until h) pixels.copyInto(target, offset + row * stride, (y + row) * width + x, (y + row) * width + x + w)
    }
    fun setPixels(source: IntArray, offset: Int, stride: Int, x: Int, y: Int, w: Int, h: Int) {
        for (row in 0 until h) source.copyInto(pixels, (y + row) * width + x, offset + row * stride, offset + row * stride + w)
    }
    companion object { @JvmStatic fun createBitmap(w: Int, h: Int, config: Config) = RenderBitmap(w, h) }
}
class RenderCanvas(private val bitmap: RenderBitmap? = null) {
    sealed interface Event
    data class Clip(val bounds: RenderRect, val radius: Float) : Event
    data class Fill(val bounds: RenderRect, val ink: RenderPaint.Ink) : Event
    data class Border(val bounds: RenderRect, val radius: Float, val ink: RenderPaint.Ink) : Event
    data class Edge(val ink: RenderPaint.Ink) : Event
    data class Image(val image: RenderBitmap, val sx: Float, val sy: Float, val tx: Float, val ty: Float) : Event
    data class Text(val text: String, val alpha: Int) : Event
    val events = mutableListOf<Event>()
    val isHardwareAccelerated = false
    var layerAlpha = 255
    fun save() = 1
    fun restoreToCount(value: Int) { layerAlpha = 255 }
    fun saveLayerAlpha(l: Float, t: Float, r: Float, b: Float, alpha: Int): Int { layerAlpha = alpha; return 1 }
    fun scale(x: Float, y: Float) {}
    fun clipPath(path: RenderPath): Boolean { events += Clip(path.bounds.copy(), path.radius); return true }
    fun drawPath(path: RenderPath, paint: RenderPaint) { events += Edge(paint.snapshot()) }
    fun drawRect(rect: RenderRect, paint: RenderPaint) { events += Fill(rect.copy(), paint.snapshot()) }
    fun drawRoundRect(rect: RenderRect, x: Float, y: Float, paint: RenderPaint) { events += Border(rect.copy(), x, paint.snapshot()) }
    fun drawBitmap(image: RenderBitmap, matrix: RenderMatrix, paint: RenderPaint) { events += Image(image, matrix.sx, matrix.sy, matrix.tx, matrix.ty) }
}

interface RenderSpanned : CharSequence { fun <T> getSpans(start: Int, end: Int, type: Class<T>): Array<T> }
class RenderString(private val value: String, val spans: List<Any>) : RenderSpanned, CharSequence by value {
    override fun toString() = value
    @Suppress("UNCHECKED_CAST")
    override fun <T> getSpans(start: Int, end: Int, type: Class<T>): Array<T> {
        val matching = spans.filter(type::isInstance)
        val result = java.lang.reflect.Array.newInstance(type, matching.size) as Array<T>
        matching.forEachIndexed { i, span -> result[i] = requireNotNull(type.cast(span)) }
        return result
    }
}
class RenderRing(var emotion: EmotionIndicator) { fun update(value: EmotionIndicator) { emotion = value } }
class RenderLabel(var dark: Boolean)
object RenderText {
    val widths = mutableListOf<Int>()
    fun resolveAvailableWidth(layoutWidth: Int?, measuredWidth: Int, viewWidth: Int,
        parentWidth: Int, paddingLeft: Int, paddingRight: Int,
        parentPaddingLeft: Int, parentPaddingRight: Int,
        marginLeft: Int, marginRight: Int, fallbackWidth: Int): Int {
        val outer = when {
            measuredWidth > 0 -> measuredWidth
            viewWidth > 0 -> viewWidth
            layoutWidth != null && layoutWidth > 0 -> layoutWidth
            parentWidth > 0 -> parentWidth - parentPaddingLeft - parentPaddingRight - marginLeft - marginRight
            else -> fallbackWidth
        }
        return (outer - paddingLeft - paddingRight).coerceAtLeast(1)
    }
    fun format(content: AnalysisCardMotion.Content, density: Float, width: Int, dark: Boolean): CharSequence = RenderString(
        content.lines.joinToString("\n") { if (it.emotion) content.emotions.joinToString(" ") { e -> e.label } else it.text },
        content.emotions.map(::RenderRing) + content.lines.filter { it.label != null }.map { RenderLabel(dark) }).also {
        widths += width
    }
}
object RenderSettings {
    var current: RuntimeSettings? = null
    val glassMaterial get() = current?.glassMaterial ?: GlassMaterialSettings.DEFAULT
    fun analysisSettings() = current
}
object RenderLog { val errors = mutableListOf<String>(); fun e(message: String, error: Throwable) { errors += message } }
