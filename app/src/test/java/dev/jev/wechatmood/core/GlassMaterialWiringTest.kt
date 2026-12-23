package dev.jev.wechatmood.core

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassMaterialWiringTest {
    @Test fun settingsSnapshotChainAndRuntimeInvalidationAreExplicitlyConnected() {
        val provider = File("src/main/java/dev/jev/wechatmood/core/SettingsProvider.kt").readText()
        val sync = File("src/main/java/dev/jev/wechatmood/core/SettingsSync.kt").readText()
        val session = File("src/main/java/dev/jev/wechatmood/core/SettingsSession.kt").readText()
        val prefs = File("src/main/java/dev/jev/wechatmood/core/ModulePrefs.kt").readText()
        assertTrue(provider.contains("GlassMaterialSettings.read") && provider.contains(".put(this)"))
        assertTrue(sync.contains("glassMaterial = GlassMaterialSettings.read"))
        assertTrue(session.contains("onGlassMaterialChanged"))
        assertTrue(prefs.contains("LiquidGlass.refreshAll()"))
        assertTrue(prefs.contains("FrostedAnalysisView.refreshAttachedMaterials()"))
    }
}
