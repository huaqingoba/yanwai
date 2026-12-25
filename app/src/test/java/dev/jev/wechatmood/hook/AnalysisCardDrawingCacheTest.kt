package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardDrawingCacheTest {
    @Test fun fortyEqualSizeDrawsCreateOneGradient() {
        var gradients = 0
        val cache = AnalysisCardDrawingCache { _: Float, _: Int, _: Int -> gradients++; Any() }
        val gradient = cache.gradient(80f, true, 88, true)
        repeat(39) {
            assertSame(gradient, cache.gradient(80f, true, 88, true))
        }
        assertEquals(1, gradients)
    }

    @Test fun gradientRebuildsOnlyForHeightOrActualColors() {
        var gradients = 0
        val cache = AnalysisCardDrawingCache { _: Float, _: Int, _: Int -> gradients++; Any() }
        val fallback = cache.gradient(80f, false, 88, true)
        val lessTransparent = cache.gradient(80f, false, 60, true)
        assertNotSame(fallback, lessTransparent)
        assertSame(lessTransparent, cache.gradient(80f, true, 60, true))
        assertNotSame(fallback, cache.gradient(80f, false, 20, true))
        cache.gradient(81f, true, 20, true)
        cache.gradient(81f, true, 88, true)
        cache.gradient(81f, true, 88, false)
        assertEquals(6, gradients)
    }

    @Test fun rendererUsesCachesAndRingDrawingHasNoObjectOrStringConstruction() {
        fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name.kt").readText()
        val draw = source("hook/FrostedAnalysisView").substringAfter("override fun draw(canvas: Canvas)")
            .substringBefore("private data class Snapshot")
        assertTrue(draw.contains("drawing.gradient("))
        assertTrue(draw.contains("BitmapShader(frame.image"))
        assertTrue(draw.contains("canvas.drawRect(bounds, paint)"))
        for (construction in listOf("LinearGradient(", "RectF(", "Paint(", "Path(", "Matrix(")) {
            val constructor = Regex("\\b" + Regex.escape(construction))
            assertFalse(construction, constructor.containsMatchIn(draw))
            val ring = source("hook/EmotionRingSpan").substringAfter("private fun prepare(")
            assertFalse(construction, constructor.containsMatchIn(ring))
        }
        for (construction in listOf("String.format", "AnalysisCardBackdrop.colors(")) {
            assertFalse(construction, draw.contains(construction))
            val ring = source("hook/EmotionRingSpan").substringAfter("private fun prepare(")
            assertFalse(construction, ring.contains(construction))
        }
        assertFalse(source("hook/EmotionRingSpan").substringAfter("private fun prepare(").contains(".fontMetrics"))
        assertTrue(source("core/EmotionIndicator").contains("val percent: String ="))
        val renderer = source("hook/FrostedAnalysisView")
        assertTrue(renderer.contains("backdropCapture?.updateVisibility()"))
        assertTrue(renderer.contains("backdropCapture?.refresh()"))
    }
}
