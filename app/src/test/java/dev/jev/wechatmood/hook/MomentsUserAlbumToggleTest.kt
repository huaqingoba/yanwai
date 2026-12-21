package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsUserAlbumToggleTest {
    @Test fun flutterOverrideOnlyChangesTheSelfAlbumExperiment() {
        assertEquals("0", MomentsUserAlbumToggle.overrideFlutterSelfPage("clicfg_sns_flutter_self_page", "1"))
        assertEquals("0", MomentsUserAlbumToggle.overrideFlutterSelfPage("clicfg_sns_flutter_self_page", null))
        assertEquals("1", MomentsUserAlbumToggle.overrideFlutterSelfPage("clicfg_other", "1"))
        assertEquals(null, MomentsUserAlbumToggle.overrideFlutterSelfPage("clicfg_other", null))
    }

    @Test fun repeatedClicksEnableThenDisableCachedPosts() {
        val enabled = MomentsUserAlbumToggle.nextEnabled(false)
        assertTrue(enabled)
        assertFalse(MomentsUserAlbumToggle.nextEnabled(enabled))
    }

    @Test fun disabledMenuOffersToShowCachedPostsAndUsesInkInBothThemes() {
        val light = MomentsUserAlbumToggle.MenuState(enabled = false, darkTheme = false)
        val dark = light.copy(darkTheme = true)
        assertEquals("显示本地缓存和已删除朋友圈", light.description)
        assertEquals(light.description, dark.description)
        assertEquals(MomentsGlassPalette.LIGHT_INK, light.iconTint)
        assertEquals(MomentsGlassPalette.DARK_INK, dark.iconTint)
    }

    @Test fun enabledMenuOffersToHideCachedPostsAndUsesAccentInBothThemes() {
        val light = MomentsUserAlbumToggle.MenuState(enabled = true, darkTheme = false)
        val dark = light.copy(darkTheme = true)
        assertEquals("已显示本地缓存和已删除（点击隐藏）", light.description)
        assertEquals(light.description, dark.description)
        assertEquals(MomentsGlassPalette.LIGHT_ACCENT, light.iconTint)
        assertEquals(MomentsGlassPalette.DARK_ACCENT, dark.iconTint)
    }

    @Test fun toastDescribesTheSavedState() {
        assertEquals("已显示本地缓存和已删除朋友圈", MomentsUserAlbumToggle.toastText(true))
        assertEquals("已隐藏本地缓存和已删除朋友圈", MomentsUserAlbumToggle.toastText(false))
    }

    @Test fun missingOrUntrackedMenuItemIsInstalled() {
        val state = MomentsUserAlbumToggle.MenuState(enabled = false, darkTheme = false)
        assertTrue(MomentsUserAlbumToggle.needsMenuUpdate(false, null, state))
        assertTrue(MomentsUserAlbumToggle.needsMenuUpdate(false, state, state))
        assertTrue(MomentsUserAlbumToggle.needsMenuUpdate(true, null, state))
    }

    @Test fun resumeReusesStableMenuButUpdatesAfterPreferenceOrThemeChanges() {
        val previous = MomentsUserAlbumToggle.MenuState(enabled = false, darkTheme = false)
        assertFalse(MomentsUserAlbumToggle.needsMenuUpdate(true, previous, previous.copy()))
        assertTrue(MomentsUserAlbumToggle.needsMenuUpdate(true, previous, previous.copy(enabled = true)))
        assertTrue(MomentsUserAlbumToggle.needsMenuUpdate(true, previous, previous.copy(darkTheme = true)))
        val enabled = previous.copy(enabled = true)
        assertTrue(MomentsUserAlbumToggle.needsMenuUpdate(true, enabled, previous))
    }
}
