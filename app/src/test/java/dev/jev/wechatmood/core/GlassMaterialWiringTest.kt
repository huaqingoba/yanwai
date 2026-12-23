package dev.jev.wechatmood.core

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassMaterialWiringTest {
    @Test fun settingsSnapshotChainAndRuntimeInvalidationAreExplicitlyConnected() {
        val provider = File("src/main/java/dev/jev/wechatmood/core/SettingsProvider.kt").readText()
        val sync = File("src/main/java/dev/jev/wechatmood/core/SettingsSync.kt").readText()
        val session = File("src/main/java/dev/jev/wechatmood/core/SettingsSession.kt").readText()
        val prefs = File("src/main/java/dev/jev/wechatmood/core/ModulePrefs.kt").readText()
        val capture = File("src/main/java/dev/jev/wechatmood/hook/ChatPreviewBackdrop.kt").readText()
        val sniffer = File("src/main/java/dev/jev/wechatmood/hook/MessageSniffer.kt").readText()
        val preview = File("src/main/java/dev/jev/wechatmood/glass/GlassMaterialPreviewView.kt").readText()
        val activity = File("src/main/java/dev/jev/wechatmood/MainActivity.kt").readText()
        assertTrue(provider.contains("GlassMaterialSettings.read") && provider.contains(".put(this)"))
        assertTrue(provider.contains("\"glass_preview_bg_put\" -> saveGlassPreviewBackdrop"))
        assertTrue(provider.contains("File(context.filesDir, GlassPreviewBackdrop.FILE_NAME)"))
        assertTrue(provider.contains("require(payload.isValid())"))
        assertTrue(capture.contains("SettingsTransport.call(activity.applicationContext"))
        assertTrue(capture.contains("\"glass_preview_bg_put\""))
        assertTrue(capture.contains("CAPTURE_DELAY_MS = 450L"))
        assertTrue(capture.contains("REFRESH_INTERVAL_MS = 30_000L"))
        assertTrue(capture.contains("!activity.hasWindowFocus() || !root.hasWindowFocus()"))
        assertTrue(sniffer.contains("ChatPreviewBackdrop.observe(activity, talker)"))
        assertTrue(sync.contains("glassMaterial = GlassMaterialSettings.read"))
        assertTrue(session.contains("onGlassMaterialChanged"))
        assertTrue(prefs.contains("LiquidGlass.refreshAll()"))
        assertTrue(prefs.contains("FrostedAnalysisView.refreshAttachedMaterials()"))
        assertTrue(preview.contains("File(context.filesDir, GlassPreviewBackdrop.FILE_NAME)"))
        assertTrue(preview.contains("RenderNode(\"YanwaiGlassMaterialPreview\")"))
        assertTrue(preview.contains("RenderEffect.createBlurEffect"))
        assertTrue(preview.contains("RuntimeShader(GlassLensShader.SOURCE)"))
        assertTrue(preview.contains("GpuGlassGeometry.uniforms"))
        assertTrue(preview.contains("material = GlassMaterialPreviewPolicy.gpuMaterial(material)"))
        assertTrue(preview.contains("node.draw(canvas)"))
        assertTrue(preview.contains("AuraColorMatrix.applyInPlace(pixels)"))
        assertTrue(preview.contains("recording.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), colorMatrixPaint)"))
        assertTrue(preview.contains("RenderEffect.createChainEffect(lensEffect, blurEffect)"))
        val softwareBlur = preview.substringAfter("private fun blurredBackdrop()")
            .substringBefore("private fun drawTintAndRim")
        assertTrue(softwareBlur.indexOf("executor.execute {") < softwareBlur.indexOf("GlassBlur.single("))
        assertTrue(softwareBlur.indexOf("executor.execute {") < softwareBlur.indexOf("Bitmap.createScaledBitmap(source"))
        assertFalse(softwareBlur.contains("drawBackdrop(sampleCanvas)"))
        assertFalse(softwareBlur.contains("GlassBlur.pyramid("))
        assertTrue(softwareBlur.contains("return null"))
        assertFalse(preview.contains("saveLayerAlpha(card,"))
        for (name in listOf("Transparency", "Blur", "Opacity", "Refraction", "Thickness", "Highlight", "Press")) {
            val field = "binding.glassMaterial$name.progress = value."
            assertTrue("$name slider follows the shared material", activity.contains(field))
        }
        assertTrue(preview.contains("private fun drawCanvasBackdrop"))
        assertTrue(preview.contains("去微信打开一个聊天，聊天背景会自动同步到这里"))
    }
}
