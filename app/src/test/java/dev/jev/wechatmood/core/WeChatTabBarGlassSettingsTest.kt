package dev.jev.wechatmood.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatTabBarGlassSettingsTest {
    @Test fun restoredEnabledSnapshotTriggersImmediateRefresh() {
        var refreshes = 0
        val session = SettingsSession()
        session.onWeChatTabBarGlassChanged = { refreshes++ }
        assertEquals(SettingsAcceptance.ADOPTED,
            session.accept(RuntimeSettings(1, false, "installation", wechatTabBarGlassEnabled = true)))
        assertTrue(session.current!!.wechatTabBarGlassEnabled)
        assertEquals(1, refreshes)
    }

    @Test fun settingDefaultsDisabledAndSessionNotifiesOnlyOnChange() {
        val initial = RuntimeSettings(1, false, "installation")
        assertFalse(initial.wechatTabBarGlassEnabled)
        var refreshes = 0
        val session = SettingsSession()
        session.onWeChatTabBarGlassChanged = { refreshes++ }
        assertEquals(SettingsAcceptance.ADOPTED, session.accept(initial))
        val enabled = RuntimeSettings(2, false, "installation", wechatTabBarGlassEnabled = true)
        assertEquals(SettingsAcceptance.ADOPTED, session.accept(enabled))
        assertTrue(session.current!!.wechatTabBarGlassEnabled)
        assertTrue(enabled.withReplyVariants(5).wechatTabBarGlassEnabled)
        assertEquals(1, refreshes)
        assertEquals(SettingsAcceptance.ADOPTED,
            session.accept(RuntimeSettings(3, false, "installation", wechatTabBarGlassEnabled = true)))
        assertEquals(1, refreshes)
        assertEquals(SettingsAcceptance.ADOPTED, session.accept(RuntimeSettings(4, false, "installation")))
        assertFalse(session.current!!.wechatTabBarGlassEnabled)
        assertEquals(2, refreshes)
    }

    @Test fun providerAndSyncPreserveTheDefaultOffWireValueAndUiListener() {
        val provider = File("src/main/java/dev/jev/wechatmood/core/SettingsProvider.kt").readText()
        val sync = File("src/main/java/dev/jev/wechatmood/core/SettingsSync.kt").readText()
        val prefs = File("src/main/java/dev/jev/wechatmood/core/ModulePrefs.kt").readText()
        val session = File("src/main/java/dev/jev/wechatmood/core/SettingsSession.kt").readText()
        val activity = File("src/main/java/dev/jev/wechatmood/MainActivity.kt").readText()
        val layout = File("src/main/res/layout/activity_main.xml").readText()
        val key = "ModulePrefs.KEY_WECHAT_TAB_BAR_GLASS_ENABLED"

        assertTrue(prefs.contains("const val KEY_WECHAT_TAB_BAR_GLASS_ENABLED ="))
        assertTrue(provider.contains("putBoolean($key,"))
        assertTrue(provider.contains("prefs.getBoolean(ModulePrefs.KEY_WECHAT_TAB_BAR_GLASS_ENABLED, false)"))
        assertTrue(sync.contains("wechatTabBarGlassEnabled = bundle.getBoolean($key, false)"))
        assertTrue(session.contains("val wechatTabBarGlassEnabled: Boolean = false"))
        assertTrue(prefs.contains("onWeChatTabBarGlassChanged"))
        assertTrue(activity.contains("switchWeChatTabBarGlass.setOnCheckedChangeListener"))
        assertTrue(activity.contains("save(ModulePrefs.KEY_WECHAT_TAB_BAR_GLASS_ENABLED, value)"))
        assertTrue(layout.contains("微信底栏液态玻璃"))
        assertTrue(layout.contains("默认关闭，保存后即时生效。"))
    }
}
