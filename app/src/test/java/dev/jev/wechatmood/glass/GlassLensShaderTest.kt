package dev.jev.wechatmood.glass

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GlassLensShaderTest {
    @Test fun wekitRoundedRectSdfAndGradientRefractionArePortedWithoutDispersion() {
        val source = File("src/main/java/dev/jev/wechatmood/glass/GlassLens.kt").readText()
        for (function in listOf("radiusAt(", "sdRoundedRect(", "gradSdRoundedRect(", "circleMap(")) {
            assertTrue(function, GlassLensShader.SOURCE.contains(function))
        }
        assertTrue(GlassLensShader.SOURCE.contains("uniform float2 size;"))
        assertTrue(GlassLensShader.SOURCE.contains("uniform float2 offset;"))
        assertTrue(GlassLensShader.SOURCE.contains("uniform float4 cornerRadii;"))
        assertTrue(GlassLensShader.SOURCE.contains("uniform float refractionHeight;"))
        assertTrue(GlassLensShader.SOURCE.contains("uniform float refractionAmount;"))
        assertTrue(source.contains("setFloatUniform(\"refractionAmount\", -24f * density)"))
        assertFalse(GlassLensShader.SOURCE.contains("chromaticAberration"))
        assertFalse(GlassLensShader.SOURCE.contains("dispersion"))
    }

    @Test fun vibrancyUsesWeKitLumaWeightsAndSaturationOnePointFiveWithoutChangingAlpha() {
        val shader = GlassLensShader.SOURCE
        assertTrue(shader.contains("dot(rgb, float3(0.2126, 0.7152, 0.0722))"))
        assertTrue(shader.contains("mix(float3(luma), rgb, 1.5)"))
        assertTrue(shader.contains("clamp(mix(float3(luma), rgb, 1.5), 0.0, 1.0)"))
        assertTrue(shader.contains("half4(half3(rgb), color.a)"))
        assertTrue(shader.contains("vibrant(content.eval(coord + d * grad))"))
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
        assertTrue(source.contains("if (density != lastDensity)"))
        assertTrue(source.contains("catch (_: OutOfMemoryError) { disable(); false }"))
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        assertTrue(drawable.contains("private val liquidLens: Boolean = false"))
        assertTrue(drawable.contains("if (!liquidLens && GlassMaterial.supportsRefraction"))
        assertTrue(drawable.contains("paint.shader = sampled"))
        val reply = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        assertTrue(reply.contains("border = theme.border, liquidLens = true"))
    }
}
