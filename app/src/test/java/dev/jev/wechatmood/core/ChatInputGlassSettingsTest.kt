package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatInputGlassSettingsTest {
    @Test fun settingDefaultsOffAndStrictSnapshotCodecPreservesBothValues() {
        assertEquals("chat_input_glass_enabled", ChatInputGlassSettingCodec.key)
        assertFalse(ChatInputGlassSettingCodec.decode(null))
        assertFalse(ChatInputGlassSettingCodec.decode("true"))
        assertFalse(ChatInputGlassSettingCodec.decode(false))
        assertTrue(ChatInputGlassSettingCodec.decode(true))
        assertFalse(ChatInputGlassSettingCodec.decode(ChatInputGlassSettingCodec.encode(false)))
        assertTrue(ChatInputGlassSettingCodec.decode(ChatInputGlassSettingCodec.encode(true)))

        val sync = File("src/main/java/dev/jev/wechatmood/core/SettingsSync.kt").readText()
        val provider = File("src/main/java/dev/jev/wechatmood/core/SettingsProvider.kt").readText()
        assertTrue(sync.contains("ChatInputGlassSettingCodec.decode("))
        assertTrue(sync.contains("bundle.get(ChatInputGlassSettingCodec.key)"))
        assertTrue(provider.contains("ChatInputGlassSettingCodec.encode("))
        assertTrue(provider.contains("prefs.getBoolean(ChatInputGlassSettingCodec.key, false)"))
    }

    @Test fun settingSnapshotAndRuntimeAdoptionNotifyOnlyWhenItsValueChanges() {
        val session = SettingsSession()
        var changed = 0
        session.onChatInputGlassChanged = { changed++ }
        fun settings(enabled: Boolean) = RuntimeSettings(revision = 0, exploreMode = false,
            generation = "installation", chatInputGlassEnabled = enabled)
        assertEquals(SettingsAcceptance.ADOPTED, session.accept(settings(false)))
        assertEquals(1, changed)
        assertEquals(SettingsAcceptance.ADOPTED, session.accept(settings(true)))
        assertTrue(session.current!!.chatInputGlassEnabled)
        assertEquals(2, changed)
        assertEquals(SettingsAcceptance.ADOPTED, session.accept(settings(true)))
        assertEquals(2, changed)
        assertEquals(SettingsAcceptance.ADOPTED, session.accept(settings(false)))
        assertFalse(session.current!!.chatInputGlassEnabled)
        assertEquals(3, changed)
    }
}
