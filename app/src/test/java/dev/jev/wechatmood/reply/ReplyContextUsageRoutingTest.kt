package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.ReplyContextScope
import dev.jev.wechatmood.core.ReplyContextSwitches
import dev.jev.wechatmood.memory.MemoryTurn
import org.junit.Assert.*
import org.junit.Test

class ReplyContextUsageRoutingTest {
    @Test fun replyPromptIncludesStyleOnlyForTheSelectedReplyScope() {
        val style = ReplyContextSwitches.of(setOf(ReplyContextScope.CHAT_REPLY))
        val chat = ReplyContextSwitches.routeReply(style, ReplyContextSwitches.NONE,
            ReplyContextScope.CHAT_REPLY, "专属口吻", "通用口吻", null)
        val moments = ReplyContextSwitches.routeReply(style, ReplyContextSwitches.NONE,
            ReplyContextScope.MOMENTS_REPLY, "专属口吻", "通用口吻", null)
        val chatPrompt = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND,
            personalStyle = chat.personalStyle, generalStyle = chat.generalStyle)
        val momentsPrompt = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND,
            personalStyle = moments.personalStyle, generalStyle = moments.generalStyle)

        assertTrue(chatPrompt.contains("【我的口吻"))
        assertTrue(chatPrompt.contains("专属口吻"))
        assertFalse(momentsPrompt.contains("【我的口吻"))
        assertFalse(momentsPrompt.contains("专属口吻") || momentsPrompt.contains("通用口吻"))
    }

    @Test fun replySelectionRoutesStyleAndProfileIndependentlyForAllScopes() {
        val archive = MemoryTurn(emptyList(), emptyList())
        val all = ReplyContextScope.entries.toSet()
        for (styleMask in 0 until (1 shl all.size)) for (profileMask in 0 until (1 shl all.size)) {
            val style = ReplyContextSwitches.of(ReplyContextScope.entries.filterIndexed { index, _ ->
                styleMask and (1 shl index) != 0
            })
            val profile = ReplyContextSwitches.of(ReplyContextScope.entries.filterIndexed { index, _ ->
                profileMask and (1 shl index) != 0
            })
            for (scope in ReplyContextScope.entries) {
                val routed = ReplyContextSwitches.routeReply(style, profile, scope,
                    "专属口吻", "通用口吻", archive)
                assertEquals(style.includes(scope), routed.personalStyle.isNotBlank())
                assertEquals(style.includes(scope), routed.generalStyle.isNotBlank())
                assertEquals(profile.includes(scope), routed.profile === archive)
            }
        }
    }
}
