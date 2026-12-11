@file:Suppress("UNUSED_PARAMETER")

package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.EmotionIndicator
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper

/**
 * Executes compiled production span measurement, drawing and formatting without Android natives.
 * Only the framework boundary is replaced. Proportional test glyphs deliberately make "100%"
 * wider than shorter percentages; these metrics do not claim to emulate a device font.
 */
internal object EmotionRingHarness {
    private val loader = object : ClassLoader(EmotionRingHarness::class.java.classLoader) {
        private val production = setOf("EmotionRingSpan", "AnalysisCardText", "AnalysisCardLabelSpan")
            .map { "dev.jev.wechatmood.hook.$it" }.toSet()
        private val replacements = mapOf(
            "android/graphics/Paint" to RingTestPaint::class.java,
            "android/graphics/Paint\$Style" to RingTestPaint.Style::class.java,
            "android/graphics/Paint\$FontMetrics" to RingTestPaint.FontMetrics::class.java,
            "android/graphics/Paint\$FontMetricsInt" to RingTestPaint.FontMetricsInt::class.java,
            "android/graphics/RectF" to RingTestRect::class.java,
            "android/graphics/Canvas" to RingTestCanvas::class.java,
            "android/text/TextPaint" to RingTestTextPaint::class.java,
            "android/text/SpannableStringBuilder" to RingTestString::class.java,
            "android/text/style/ReplacementSpan" to RingTestReplacement::class.java,
            "android/text/style/CharacterStyle" to RingTestCharacterStyle::class.java,
            "android/text/style/UpdateAppearance" to RingTestUpdateAppearance::class.java,
            "android/text/style/StyleSpan" to RingTestStyle::class.java,
            "dev/jev/wechatmood/hook/AnalysisPlaceholderSpan" to RingTestPlaceholder::class.java,
        ).mapValues { it.value.name.replace('.', '/') }

        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            if (name !in production) return super.loadClass(name, resolve)
            val type = findLoadedClass(name) ?: run {
                val original = requireNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class"))
                    .use { it.readBytes() }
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
    private val spanType = loader.loadClass("dev.jev.wechatmood.hook.EmotionRingSpan")

    fun span(emotion: EmotionIndicator, density: Float, availableWidth: Int): RingTestReplacement =
        spanType.getConstructor(EmotionIndicator::class.java, Float::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(emotion, density, availableWidth) as RingTestReplacement

    fun update(span: RingTestReplacement, emotion: EmotionIndicator) {
        spanType.getMethod("update", EmotionIndicator::class.java).invoke(span, emotion)
    }

    fun format(content: AnalysisCardMotion.Content, density: Float, width: Int): RingTestString {
        val type = loader.loadClass("dev.jev.wechatmood.hook.AnalysisCardText")
        return type.getMethod("format", AnalysisCardMotion.Content::class.java, Float::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .invoke(type.getField("INSTANCE").get(null), content, density, width, false) as RingTestString
    }

    fun draw(span: RingTestReplacement, paint: RingTestPaint): Drawing {
        val metrics = RingTestPaint.FontMetricsInt()
        val width = span.getSize(paint, "情绪", 0, 2, metrics)
        val canvas = RingTestCanvas()
        span.draw(canvas, "情绪", 0, 2, 0f, metrics.ascent, 0, metrics.descent, paint)
        return Drawing(width, metrics, canvas)
    }

    data class Drawing(val width: Int, val metrics: RingTestPaint.FontMetricsInt, val canvas: RingTestCanvas) {
        val track get() = canvas.events.filterIsInstance<RingTestCanvas.Oval>().single()
        val texts get() = canvas.events.filterIsInstance<RingTestCanvas.Text>()
        val number get() = texts.first()
        val label get() = texts.last()
        val diameter get() = track.bounds.width + track.ink.strokeWidth
    }
}

open class RingTestPaint(flags: Int = 0) {
    enum class Style { FILL, STROKE }
    class FontMetrics {
        @JvmField var top = 0f
        @JvmField var ascent = 0f
        @JvmField var descent = 0f
        @JvmField var bottom = 0f
        @JvmField var leading = 0f
    }
    class FontMetricsInt {
        @JvmField var top = 0
        @JvmField var ascent = 0
        @JvmField var descent = 0
        @JvmField var bottom = 0
        @JvmField var leading = 0
    }

    var color = 0xFF202229.toInt()
    var textSize = 13f
    var style = Style.FILL
    var strokeWidth = 0f
    fun set(value: RingTestPaint) {
        color = value.color; textSize = value.textSize; style = value.style; strokeWidth = value.strokeWidth
    }
    fun measureText(value: String): Float = value.sumOf { character ->
        when (character) {
            '1' -> 0.48
            in '0'..'9' -> 0.62
            '%' -> 0.9
            ' ' -> 0.3
            else -> 1.0
        }
    }.toFloat() * textSize

    fun getFontMetrics(metrics: FontMetrics): Float {
        metrics.top = -0.98f * textSize; metrics.ascent = -0.82f * textSize
        metrics.descent = 0.24f * textSize; metrics.bottom = 0.28f * textSize; metrics.leading = 0f
        return metrics.descent - metrics.ascent
    }
    fun snapshot() = RingTestPaint().also { it.set(this) }
}

class RingTestTextPaint : RingTestPaint()

data class RingTestRect(var left: Float = 0f, var top: Float = 0f, var right: Float = 0f, var bottom: Float = 0f) {
    val width get() = right - left
    val centerX get() = (left + right) / 2
    fun set(left: Float, top: Float, right: Float, bottom: Float) {
        this.left = left; this.top = top; this.right = right; this.bottom = bottom
    }
}

class RingTestCanvas {
    sealed interface Event
    data class Oval(val bounds: RingTestRect, val ink: RingTestPaint) : Event
    data class Arc(val bounds: RingTestRect, val start: Float, val sweep: Float, val ink: RingTestPaint) : Event
    data class Text(val value: String, val x: Float, val y: Float, val ink: RingTestPaint) : Event {
        val bounds: RingTestRect get() {
            val metrics = RingTestPaint.FontMetrics()
            ink.getFontMetrics(metrics)
            return RingTestRect(x, y + metrics.ascent, x + ink.measureText(value), y + metrics.descent)
        }
    }
    val events = mutableListOf<Event>()
    fun drawOval(rect: RingTestRect, paint: RingTestPaint) { events += Oval(rect.copy(), paint.snapshot()) }
    fun drawArc(rect: RingTestRect, start: Float, sweep: Float, center: Boolean, paint: RingTestPaint) {
        events += Arc(rect.copy(), start, sweep, paint.snapshot())
    }
    fun drawText(value: String, x: Float, y: Float, paint: RingTestPaint) {
        events += Text(value, x, y, paint.snapshot())
    }
}

abstract class RingTestReplacement {
    abstract fun getSize(paint: RingTestPaint, text: CharSequence, start: Int, end: Int, fm: RingTestPaint.FontMetricsInt?): Int
    abstract fun draw(canvas: RingTestCanvas, text: CharSequence, start: Int, end: Int, x: Float,
        top: Int, y: Int, bottom: Int, paint: RingTestPaint)
}

class RingTestString : CharSequence {
    data class Span(val value: Any, val start: Int, val end: Int, val flags: Int)
    private val text = StringBuilder()
    val spans = mutableListOf<Span>()
    override val length get() = text.length
    override fun get(index: Int) = text[index]
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)
    override fun toString() = text.toString()
    fun append(value: CharSequence): RingTestString = apply { text.append(value) }
    fun setSpan(value: Any, start: Int, end: Int, flags: Int) { spans += Span(value, start, end, flags) }
}

abstract class RingTestCharacterStyle { abstract fun updateDrawState(paint: RingTestTextPaint) }
interface RingTestUpdateAppearance
class RingTestStyle(style: Int)
class RingTestPlaceholder(density: Float)
