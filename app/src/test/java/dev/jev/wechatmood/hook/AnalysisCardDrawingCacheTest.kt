package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardDrawingCacheTest {
    @Test fun fortyEqualSizeDrawsCreateOneGradientAndOneCrop() {
        var gradients = 0
        val cache = AnalysisCardDrawingCache { _: Float, _: Int, _: Int -> gradients++; Any() }
        val gradient = cache.gradient(80f, true, 88, true)
        val crop = cache.crop(100, 200, 300f, 80f)
        repeat(39) {
            assertSame(gradient, cache.gradient(80f, true, 88, true))
            assertSame(crop, cache.crop(100, 200, 300f, 80f))
        }
        assertEquals(1, gradients)
    }

    @Test fun gradientRebuildsOnlyForHeightOrActualColors() {
        var gradients = 0
        val cache = AnalysisCardDrawingCache { _: Float, _: Int, _: Int -> gradients++; Any() }
        val fallback = cache.gradient(80f, false, 88, true)
        assertSame(fallback, cache.gradient(80f, false, 60, true))
        assertSame(fallback, cache.gradient(80f, true, 100, true))
        cache.gradient(81f, true, 100, true)
        cache.gradient(81f, true, 88, true)
        cache.gradient(81f, true, 88, false)
        assertEquals(4, gradients)
        val crop = cache.crop(100, 200, 300f, 80f)
        assertNotSame(crop, cache.crop(100, 200, 300f, 81f))
        assertNotSame(crop, cache.crop(101, 200, 300f, 80f))
        assertNull(cache.crop(0, 200, 300f, 80f))
    }

    @Test fun zeroSizeRequestsSleepUntilLayoutAndReattachWake() {
        val state = AnalysisCardCaptureSchedule()
        repeat(40) { assertFalse(state.request(false)) }
        assertTrue(state.request(true))
        assertFalse(state.request(true))
        state.frame()
        repeat(40) { assertFalse(state.request(false)) }
        assertTrue(state.request(true))
        state.stop()
        assertTrue(state.request(true))
    }

    @Test fun rendererUsesCachesAndRingDrawingHasNoObjectOrStringConstruction() {
        fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name.kt").readText()
        val draw = source("hook/FrostedAnalysisView").substringAfter("override fun draw(canvas: Canvas)")
            .substringBefore("private fun acceptSnapshot(")
        assertTrue(draw.contains("drawing.gradient("))
        assertTrue(draw.contains("drawing.crop("))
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
        assertTrue(source("hook/FrostedAnalysisView").contains("if (snapshotState.needsCapture) backdrop?.request(this)"))
    }
}
