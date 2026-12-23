package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplyAppearanceWeatherWiringTest {
    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name").readText()

    @Test fun drawerSurfaceUsesGlassMaterialAndLegacyOpacitySettingsAreGone() {
        val view = source("hook/ReplyDrawerView.kt")
        val controller = source("hook/ReplyDrawerController.kt")
        val drawable = source("glass/LiquidGlassDrawable.kt")
        val provider = source("core/SettingsProvider.kt")
        assertTrue(view.contains("tintAlpha = GlassMaterial.DIALOG_TINT_ALPHA"))
        assertTrue(view.contains("border = theme.border, liquidLens = true"))
        for (code in listOf(view, controller, provider, drawable)) {
            assertFalse(code.contains("PanelOpacity"))
            assertFalse(code.contains("panel_opacity_put"))
            assertFalse(code.contains("panelOpacity"))
        }
        assertTrue(drawable.contains("GlassTintPolicy.alpha("))
        assertTrue(drawable.contains("gpuBackdrop?.refreshMaterial()"))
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

    @Test fun cardPaletteRemainsIndependentAndMaterialUpdatesRefreshMountedSurfaces() {
        val session = source("core/SettingsSession.kt")
        val module = source("core/ModulePrefs.kt")
        assertTrue(session.contains("onCardPaletteChanged"))
        assertFalse(session.contains("cardOpacity"))
        assertFalse(session.contains("panelOpacity"))
        assertTrue(module.contains("BubbleDecorator.updatePalette("))
        assertTrue(module.contains("MomentsInlineAnalysisCard.refreshVisiblePalette("))
        assertTrue(module.contains("LiquidGlass.refreshAll()"))
        assertTrue(module.contains("FrostedAnalysisView.refreshAttachedMaterials()"))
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
        assertTrue(view.contains("intervalMs = 600L"))
        assertTrue(view.contains("fun refreshBackdropVisibility()"))
        assertTrue(drawable.contains("if (gpuBackdrop != null) return null"))
        assertTrue(drawable.contains("hasBackdrop || gpuBackdrop != null"))
        assertTrue(binding.contains("fun setSuspended(suspended: Boolean)"))
        assertTrue(binding.contains("drawableReference.get()?.setBackdrop(null)"))
        assertTrue(binding.contains("worker?.shutdown()"))

        assertTrue(controller.contains("drawer.refreshBackdropVisibility()"))
    }
}
