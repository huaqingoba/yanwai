package dev.jev.wechatmood.glass

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GlassLensShaderTest {
    @Test fun auraRoundedRectLensIncludesDispersionAndEdgeHighlightUniforms() {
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
        assertTrue(GlassLensShader.SOURCE.contains("highlightStrength"))
        assertTrue(GlassLensShader.SOURCE.contains("transparency"))
        assertTrue(GlassLensShader.SOURCE.contains("content.eval(refracted + dispersion)"))
    }

    @Test fun vibrancyUsesWeKitLumaWeightsAndSaturationOnePointFiveWithoutChangingAlpha() {
        val shader = GlassLensShader.SOURCE
        assertTrue(shader.contains("dot(rgb, float3(0.2126, 0.7152, 0.0722))"))
        assertTrue(shader.contains("mix(float3(luma), rgb, 1.5)"))
        assertTrue(shader.contains("clamp(mix(float3(luma), rgb, 1.5), 0.0, 1.0)"))
        assertTrue(shader.contains("half4(half3(rgb), color.a)"))
        assertTrue(shader.contains("vibrant(color)"))
    }

    @Test fun runtimeShaderIsApi33GatedCachedAndUniformsChangeOnlyWithTheirInputs() {
        assertFalse(GlassMaterial.supportsRefraction(32))
        assertTrue(GlassMaterial.supportsRefraction(33))
        val source = File("src/main/java/dev/jev/wechatmood/glass/GlassLens.kt").readText()
        assertTrue(source.contains("!GlassMaterial.supportsRefraction(Build.VERSION.SDK_INT)"))
        assertTrue(source.contains("private var program: Api33? = null"))
        assertTrue(source.contains("val cached = program ?: Api33().also { program = it }"))
        assertTrue(source.contains("if (input !== texture)"))
        assertTrue(source.contains("if (w != width || h != height)"))
        assertTrue(source.contains("if (radius != lastRadius)"))
        assertTrue(source.contains("if (density != lastDensity ||"))
        assertTrue(source.contains("catch (error: OutOfMemoryError) { disable(error); false }"))
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        assertTrue(drawable.contains("private val liquidLens: Boolean = false"))
        assertFalse(drawable.contains("class GlassRefraction"))
        assertTrue(drawable.contains("paint.shader = sampled"))
        val gpu = File("src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt").readText()
        assertTrue(gpu.contains("GlassLensShader.SOURCE"))
        assertTrue(gpu.contains("RenderEffect.createChainEffect(lensEffect, blur)"))
        val reply = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        assertTrue(reply.contains("border = theme.border, liquidLens = true"))
    }

    @Test fun firstSuccessfulDrawAndPermanentDisableHaveBoundedDiagnosticsWithFailureReasons() {
        val source = File("src/main/java/dev/jev/wechatmood/glass/GlassLens.kt").readText()
        assertTrue(source.contains("MoodLog.i(\"GLASS_LENS_READY api=33\")"))
        val ready = source.substringAfter("@Synchronized private fun logReady()").substringBefore("internal const val SOURCE")
        assertTrue(ready.contains("if (readyLogged) return"))
        assertTrue(ready.contains("readyLogged = true"))
        assertTrue(source.indexOf("canvas.drawRect(bounds, paint)") < source.indexOf("logReady()"))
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
    }
}
