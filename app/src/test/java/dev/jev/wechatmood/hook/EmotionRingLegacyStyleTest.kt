package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Keep the pre-P2-05 rendering contract without restoring that change's drawing harness. */
class EmotionRingLegacyStyleTest {
    private val source = File("src/main/java/dev/jev/wechatmood/hook/EmotionRingSpan.kt").readText()

    @Test fun labelsAndPercentagesKeepTheirOriginalRelativeSizeAndColor() {
        assertTrue(source.contains("label.textSize *= 0.8f; label.color = emotion.color"))
        assertTrue(source.contains("number.set(paint)"))
        assertTrue(source.contains("number.textSize *= 0.65f"))
        assertFalse(source.contains("max(12f * density, paint.textSize)"))
        assertFalse(source.contains("label.textSize = textSize") || source.contains("number.textSize = textSize"))
    }

    @Test fun narrowRowsKeepTheOriginalDiameterStrokeAndTextClamps() {
        assertTrue(source.contains("diameter = max(24f * density, number.measureText(\"100%\") + 6f * density).coerceAtMost(maxWidth)"))
        assertTrue(source.contains("if (labelWidth > maxWidth)"))
        assertTrue(source.contains("label.textSize *= maxWidth / labelWidth"))
        assertTrue(source.contains("val stroke = (2f * density).coerceAtMost(diameter / 4)"))
        assertTrue(source.contains("if (numberWidth > diameter - 2 * stroke) number.textSize *= (diameter - 2 * stroke) / numberWidth"))
        assertFalse(source.contains("private val stroke ="))
        assertFalse(source.contains("number.measureText(\"100%\") + 2 * stroke + 2f * density"))
    }

    @Test fun zeroPercentKeepsTheOriginalTrackTextAndConditionalArc() {
        val drawing = source.substringAfter("override fun draw(")
        assertTrue(drawing.contains("canvas.drawOval(rect, ring)"))
        assertTrue(drawing.contains("if (emotion.probability > 0) canvas.drawArc("))
        assertTrue(drawing.contains("canvas.drawText(emotion.percent,"))
        assertTrue(drawing.contains("canvas.drawText(emotion.label,"))
        assertFalse(drawing.contains("return"))
    }
}
