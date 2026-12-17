package dev.jev.wechatmood.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GlassMaterialTest {
    @Test fun apiCapabilityFallbackMatchesAndroidRenderEffectAndRuntimeShaderTiers() {
        for (api in 28..30) {
            assertFalse(GlassMaterial.supportsBlur(api))
            assertFalse(GlassMaterial.supportsRefraction(api))
        }
        for (api in 31..32) {
            assertTrue(GlassMaterial.supportsBlur(api))
            assertFalse(GlassMaterial.supportsRefraction(api))
        }
        assertTrue(GlassMaterial.supportsBlur(33))
        assertTrue(GlassMaterial.supportsRefraction(33))
    }

    @Test fun cornerRadiusIsClampedToTheMeasuredShapeAndColorMixKeepsAlpha() {
        assertEquals(12f, GlassMaterial.radius(80f, 24f, 18f))
        assertEquals(0f, GlassMaterial.radius(0f, 24f, 18f))
        assertEquals(0xFFBFBFBF.toInt(), GlassMaterial.mix(0xFF000000.toInt(), -1, .75f))
        assertEquals(0x40FFFFFF, GlassMaterial.alpha(0xFFFFFFFF.toInt(), .25f))
    }

    @Test fun cornerProfileHasMatchingTangentAndCurvatureAtItsTwoBezierSegments() {
        val p1 = floatArrayOf(GlassMaterial.SHOULDER, 0f)
        val p2 = floatArrayOf(GlassMaterial.MID_CONTROL_X, GlassMaterial.MID_CONTROL_Y)
        val join = floatArrayOf(GlassMaterial.MID_X, GlassMaterial.MID_Y)
        val q1 = floatArrayOf(GlassMaterial.SECOND_CONTROL_X, GlassMaterial.SECOND_CONTROL_Y)
        val q2 = floatArrayOf(1f, GlassMaterial.SIDE_CONTROL)
        val incoming = floatArrayOf(join[0] - p2[0], join[1] - p2[1])
        val outgoing = floatArrayOf(q1[0] - join[0], q1[1] - join[1])
        assertEquals(incoming[0], outgoing[0], .00001f)
        assertEquals(incoming[1], outgoing[1], .00001f)
        fun curvature(v: FloatArray, a: FloatArray) = (v[0] * a[1] - v[1] * a[0]) /
            Math.pow((v[0] * v[0] + v[1] * v[1]).toDouble(), 1.5).toFloat()
        val incomingAcceleration = floatArrayOf(join[0] - 2 * p2[0] + p1[0], join[1] - 2 * p2[1] + p1[1])
        val outgoingAcceleration = floatArrayOf(q2[0] - 2 * q1[0] + join[0], q2[1] - 2 * q1[1] + join[1])
        assertEquals(curvature(incoming, incomingAcceleration), curvature(outgoing, outgoingAcceleration), .001f)
    }

    @Test fun pyramidIncludesOddEdgesAndBuildsBoundedBlurLevels() {
        val width = 5; val height = 3
        val source = IntArray(width * height) { index -> if (index == sourceLastIndex(width, height))
            0xFFFF0000.toInt() else 0xFF204060.toInt() }
        val levels = GlassBlur.pyramid(source, width, height)
        assertEquals(listOf(5 to 3, 3 to 2, 2 to 1), levels.map { it.width to it.height })
        assertNotEquals("the odd final pixel must contribute to the pyramid",
            levels[1].pixels[levels[1].pixels.lastIndex], 0xFF204060.toInt())
        assertTrue("blur retains fully opaque pixels", levels.all { level -> level.pixels.all { it ushr 24 == 255 } })
    }

    @Test fun drawableReusesGeometryAndShaderWorkOutsideItsPerFrameDrawPath() {
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        val draw = drawable.substringAfter("override fun draw(canvas: Canvas)").substringBefore("override fun getOutline")
        assertFalse(draw.contains("Path()"))
        val gradientCache = draw.substringAfter("if (gradient == null || color != lastColor || hasBackdrop != lastHasBackdrop)")
            .substringBefore("paint.shader = gradient")
        assertFalse(draw.substringBefore("if (gradient == null || color != lastColor || hasBackdrop != lastHasBackdrop)")
            .contains("LinearGradient("))
        assertTrue(gradientCache.contains("LinearGradient("))
        assertFalse(draw.contains("RuntimeShader("))
        assertFalse(draw.contains("Bitmap.createBitmap") || draw.contains("GlassBlur"))
        assertTrue(draw.contains("if (gradient == null || color != lastColor || hasBackdrop != lastHasBackdrop)"))

        val bounds = drawable.substringAfter("override fun onBoundsChange(bounds: Rect)").substringBefore("override fun isStateful")
        assertTrue(bounds.contains("GlassShape.build(path, box, radius)"))
        val refraction = drawable.substringAfter("private class GlassRefraction").substringBefore("\n}")
        assertTrue(refraction.contains("if (w != width || h != height)"))
        assertTrue(refraction.contains("if (density != lastDensity)"))
        val edges = File("src/main/java/dev/jev/wechatmood/glass/GlassShape.kt").readText()
            .substringAfter("class GlassEdges")
        assertTrue(edges.contains("if (width != lastWidth || height != lastHeight || radius != lastRadius"))
    }

    private fun sourceLastIndex(width: Int, height: Int) = width * height - 1
}
