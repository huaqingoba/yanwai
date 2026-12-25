package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplyAppearanceWeatherWiringTest {
    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name").readText()

    @Test fun drawerSurfaceUsesTheGlobalPanelStyleAndLegacyOpacitySettingsAreGone() {
        val view = source("hook/ReplyDrawerView.kt")
        val controller = source("hook/ReplyDrawerController.kt")
        val provider = source("core/SettingsProvider.kt")
        assertTrue(view.contains("body.background = panelBackground(value)"))
        assertTrue(view.contains("value.surfaceAlpha"))
        assertTrue(view.contains("window.setBackgroundBlurRadius(radius)"))
        assertTrue(view.contains("PANEL_BLUR_APPLY"))
        assertTrue(provider.contains("\"panel_style_put\" -> savePanelStyleSetting"))
        for (code in listOf(view, controller, provider)) {
            assertFalse(code.contains("PanelOpacity"))
            assertFalse(code.contains("panel_opacity_put"))
            assertFalse(code.contains("panelOpacity"))
        }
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

    @Test fun cardPaletteRemainsIndependentAndPanelStyleRefreshesMountedSurfaces() {
        val session = source("core/SettingsSession.kt")
        val module = source("core/ModulePrefs.kt")
        assertTrue(session.contains("onCardPaletteChanged"))
        assertFalse(session.contains("cardOpacity"))
        assertFalse(session.contains("panelOpacity"))
        assertTrue(module.contains("BubbleDecorator.updatePalette("))
        assertTrue(module.contains("MomentsInlineAnalysisCard.refreshVisiblePalette("))
        assertTrue(session.contains("onPanelStyleChanged"))
        assertTrue(module.contains("ReplyDrawerView.refreshOpenPanels()"))
        assertTrue(module.contains("FrostedAnalysisView.refreshAttachedPanels()"))
    }

    @Test fun replyDrawerUsesWindowBlurAndKeepsItsWindowTransparent() {
        val controller = source("hook/ReplyDrawerController.kt")
        val view = source("hook/ReplyDrawerView.kt")
        assertTrue(controller.contains("window.window?.let(drawer::bindPanelWindow)"))
        assertTrue(view.contains("window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)"))
        assertTrue(view.contains("window.setDimAmount(0f)"))
        assertTrue(view.contains("if (Build.VERSION.SDK_INT < 31)"))
        assertTrue(view.contains("window.setBackgroundBlurRadius(radius)"))
        assertTrue(view.contains("PANEL_BLUR_APPLY"))
        assertTrue(view.contains("fun refreshOpenPanels()"))
        assertFalse(view.contains("recordSource"))
    }
}
