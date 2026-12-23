package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.PanelOpacity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplyAppearanceWeatherWiringTest {
    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name").readText()

    @Test fun drawerSurfaceAndSliderUsePanelOpacityAndSaveCallbacks() {
        assertEquals(45, PanelOpacity.DEFAULT)
        val view = source("hook/ReplyDrawerView.kt")
        val controller = source("hook/ReplyDrawerController.kt")
        val drawable = source("glass/LiquidGlassDrawable.kt")
        assertTrue(view.contains("tintAlpha = PanelOpacity.fraction(ModulePrefs.panelOpacity)"))
        assertTrue(view.contains("border = theme.border, liquidLens = true"))
        assertTrue(view.contains("fun applyPanelOpacity(percent: Int)"))
        assertTrue(view.contains("tag = \"more_panel_opacity\""))
        assertTrue(view.contains("min = PanelOpacity.MIN"))
        assertTrue(view.contains("max = PanelOpacity.MAX"))
        assertTrue(view.contains("keyProgressIncrement = PanelOpacity.STEP"))
        assertTrue(controller.contains("onPanelOpacityPreview"))
        assertTrue(controller.contains("onPanelOpacityCommit"))
        assertTrue(controller.contains("SettingsTransport.call(activity, \"panel_opacity_put\""))
        assertTrue(drawable.contains("fun setTintAlpha(value: Float)"))
        assertTrue(drawable.contains("gradient = null"))
    }

    @Test fun weatherRefreshIsCatalogedAndUsesStatusMinutesAndForcedRefresh() {
        val catalog = source("hook/ReplyMorePageCatalog.kt")
        val row = source("hook/ReplyWeatherRow.kt")
        val bridge = source("core/ReplyWeatherBridge.kt")
        val environment = source("core/ReplyEnvironment.kt")
        assertTrue(catalog.contains("WEATHER(\"天气\")"))
        assertTrue(catalog.contains("Entry(Item.WEATHER_REFRESH, Group.WEATHER, moments = false)"))
        assertTrue(row.contains("refreshAfterStatus = true"))
        assertTrue(row.contains("force = true"))
        assertTrue(row.contains("it.refreshMinutes * 60_000L"))
        assertTrue(row.contains("removeCallbacks(autoRefresh)"))
        assertTrue(bridge.contains("putInt(\"refresh_minutes\""))
        assertTrue(bridge.contains("getBoolean(\"force\") == true"))
        assertTrue(environment.contains("suspend fun refresh(ctx: Context, requireWeather: Boolean = false, force: Boolean = false)"))
        assertTrue(environment.contains("!force && cached != null"))
    }

    @Test fun chatAntiRecallSettingsUseTheDrawerCatalogAndProviderWriteRoute() {
        val catalog = source("hook/ReplyMorePageCatalog.kt")
        val view = source("hook/ReplyDrawerView.kt")
        val controller = source("hook/ReplyDrawerController.kt")
        val provider = source("core/SettingsProvider.kt")
        val route = source("core/SettingsTransportRoute.kt")
        assertTrue(catalog.contains("CHAT_ANTI_RECALL(\"聊天防撤回\")"))
        assertTrue(catalog.contains("Entry(Item.CHAT_ANTI_RECALL, Group.CHAT_ANTI_RECALL, chat = true, moments = false)"))
        assertTrue(view.contains("tag = \"chat_anti_recall_badge\""))
        assertTrue(view.contains("add(chatAntiRecallSwitch, dp(2))"))
        assertTrue(view.contains("add(chatAntiRecallOutgoingSwitch, dp(2))"))
        assertTrue(controller.contains("SettingsTransport.call(activity, \"chat_anti_recall_put\""))
        assertTrue(controller.contains("聊天防撤回设置保存失败，请重试"))
        assertTrue(provider.contains("\"chat_anti_recall_put\" -> saveChatAntiRecallSetting"))
        assertTrue(provider.contains("ChatAntiRecallSettings.badge"))
        assertTrue(route.contains("\"chat_anti_recall_put\""))
    }

    @Test fun panelOpacityAndCardOpacityShareTheSameSaveAndPreviewFlow() {
        val main = source("MainActivity.kt")
        val provider = source("core/SettingsProvider.kt")
        val controller = source("hook/ReplyDrawerController.kt")
        val module = source("core/ModulePrefs.kt")
        assertTrue(main.contains("putInt(PanelOpacity.KEY, PanelOpacity.normalize(value))"))
        assertTrue(provider.contains("putInt(CardOpacity.KEY, value)"))
        assertTrue(module.contains("MomentsInlineAnalysisCard.refreshVisibleOpacity"))
        assertTrue(controller.contains("applyCardOpacity(value, preview = true)"))
        assertTrue(controller.contains("MomentsInlineAnalysisCard.refreshVisibleOpacity(percent, palette, preview)"))
    }

    @Test fun replyDrawerUsesLocalGpuGlassAndKeepsTheGlassDecorationAndCpuFallback() {
        val controller = source("hook/ReplyDrawerController.kt")
        val view = source("hook/ReplyDrawerView.kt")
        val drawable = source("glass/LiquidGlassDrawable.kt")
        val binding = source("glass/LiveGlassBackdropBinding.kt")
        val forbidden = listOf(
            "setBackground" + "BlurRadius", "FLAG_" + "BLUR_BEHIND", "isCrossWindow" + "BlurEnabled",
            "set" + "BlurBehindRadius", "addCrossWindow" + "BlurEnabledListener",
            "removeCrossWindow" + "BlurEnabledListener", "GLASS_" + "SYSTEM_" + "BLUR",
        )
        forbidden.forEach { token ->
            assertFalse("Production must not wire $token", listOf(controller, view, drawable, binding).any { it.contains(token) })
        }
        assertFalse(controller.contains("0.18f"))
        assertTrue(controller.contains("setDimAmount(0.32f)"))
        assertTrue(controller.contains("ContextThemeWrapper(activity"))
        assertTrue(controller.contains("Theme_Material_Panel"))
        assertTrue(controller.contains("Theme_Material_Light_Panel"))
        assertTrue(view.contains("liquidLens = true"))
        assertTrue(view.contains("LiquidGlass.gpuBackdrop("))
        assertTrue(view.contains("intervalMs = 300L"))
        assertTrue(view.contains("fun refreshBackdropVisibility()"))
        assertTrue(drawable.contains("if (gpuBackdrop != null) return null"))
        assertTrue(drawable.contains("hasBackdrop || gpuBackdrop != null"))
        assertTrue(binding.contains("fun setSuspended(suspended: Boolean)"))
        assertTrue(binding.contains("drawableReference.get()?.setBackdrop(null)"))
        assertTrue(binding.contains("worker?.shutdown()"))

        assertTrue(controller.contains("drawer.refreshBackdropVisibility()"))
    }
}
