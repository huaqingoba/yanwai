package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInputGlassPolicyTest {
    private fun button(x: Float, y: Float = 40f, visible: Boolean = true) =
        ChatInputGlassPolicy.Candidate("com.tencent.mm.ui.widget.imageview.WeImageButton", visible, x, y)

    @Test fun visibleInputControlsAreResolvedByTypeAndVisualLineOrder() {
        val input = ChatInputGlassPolicy.Candidate("android.widget.EditText", true, 160f, 40f, editText = true)
        val roles = ChatInputGlassPolicy.locate(listOf(button(240f), button(40f), button(320f),
            button(400f, visible = false), input))
        assertEquals(40f, roles.voice?.centerX)
        assertEquals(240f, roles.emoji?.centerX)
        assertEquals(320f, roles.plus?.centerX)
        assertEquals(input, roles.input)
    }

    @Test fun hiddenButtonsAreIgnoredAndMissingRolesFailSoftly() {
        val roles = ChatInputGlassPolicy.locate(listOf(button(20f, visible = false),
            ChatInputGlassPolicy.Candidate("android.widget.EditText", false, 0f, 0f, editText = true)))
        assertNull(roles.voice)
        assertNull(roles.emoji)
        assertNull(roles.plus)
        assertNull(roles.input)
    }

    @Test fun hostClassNamesAreVerifiedIndependentlyOfChildOrder() {
        assertTrue(ChatInputGlassPolicy.isChatFooter("com.tencent.mm.pluginsdk.ui.chat.ChatFooter"))
        assertTrue(ChatInputGlassPolicy.isPanel("com.tencent.mm.pluginsdk.ui.chat.ChatFooterBottom"))
        assertTrue(ChatInputGlassPolicy.isCommentFooter("com.tencent.mm.plugin.sns.ui.SnsCommentFooter"))
    }
}
