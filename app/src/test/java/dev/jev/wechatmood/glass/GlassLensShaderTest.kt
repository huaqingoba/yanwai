package dev.jev.wechatmood.glass

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GlassLensShaderTest {
    @Test fun auraLensHasOnlySdfRefractionAndTheExactSevenSampleDispersionUniforms() {
        val source = File("src/main/java/dev/jev/wechatmood/glass/GlassLens.kt").readText()
        for (function in listOf("radiusAt(", "sdRoundedRect(", "gradSdRoundedRect(", "circleMap(")) {
            assertTrue(function, GlassLensShader.SOURCE.contains(function))
        }
        assertTrue(GlassLensShader.SOURCE.contains("uniform float2 size;"))
        assertTrue(GlassLensShader.SOURCE.contains("uniform float2 offset;"))
        assertTrue(GlassLensShader.SOURCE.contains("uniform float4 cornerRadii;"))
        assertTrue(GlassLensShader.SOURCE.contains("uniform float refractionHeight;"))
        assertTrue(GlassLensShader.SOURCE.contains("uniform float refractionAmount;"))
        assertTrue(source.contains("setFloatUniform(\"refractionAmount\", -values[1])"))
        assertTrue(GlassLensShader.SOURCE.contains("chromaticAberration"))
        assertTrue(GlassLensShader.SOURCE.contains("if (-sd >= refractionHeight) return content.eval(coord)"))
        assertTrue(GlassLensShader.SOURCE.contains("float radius = radiusAt(coord, cornerRadii)"))
        assertFalse(GlassLensShader.SOURCE.contains("highlightStrength"))
        assertFalse(GlassLensShader.SOURCE.contains("transparency"))
        assertFalse(GlassLensShader.SOURCE.contains("vibrant("))
        val shader = GlassLensShader.SOURCE
        assertTrue(shader.contains("float dispersionIntensity = chromaticAberration"))
        assertTrue(shader.contains("float2 dispersedCoord = d * grad * dispersionIntensity"))
        assertTrue(shader.contains("content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0))"))
        assertTrue(shader.contains("content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0))"))
        assertTrue(shader.contains("content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0))"))
        assertTrue(shader.contains("content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0))"))
        for (channel in listOf("red", "orange", "yellow", "green", "cyan", "blue", "purple")) {
            assertTrue("7-sample dispersion includes $channel", shader.contains("half4 $channel = content.eval("))
        }
        assertTrue(shader.contains("color.r += red.r / 3.5"))
        assertTrue(shader.contains("color.r += orange.r / 3.5"))
        assertTrue(shader.contains("color.r += yellow.r / 3.5"))
        assertTrue(shader.contains("color.g += orange.g / 7.0"))
        assertTrue(shader.contains("color.g += yellow.g / 3.5"))
        assertTrue(shader.contains("color.g += green.g / 3.5"))
        assertTrue(shader.contains("color.g += cyan.g / 3.5"))
        assertTrue(shader.contains("color.b += cyan.b / 3.0"))
        assertTrue(shader.contains("color.b += blue.b / 3.0"))
        assertTrue(shader.contains("color.b += purple.b / 3.0"))
        assertTrue(shader.contains("color.r += purple.r / 7.0"))
        val uniforms = Regex("uniform (?:shader|float\\w*)\\s+([A-Za-z][A-Za-z0-9]*)")
            .findAll(shader).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("content", "size", "offset", "cornerRadii", "refractionHeight",
            "refractionAmount", "depthEffect", "chromaticAberration"), uniforms)
        assertTrue(source.contains("setFloatUniform(\"refractionAmount\", -values[1])"))
    }

    @Test fun fixedColorMatrixIsAppliedInGpuCaptureBeforeBlurAndLens() {
        val shader = GlassLensShader.SOURCE
        assertFalse(shader.contains("vibrant"))
        val gpu = File("src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt").readText()
        assertTrue(gpu.contains("colorMatrixPaint = Paint().apply"))
        assertTrue(gpu.contains("saveLayer(region.left, region.top, region.right, region.bottom"))
        assertTrue(gpu.contains("RenderEffect.createChainEffect(requireNotNull(lens).effect, blurEffect)"))
        assertFalse(gpu.contains("RenderEffect.createColorFilterEffect"))
        val cpu = File("src/main/java/dev/jev/wechatmood/glass/GlassBackdrop.kt").readText()
        assertTrue(cpu.contains("AuraColorMatrix.applyInPlace(pixels)"))
        val matrix = File("src/main/java/dev/jev/wechatmood/glass/AuraColorMatrix.kt").readText()
        assertTrue(matrix.contains("1.3935f, -.3575f, -.0360f"))
        assertTrue(matrix.contains("-.1065f, 1.1425f, -.0360f"))
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        val draw = drawable.substringAfter("override fun draw(canvas: Canvas)").substringBefore("private fun drawInnerShadow")
        assertTrue(draw.indexOf("lens?.draw(") < draw.indexOf("paint.shader = gradient"))
        assertTrue(draw.contains("val washAlpha = GlassTintPolicy.washAlpha"))
        assertFalse(GlassLensShader.SOURCE.contains("washAlpha"))
    }

    @Test fun runtimeShaderIsApi33GatedCachedAndUniformsChangeOnlyWithTheirInputs() {
        assertFalse(GlassMaterial.supportsRefraction(32))
        assertTrue(GlassMaterial.supportsRefraction(33))
        val source = File("src/main/java/dev/jev/wechatmood/glass/GlassLens.kt").readText()
        assertTrue(source.contains("!GlassMaterial.supportsRefraction(Build.VERSION.SDK_INT)"))
        assertTrue(source.contains("!canvas.isHardwareAccelerated"))
        val draw = source.substringAfter("fun draw(canvas: Canvas").substringBefore("private fun drawCpu(")
        assertTrue(draw.contains("if (canvas.isHardwareAccelerated && GlassMaterial.supportsRefraction"))
        assertTrue(draw.contains("paint.shader = texture"))
        assertFalse(draw.contains("drawCpu("))
        assertTrue(source.contains("private var program: Api33? = null"))
        assertTrue(source.contains("val cached = program ?: Api33().also { program = it }"))
        assertTrue(source.contains("if (input !== texture)"))
        assertTrue(source.contains("if (w != width || h != height)"))
        assertTrue(source.contains("if (radius != lastRadius)"))
        assertTrue(source.contains("if (density != lastDensity ||"))
        assertTrue(source.contains("private var lastUniformLogAt = -500L"))
        assertTrue(source.contains("UNIFORM_LOG_INTERVAL_MS = 500L"))
        assertTrue(source.contains("MoodLog.d(\"GLASS_LENS_UNIFORMS h="))
        assertTrue(source.contains("catch (error: OutOfMemoryError) { disable(error); false }"))
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        assertTrue(drawable.contains("private val liquidLens: Boolean = false"))
        assertFalse(drawable.contains("class GlassRefraction"))
        assertTrue(drawable.contains("paint.shader = sampled"))
        val gpu = File("src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt").readText()
        assertTrue(gpu.contains("GlassLensShader.SOURCE"))
        assertTrue(gpu.contains("RenderEffect.createChainEffect(requireNotNull(lens).effect, blurEffect)"))
        val reply = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        assertTrue(reply.contains("border = theme.border, liquidLens = true"))
    }

    @Test fun firstSuccessfulDrawAndPermanentDisableHaveBoundedDiagnosticsWithFailureReasons() {
        val source = File("src/main/java/dev/jev/wechatmood/glass/GlassLens.kt").readText()
        assertTrue(source.contains("MoodLog.i(\"GLASS_LENS_READY \$reason\")"))
        val ready = source.substringAfter("@Synchronized private fun logReady(reason: String)").substringBefore("internal const val SOURCE")
        assertTrue(ready.contains("if (readyLogged) return"))
        assertTrue(ready.contains("readyLogged = true"))
        assertTrue(source.indexOf("canvas.drawRect(bounds, paint)") < source.indexOf("logReady(\"api=33 backend=agsl\")"))
        assertTrue(source.contains("getOrElse { error -> disable(error); null }"))
        val disable = source.substringAfter("fun disable(reason: Throwable)").substringBefore("fun release()")
        assertTrue(disable.contains("if (failed) return"))
        assertTrue(disable.contains("MoodLog.w(\"GLASS_LENS_DISABLED reason="))
        assertTrue(disable.contains("reason.javaClass.simpleName"))
        assertTrue(disable.contains("reason.message"))
        for (kind in listOf("Exception", "LinkageError", "OutOfMemoryError")) {
            assertTrue(source.contains("catch (error: $kind) { disable(error); false }"))
        }
        assertTrue(source.contains("setFloatUniform(\"refractionHeight\", values[0])"))
        assertTrue(source.contains("setFloatUniform(\"chromaticAberration\", values[2])"))
        assertFalse(source.contains("highlightStrength"))
        assertFalse(source.contains("transparency"))
        val cpuCache = source.substringAfter("private fun cpuBitmap(").substringBefore("private fun clearCpuCache")
        for (keyPart in listOf("cpuSource === source", "cpuArea == area", "cpuTargetWidth == targetWidth",
            "cpuRadius == effectiveRadius", "cpuMaterial == material", "cpuPress == pressProgress")) {
            assertTrue("CPU lens cache tracks $keyPart", cpuCache.contains(keyPart))
        }
    }
}
