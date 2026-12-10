package dev.jev.wechatmood.hook

import android.content.res.Configuration
import org.junit.Assert.assertEquals
import org.junit.Test

class AppDialogPaletteTest {
    @Test fun reopenedDialogFollowsHostNightMode() {
        val type = Configuration.UI_MODE_TYPE_NORMAL
        for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES, Configuration.UI_MODE_NIGHT_NO)) {
            val palette = ReplyPalette(type or night)
            val dark = night == Configuration.UI_MODE_NIGHT_YES
            assertEquals(if (dark) 0xFF26282C.toInt() else 0xFFFFFFFF.toInt(), palette.dialogSurface)
            assertEquals(if (dark) 0xFF34493E.toInt() else 0xFFD6E0DB.toInt(), palette.border)
            assertEquals(if (dark) 0xFFE1EEE6.toInt() else 0xFF182B24.toInt(), palette.ink)
            assertEquals(if (dark) 0xFFA6B9AF.toInt() else 0xFF586B62.toInt(), palette.muted)
        }
    }

    @Test fun regularAndDestructiveActionsUseReplyThemeColors() {
        for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val palette = ReplyPalette(mode)
            assertEquals(palette.accent, palette.dialogButtonColor(destructive = false))
            assertEquals(palette.error, palette.dialogButtonColor(destructive = true))
            val dark = mode == Configuration.UI_MODE_NIGHT_YES
            assertEquals(if (dark) 0xFF8CD7C0.toInt() else 0xFF20685C.toInt(), palette.accent)
            assertEquals(if (dark) 0xFFFFB1B7.toInt() else 0xFFA32F39.toInt(), palette.error)
        }
    }
}
