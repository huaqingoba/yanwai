package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.EmotionIndicator
import dev.jev.wechatmood.support.PresentationContrast
import dev.jev.wechatmood.support.RendererHarness
import dev.jev.wechatmood.support.SettingsResources
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.ceil
import kotlin.math.roundToInt

class EmotionRingSpanTest {
    private val content = AnalysisCardMotion.Content(listOf(AnalysisCardContent.Line("", emotion = true)),
        EmotionIndicator.colors.map { (label, color) -> EmotionIndicator(label, 10, color) })
    private fun paint(density: Float = 1f, fontScale: Float = 1f, color: Int = 0xFF202229.toInt()) =
        RingTestPaint().apply { this.color = color; textSize = 13f * density * fontScale }

    @Test fun `only arcs use emotion colors at 60 88 and 100 percent opacity in both palettes`() {
        for (dark in listOf(false, true)) RendererHarness(dark).use { card ->
            card.show(content, cached = true)
            val spans = content.emotions.map { EmotionRingHarness.span(it, 1f, 276) }
            for (opacity in listOf(60, 88, 100)) {
                card.opacity(opacity, if (dark) CardPalette.DARK else CardPalette.LIGHT)
                card.draw()
                spans.zip(content.emotions).forEach { (span, emotion) ->
                    val drawing = EmotionRingHarness.draw(span, paint(color = card.view.inkColor))
                    assertEquals(listOf(emotion.percent, emotion.label), drawing.texts.map { it.value })
                    drawing.texts.forEach { text ->
                        assertEquals("$dark/$opacity/${emotion.label}", card.view.inkColor, text.ink.color)
                        assertNotEquals(emotion.color, text.ink.color)
                    }
                    val arc = drawing.canvas.events.filterIsInstance<RingTestCanvas.Arc>().single()
                    assertEquals(emotion.color, arc.ink.color)
                    assertEquals(36f, arc.sweep, 0.001f)
                    assertEquals(1, drawing.canvas.events.count { event ->
                        when (event) {
                            is RingTestCanvas.Arc -> event.ink.color == emotion.color
                            is RingTestCanvas.Oval -> event.ink.color == emotion.color
                            is RingTestCanvas.Text -> event.ink.color == emotion.color
                        }
                    })
                }
            }
        }
    }

    @Test fun `both paints keep at least 12sp at density one and two for every narrow width`() {
        val emotion = EmotionIndicator("不明确", 100, EmotionIndicator.colors.getValue("不明确"))
        for (density in listOf(1f, 2f)) for (fontScale in listOf(1f, 1.5f)) {
            val body = paint(density, fontScale)
            for (width in (-1..512).toList() + Int.MAX_VALUE) {
                val span = EmotionRingHarness.span(emotion, density, width)
                val drawing = EmotionRingHarness.draw(span, body)
                drawing.texts.forEach { text ->
                    assertTrue("$density/$fontScale/$width", text.ink.textSize >= 12f * density * fontScale)
                    assertEquals(body.textSize, text.ink.textSize, 0f)
                }
                assertEquals("The span must not resize its parent paint", 13f * density * fontScale, body.textSize, 0f)
            }
            // Also enforce the physical floor if a caller supplies an unusually small body paint.
            body.textSize = density
            EmotionRingHarness.draw(EmotionRingHarness.span(emotion, density, 1), body).texts.forEach {
                assertEquals(12f * density, it.ink.textSize, 0f)
            }
        }
    }

    @Test fun `diameter fits measured 100 percent and stroke independent of probability or width`() {
        for (density in listOf(1f, 2f)) for (fontScale in listOf(1f, 1.5f)) {
            val body = paint(density, fontScale)
            var stableWidth: Int? = null
            for (width in listOf(1, (24 * density).toInt(), (1000 * density).toInt())) {
                val span = EmotionRingHarness.span(content.emotions.first(), density, width)
                for (percent in listOf(0, 1, 42, 99, 100)) {
                    EmotionRingHarness.update(span, content.emotions.first().copy(value = percent))
                    val drawing = EmotionRingHarness.draw(span, body)
                    assertTrue(drawing.diameter >= drawing.number.ink.measureText("100%") + 2 * drawing.track.ink.strokeWidth)
                    assertEquals("$percent%", drawing.number.value)
                    assertEquals(if (percent == 0) 0 else 1, drawing.canvas.events.count { it is RingTestCanvas.Arc })
                    if (stableWidth == null) stableWidth = drawing.diameter.roundToInt()
                    assertEquals(stableWidth, drawing.diameter.roundToInt())
                    assertTrue(drawing.number.bounds.left >= drawing.track.bounds.left + drawing.track.ink.strokeWidth / 2)
                    assertTrue(drawing.number.bounds.right <= drawing.track.bounds.right - drawing.track.ink.strokeWidth / 2)
                }
            }
        }
    }

    @Test fun `inline and stacked layouts reserve their whole pair at one and one point five fontScale`() {
        for (density in listOf(1f, 2f)) for (fontScale in listOf(1f, 1.5f)) {
            val body = paint(density, fontScale)
            for (emotion in content.emotions) for (stacked in listOf(false, true)) {
                val width = if (stacked) 1 else (1000 * density).toInt()
                val drawing = EmotionRingHarness.draw(EmotionRingHarness.span(emotion, density, width), body)
                val track = drawing.track
                val label = drawing.label.bounds
                if (stacked) {
                    assertEquals(track.bounds.centerX, label.centerX, 0.001f)
                    assertTrue(label.top >= track.bounds.bottom + track.ink.strokeWidth / 2 + 3f * density - 0.001f)
                } else {
                    assertTrue(label.left >= track.bounds.right + track.ink.strokeWidth / 2 + 3f * density - 0.001f)
                    assertEquals((track.bounds.top + track.bounds.bottom) / 2, (label.top + label.bottom) / 2, 0.001f)
                }
                assertBounds(drawing)
            }
            val emotion = content.emotions.first()
            val span = EmotionRingHarness.span(emotion, density, 1)
            val normal = EmotionRingHarness.draw(span, paint(density))
            val large = EmotionRingHarness.draw(span, paint(density, 1.5f))
            assertTrue(large.diameter > normal.diameter)
            assertTrue(large.metrics.descent - large.metrics.ascent > normal.metrics.descent - normal.metrics.ascent)
        }
    }

    @Test fun `formatter keeps each ring and label atomic with wrap opportunities at large fontScale`() {
        for (density in listOf(1f, 2f)) for (fontScale in listOf(1f, 1.5f)) for (stacked in listOf(false, true)) {
            val body = paint(density, fontScale)
            val reference = EmotionRingHarness.draw(EmotionRingHarness.span(content.emotions.last(), density, 1), body)
            val availableWidth = if (stacked) ceil(reference.diameter + density).toInt() else (180 * density).toInt()
            val formatted = EmotionRingHarness.format(content, density, availableWidth)
            val spans = formatted.spans.filter { it.value is RingTestReplacement }
            assertEquals(content.emotions.size, spans.size)
            assertEquals(content.emotions.joinToString(" ") { it.label }, formatted.toString())
            var rows = 1
            var usedWidth = 0f
            spans.forEachIndexed { index, range ->
                val emotion = content.emotions[index]
                assertEquals(emotion.label, formatted.subSequence(range.start, range.end).toString())
                assertEquals(SpannedFlags.EXCLUSIVE_EXCLUSIVE, range.flags)
                if (index > 0) assertEquals(" ", formatted.subSequence(spans[index - 1].end, range.start).toString())
                val span = range.value as RingTestReplacement
                val drawing = EmotionRingHarness.draw(span, body)
                assertTrue("Each pair fits the selected row", drawing.width <= availableWidth)
                val isStacked = drawing.label.bounds.top > drawing.track.bounds.bottom
                assertEquals(stacked, isStacked)
                assertBounds(drawing)
                // A simple line packer checks the formatter's atomic spans and their real measured widths.
                // Android's break algorithm and device font rasterization remain outside this JVM boundary.
                val gap = if (usedWidth == 0f) 0f else body.measureText(" ")
                if (usedWidth + gap + drawing.width > availableWidth) {
                    rows++; usedWidth = drawing.width.toFloat()
                } else usedWidth += gap + drawing.width
            }
            assertTrue("The emotion row must be able to wrap", rows > 1)
        }
    }

    @Test fun `resource primary text clears 4 point 5 on both opaque card gradient ends`() {
        val resources = SettingsResources("activity_main")
        for (dark in listOf(false, true)) {
            // Read text_primary from values/colors.xml and values-night/colors.xml, without duplicating RGBs.
            val text = resources.colors(dark).getValue("text_primary")
            val (top, bottom) = AnalysisCardBackdrop.colors(hasSnapshot = false, opacity = 100, dark = dark)
            for (background in listOf(top, bottom)) {
                assertTrue("$dark/${background.toUInt().toString(16)}",
                    PresentationContrast.ratio(text, background) >= PresentationContrast.NORMAL_TEXT)
            }
        }
    }

    @Test fun `light card primary text remains readable on black and white backdrops at every supported opacity`() {
        RendererHarness(dark = false).use { card ->
            card.show(content, cached = true)
            for (opacity in 60..100) {
                card.opacity(opacity, CardPalette.LIGHT)
                card.draw()
                val (top, bottom) = AnalysisCardBackdrop.colors(hasSnapshot = true, opacity = opacity, dark = false)
                for (tint in listOf(top, bottom)) for (backdrop in listOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())) {
                    assertTrue("$opacity/${tint.toUInt().toString(16)}/${backdrop.toUInt().toString(16)}",
                        PresentationContrast.ratio(card.view.inkColor, composite(tint, backdrop)) >= PresentationContrast.NORMAL_TEXT)
                }
            }
        }
    }

    @Test fun `mounted spans inherit palette changes and percentage updates preserve accessibility descriptions`() {
        RendererHarness(dark = false).use { card ->
            card.show(content, cached = true)
            val formatted = EmotionRingHarness.format(content, 1f, 276)
            val spans = formatted.spans.map { it.value as RingTestReplacement }
            for (dark in listOf(false, true, false)) {
                card.opacity(88, CardPalette.AUTO)
                card.configuration(dark)
                card.draw()
                spans.forEach { span ->
                    EmotionRingHarness.draw(span, paint(color = card.view.inkColor)).texts.forEach {
                        assertEquals(card.view.inkColor, it.ink.color)
                    }
                }
                assertEquals(content.emotions.joinToString("，") { "${it.label} ${it.percent}" }, card.view.contentDescription)
            }
            val changed = content.copy(emotions = content.emotions.mapIndexed { i, emotion -> emotion.copy(value = i * 10) })
            card.show(changed, cached = true)
            spans.zip(changed.emotions).forEach { (span, emotion) ->
                EmotionRingHarness.update(span, emotion)
                val drawing = EmotionRingHarness.draw(span, paint(color = card.view.inkColor))
                assertEquals(emotion.percent, drawing.number.value)
                assertEquals(emotion.label, drawing.label.value)
            }
            assertEquals(changed.emotions.joinToString("，") { "${it.label} ${it.percent}" }, card.view.contentDescription)
        }
    }

    private fun assertBounds(drawing: EmotionRingHarness.Drawing) {
        val stroke = drawing.track.ink.strokeWidth
        val ring = drawing.track.bounds
        assertTrue(ring.left - stroke / 2 >= -0.001f)
        assertTrue(ring.right + stroke / 2 <= drawing.width + 0.001f)
        assertTrue(ring.top - stroke / 2 >= drawing.metrics.ascent - 0.001f)
        assertTrue(ring.bottom + stroke / 2 <= drawing.metrics.descent + 0.001f)
        drawing.texts.forEach { text ->
            val bounds = text.bounds
            assertTrue(bounds.left >= -0.001f)
            assertTrue(bounds.right <= drawing.width + 0.001f)
            assertTrue(bounds.top >= drawing.metrics.ascent - 0.001f)
            assertTrue(bounds.bottom <= drawing.metrics.descent + 0.001f)
        }
    }

    private fun composite(tint: Int, background: Int): Int {
        val alpha = tint ushr 24
        fun component(shift: Int): Int = ((((tint ushr shift) and 255) * alpha +
            ((background ushr shift) and 255) * (255 - alpha)) / 255.0).roundToInt()
        return 0xFF000000.toInt() or (component(16) shl 16) or (component(8) shl 8) or component(0)
    }

    private object SpannedFlags { const val EXCLUSIVE_EXCLUSIVE = 0x21 }
}
