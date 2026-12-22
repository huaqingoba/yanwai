package dev.jev.wechatmood.hook

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplyAppearanceWeatherWiringTest {
    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name").readText()

    @Test fun drawerSurfaceAndSliderUsePanelOpacityAndSaveCallbacks() {
        val view = source("hook/ReplyDrawerView.kt")
        val controller = source("hook/ReplyDrawerController.kt")
        val drawable = source("glass/LiquidGlassDrawable.kt")
        assertTrue(view.contains("tintAlpha = PanelOpacity.fraction(ModulePrefs.panelOpacity)"))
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
}
