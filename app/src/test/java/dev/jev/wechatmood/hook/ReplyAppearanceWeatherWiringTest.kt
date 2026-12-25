package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplyAppearanceWeatherWiringTest {
    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name").readText()

    @Test fun drawerKeepsItsOutlineTransparentAndLegacyOpacitySettingsAreGone() {
        val view = source("hook/ReplyDrawerView.kt")
        val controller = source("hook/ReplyDrawerController.kt")
        val provider = source("core/SettingsProvider.kt")
        assertTrue(view.contains("body.background = panelBackground()"))
        assertFalse(view.contains("value.surfaceAlpha"))
        assertTrue(view.contains("window.setBackgroundBlurRadius(radius)"))
        assertTrue(view.contains("PANEL_BLUR_APPLY"))
        assertTrue(provider.contains("\"panel_style_put\" -> savePanelStyleSetting"))
        for (code in listOf(view, controller, provider)) {
            assertFalse(code.contains("PanelOpacity"))
            assertFalse(code.contains("panel_opacity_put"))
            assertFalse(code.contains("panelOpacity"))
        }
    }

    @Test fun applyPanelStyleUsesOnlyRoundedWindowBackgroundBlurAndDiagnostics() {
        val view = source("hook/ReplyDrawerView.kt")
        val apply = view.substringAfter("    fun applyPanelStyle() {").substringBefore("    private fun panelBackground()")
        assertTrue(apply.contains("val value = ModulePrefs.panelStyle.normalized"))
        assertTrue(apply.contains("if (!fullscreen) body.background = panelBackground()"))
        for (call in listOf("value.windowBlurRadiusPx(density, maximum)",
            "attributes.setBlurBehindRadius(0)", "FLAG_BLUR_BEHIND.inv()",
            "window.setFormat(PixelFormat.TRANSLUCENT)", "window.attributes = attributes",
            "window.setBackgroundBlurRadius(radius)", "blurScope=rounded-window-background", "maskRadiusDp=24", "PANEL_BLUR_APPLY"))
            assertTrue("Missing blur application: $call", apply.contains(call))
        assertFalse(apply.contains("window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)"))
        assertFalse(apply.contains("attributes.setBlurBehindRadius(radius)"))
        assertFalse(apply.contains("surfaceAlpha"))
    }

    @Test fun panelHeadersWeatherAndFilterChipsAvoidLargeOpaqueBlocks() {
        val view = source("hook/ReplyDrawerView.kt")
        val background = Regex("\\b(background\\s*=|setBackground\\w*\\s*\\()")
        for (declaration in listOf("val home = LinearLayout(activity)", "val scroll = ScrollView(activity)",
            "val results = LinearLayout(activity)", "mainPageContainer = LinearLayout(activity)")) {
            assertTrue(declaration, view.contains(declaration))
            assertFalse(declaration, background.containsMatchIn(view.substringAfter(declaration).substringBefore('}')))
        }
        for (name in listOf("ReplyPageHost", "ReplyHomePager", "ReplyReportHeading"))
            assertFalse(name, background.containsMatchIn(source("hook/$name.kt")))
        assertTrue(source("hook/ReplyReportHeading.kt").contains("theme.action(text, quiet = true"))
        val weather = source("hook/ReplyWeatherRow.kt")
        assertTrue(weather.contains("theme.shape(Color.TRANSPARENT, 10, PanelColor.alpha(theme.border, 0x99 / 255f)"))
        assertFalse(weather.contains("theme.shape(theme.card, 10)"))
        assertTrue(view.contains("background = theme.shape(Color.TRANSPARENT, 12, theme.border)"))
        val editor = source("ui/ContactEditorUi.kt")
        assertTrue(editor.contains("else Color.TRANSPARENT"))
        assertTrue(editor.contains("PanelColor.alpha(theme.soft, 0x99 / 255f)"))
        assertTrue(source("hook/ReplyTheme.kt").contains("shape(if (primary) accent else if (quiet) Color.TRANSPARENT else card"))
        assertTrue(view.contains("private fun line() = View(activity).apply { setBackgroundColor(theme.border) }"))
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
