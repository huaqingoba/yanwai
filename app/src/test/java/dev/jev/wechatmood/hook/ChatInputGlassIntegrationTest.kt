package dev.jev.wechatmood.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatInputGlassIntegrationTest {
    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()

    @Test fun chatFooterUsesVerifiedDexKitHooksTypeBasedDiscoveryAndWeKitPanelPolicy() {
        val hook = source("hook/ChatInputGlassHooks.kt")
        for (token in listOf("usingEqStrings(*strings)", "initSmileyBtn", "getV2TBtnLayout",
            "ChatFooterBottom", "WeImageButton", "SnsCommentFooter", "switchPanel", "refreshBottomHeight",
            "scrollContentTo", "enterKeyboardState", "determineExtent", "updateFullScreenEdtLayoutHeight",
            "reparentPanel", "View.GONE", "View.VISIBLE", "setPortHeighPx", "onViewDetachedFromWindow",
            "chat_input_glass_enabled", "HookHealth.KEY_CHAT_INPUT_GLASS")) assertTrue(token, hook.contains(token))
        assertTrue(hook.contains("ChatInputGlassPolicy.locate(candidates)"))
        assertTrue(hook.contains("Mutation(view)") && hook.contains("restoreFooter"))
        assertTrue(hook.contains("setBackgroundColor(Color.TRANSPARENT)"))
        assertTrue(hook.contains("SIDE_MARGIN_DP = 12f"))
        assertTrue(hook.contains("BOTTOM_GAP_DP = 8f"))
        assertTrue(hook.contains("DEFAULT_RADIUS_DP = 24f"))
        assertTrue(hook.contains("ELEVATION_DP = 4f"))
        assertTrue(source("hook/MessageSniffer.kt").contains("ChatInputGlassHooks.install(bridge, loader)"))
    }

    @Test fun settingsSnapshotAndSessionRouteDefaultOffAndNotifyTheHostImmediately() {
        val provider = source("core/SettingsProvider.kt")
        val sync = source("core/SettingsSync.kt")
        val prefs = source("core/ModulePrefs.kt")
        val session = source("core/SettingsSession.kt")
        val activity = source("MainActivity.kt")
        assertTrue(provider.contains("putBoolean(ChatInputGlassSettingCodec.key, ChatInputGlassSettingCodec.encode("))
        assertTrue(provider.contains("prefs.getBoolean(ChatInputGlassSettingCodec.key, false)"))
        assertTrue(sync.contains("chatInputGlassEnabled = ChatInputGlassSettingCodec.decode("))
        assertTrue(sync.contains("bundle.get(ChatInputGlassSettingCodec.key)"))
        assertTrue(prefs.contains("const val KEY_CHAT_INPUT_GLASS_ENABLED = \"chat_input_glass_enabled\""))
        assertTrue(prefs.contains("ChatInputGlassHooks.refreshAttached()"))
        assertTrue(session.contains("chatInputGlassEnabled: Boolean = false"))
        assertTrue(session.contains("onChatInputGlassChanged()"))
        assertTrue(activity.contains("SettingsProvider.save(this) { putBoolean(ModulePrefs.KEY_CHAT_INPUT_GLASS_ENABLED, value) }"))
    }

    @Test fun glasmioGpuIsLocalApiGatedAndCpuFallbackIsTargetSizedAndEventDriven() {
        val binding = source("glass/glasmio/GlasmioGlassBinding.kt")
        val gpu = source("glass/GpuGlassBackdrop.kt")
        val drawable = source("glass/glasmio/GlasmioGlassDrawable.kt")
        assertTrue(binding.contains("GlasmioBackendPolicy.useGpu(android.os.Build.VERSION.SDK_INT, target.isHardwareAccelerated)"))
        assertTrue(drawable.contains("canvas.isHardwareAccelerated && gpu?.draw(canvas) == true"))
        assertTrue(binding.contains("LiquidGlass.glasmioGpuBackdrop"))
        assertTrue(binding.contains("intervalMs = 600L"))
        assertTrue(gpu.contains("GLASMIO_POSITION_SLACK_DP"))
        assertTrue(gpu.contains("withRegisteredGlassBackgroundsExcluded(source)"))
        assertTrue(gpu.contains("GpuGlassGeometry.compute("))
        assertTrue(gpu.contains("GlasmioGlassRefractionShader"))
        assertTrue(gpu.contains("RenderEffect.createRuntimeShaderEffect(shader, \"content\")"))
        assertTrue(gpu.contains("GlasmioMaterialGeometry.pressBlurDp(pressProgress)"))
        assertTrue(gpu.contains("GlasmioPressGlowShader"))
        assertTrue(source("glass/glasmio/GlasmioPressGlow.kt").contains("nativePressBigMask"))
        assertTrue(gpu.contains("GlasmioEffectChain.chain(blurEffect, requireNotNull(lens).effect)"))
        assertTrue(gpu.contains("withTargetExcluded(source, target)"))
        assertTrue(drawable.contains("private class NativeCanvasShaders"))
        assertTrue(drawable.contains("nativeCasdfHighlight"))
        assertTrue(source("glass/glasmio/GlasmioHighlights.kt").contains("GlasmioNativeInnerShadowMain"))
        assertFalse(gpu.contains("FLAG_BLUR_BEHIND"))
        assertFalse(gpu.contains("setBackgroundBlurRadius"))
        assertFalse(File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .any { it.readText().contains("FLAG_BLUR_BEHIND") })
    }

    @Test fun existingAuraSurfacesAreNotSwitchedToTheNewBackend() {
        assertFalse(source("hook/ReplyDrawerView.kt").contains("Glasmio"))
        assertFalse(source("hook/FrostedAnalysisView.kt").contains("Glasmio"))
        val nav = source("glass/LiquidGlassViews.kt").substringAfter("class LiquidGlassBottomNavigationView")
            .substringBefore("/** Factory shared by app pages")
        assertFalse(nav.contains("Glasmio"))
    }
}
