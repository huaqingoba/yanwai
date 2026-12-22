@file:Suppress("UNUSED_PARAMETER")

package dev.jev.wechatmood.support

import dev.jev.wechatmood.report.ReportPhase
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.lang.reflect.InvocationTargetException
import kotlin.math.ceil

/** Runs the real heading constructor, measurement, status updates and drawing without Android.
 * Framework doubles record padding and use deterministic font metrics; device glyphs are not emulated. */
class ReportHeadingHarness(density: Float = 1f, fontScale: Float = 1f) {
    val context = HeadingContext(density, fontScale)
    private val loader = object : ClassLoader(ReportHeadingHarness::class.java.classLoader) {
        private val replacements = mapOf(
            "android/content/Context" to HeadingContext::class.java,
            "android/content/res/Resources" to HeadingResources::class.java,
            "android/util/DisplayMetrics" to HeadingMetrics::class.java,
            "android/util/TypedValue" to HeadingUnits::class.java,
            "android/view/View" to HeadingView::class.java,
            "android/view/View\$MeasureSpec" to HeadingMeasureSpec::class.java,
            "android/view/View\$OnLongClickListener" to HeadingLongClick::class.java,
            "android/view/ViewGroup\$LayoutParams" to HeadingLayoutParams::class.java,
            "android/widget/LinearLayout" to HeadingRow::class.java,
            "android/widget/LinearLayout\$LayoutParams" to HeadingRowParams::class.java,
            "android/widget/TextView" to HeadingTextView::class.java,
            "android/graphics/Paint" to HeadingPaint::class.java,
            "android/graphics/Paint\$Align" to HeadingPaint.Align::class.java,
            "android/graphics/Paint\$FontMetrics" to HeadingPaint.FontMetrics::class.java,
            "android/graphics/Canvas" to HeadingCanvas::class.java,
            "android/text/TextPaint" to HeadingTextPaint::class.java,
            "android/text/Layout" to HeadingTextLayout::class.java,
            "dev/jev/wechatmood/hook/ReplyTheme" to HeadingTheme::class.java,
        ).mapValues { it.value.name.replace('.', '/') }

        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            if (!name.startsWith("dev.jev.wechatmood.hook.ReplyReportHeading")) return super.loadClass(name, resolve)
            val type = findLoadedClass(name) ?: run {
                val original = requireNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class")).use { it.readBytes() }
                val writer = ClassWriter(0)
                ClassReader(original).accept(ClassRemapper(writer, object : Remapper() {
                    override fun map(internalName: String) = replacements[internalName] ?: internalName
                }), 0)
                val bytes = writer.toByteArray()
                defineClass(name, bytes, 0, bytes.size)
            }
            if (resolve) resolveClass(type)
            type
        }
    }
    private val type = loader.loadClass("dev.jev.wechatmood.hook.ReplyReportHeading")
    val view = type.declaredConstructors.single().newInstance(context, HeadingTheme(context), {}, {}, {}, {}, {}, {}, {}) as HeadingRow
    val actions get() = view.children.drop(1).map { it as HeadingTextView }
    val report get() = actions[2]

    fun measure(widthDp: Int) {
        view.onMeasure(HeadingMeasureSpec.makeMeasureSpec((widthDp * context.resources.displayMetrics.density).toInt(), 0x40000000), 0)
    }

    fun status(generating: Boolean, unread: Boolean, busy: Boolean = false) {
        try {
            type.getMethod("showStatus", String::class.java, Boolean::class.javaPrimitiveType, String::class.java,
                Boolean::class.javaPrimitiveType).invoke(view, if (generating) ReportPhase.ACTIVE.name else null, unread, "进度详情", busy)
        } catch (error: InvocationTargetException) { throw error.targetException }
    }

    fun draw() = HeadingCanvas().also { view.dispatchDraw(it) }
}

class HeadingMetrics(density: Float, fontScale: Float) {
    @JvmField val density = density
    @JvmField val scaledDensity = density * fontScale
}
class HeadingResources(density: Float, fontScale: Float) { val displayMetrics = HeadingMetrics(density, fontScale) }
class HeadingContext(density: Float, fontScale: Float) { val resources = HeadingResources(density, fontScale) }
class HeadingUnits {
    companion object { @JvmStatic fun applyDimension(unit: Int, value: Float, metrics: HeadingMetrics) = value * metrics.scaledDensity }
}
class HeadingMeasureSpec {
    companion object {
        @JvmStatic fun getMode(value: Int) = value and -0x40000000
        @JvmStatic fun getSize(value: Int) = value and 0x3fffffff
        @JvmStatic fun makeMeasureSpec(size: Int, mode: Int) = size or mode
    }
}
fun interface HeadingLongClick { fun onLongClick(view: HeadingView): Boolean }
open class HeadingLayoutParams(@JvmField var width: Int, @JvmField var height: Int)
class HeadingRowParams @JvmOverloads constructor(width: Int, height: Int, @JvmField var weight: Float = 0f) : HeadingLayoutParams(width, height) {
    var marginStart = 0
}
open class HeadingView(val context: HeadingContext) {
    val resources get() = context.resources
    var isAccessibilityHeading = false
    var contentDescription: CharSequence? = null
    var tag: Any? = null
    var minimumWidth = 0
    var paddingLeft = 0; private set
    var paddingTop = 0; private set
    var paddingRight = 0; private set
    var paddingBottom = 0; private set
    var paddingCalls = 0; private set
    var left = 0; var top = 0; var right = 0; var bottom = 0
    val height get() = bottom - top
    var invalidations = 0
    var layoutParams: HeadingLayoutParams? = null
    fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
        paddingLeft = left; paddingTop = top; paddingRight = right; paddingBottom = bottom; paddingCalls++
    }
    fun setOnLongClickListener(listener: HeadingLongClick) {}
    fun invalidate() { invalidations++ }
    open fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {}
    open fun dispatchDraw(canvas: HeadingCanvas) {}
}
open class HeadingRow(context: HeadingContext) : HeadingView(context) {
    var orientation = 0
    var gravity = 0
    var isBaselineAligned = true
    val children = mutableListOf<HeadingView>()
    fun addView(view: HeadingView, params: HeadingLayoutParams) { children += view; view.layoutParams = params }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var x = paddingLeft
        children.forEach { view ->
            val params = view.layoutParams as HeadingRowParams
            x += params.marginStart
            view.left = x; view.top = paddingTop
            val text = view as HeadingTextView
            val desired = ceil(HeadingTextLayout.getDesiredWidth(text.text, text.paint)).toInt() + text.paddingLeft + text.paddingRight
            view.right = x + maxOf(view.minimumWidth, desired)
            view.bottom = view.top + maxOf(params.height, text.minHeight)
            x = view.right
        }
    }
}
class HeadingTextView(context: HeadingContext) : HeadingView(context) {
    val paint = HeadingTextPaint(HeadingPaint(1))
    var text: CharSequence = ""
    var minHeight = 0
    var textSize = 13f
        set(value) { field = value; paint.textSize = value * resources.displayMetrics.scaledDensity }
    val compoundPaddingLeft get() = paddingLeft
    val compoundPaddingRight get() = paddingRight
    val baseline get() = paddingTop + (height - paddingTop - paddingBottom - paint.fontSpacing) / 2f - paint.fontMetrics.ascent
    fun setSingleLine(value: Boolean) {}
}
open class HeadingPaint(flags: Int) {
    enum class Align { CENTER }
    class FontMetrics(@JvmField val ascent: Float, @JvmField val descent: Float)
    var color = 0
    var textAlign = Align.CENTER
    var textSize = 13f
    val fontMetrics get() = FontMetrics(-textSize * .8f, textSize * .2f)
    val fontSpacing get() = textSize
    fun measureText(value: String) = value.length * textSize
}
class HeadingTextPaint(paint: HeadingPaint) : HeadingPaint(1) { init { textSize = paint.textSize } }
class HeadingTextLayout {
    companion object { @JvmStatic fun getDesiredWidth(text: CharSequence, paint: HeadingTextPaint) = paint.measureText(text.toString()) }
}
class HeadingCanvas {
    data class Rect(val left: Float, val top: Float, val right: Float, val bottom: Float)
    data class Text(val value: String, val x: Float, val baseline: Float)
    data class Dot(val x: Float, val y: Float, val radius: Float)
    val badges = mutableListOf<Rect>()
    val texts = mutableListOf<Text>()
    val dots = mutableListOf<Dot>()
    fun drawRoundRect(left: Float, top: Float, right: Float, bottom: Float, rx: Float, ry: Float, paint: HeadingPaint) {
        badges += Rect(left, top, right, bottom)
    }
    fun drawText(value: String, x: Float, y: Float, paint: HeadingPaint) { texts += Text(value, x, y) }
    fun drawCircle(x: Float, y: Float, radius: Float, paint: HeadingPaint) { dots += Dot(x, y, radius) }
}
class HeadingTheme(private val context: HeadingContext) {
    val error = 0xffaa0000.toInt(); val accent = 0xff20685c.toInt(); val onAccent = 0xfff3f6f4.toInt()
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    fun label(value: String, size: Float = 14f, color: Int = 0, bold: Boolean = false) = HeadingTextView(context).apply {
        text = value; textSize = size
    }
    fun action(value: String, primary: Boolean = false, quiet: Boolean = false, onClick: () -> Unit) = HeadingTextView(context).apply {
        text = value; minHeight = dp(48); setPadding(dp(12), dp(6), dp(12), dp(6))
    }
}
