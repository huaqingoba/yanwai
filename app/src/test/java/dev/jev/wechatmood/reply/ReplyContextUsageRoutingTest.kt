package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.ReplyContextUsage
import dev.jev.wechatmood.memory.MemoryTurn
import org.junit.Assert.*
import org.junit.Test

class ReplyContextUsageRoutingTest {
    @Test fun replyOnlyRoutesStyleAndProfileButAnalysisOnlyDoesNot() {
        for (usage in ReplyContextUsage.entries) {
            val personal = if (usage.includesReply()) "专属口吻" else ""
            val general = if (usage.includesReply()) "通用口吻" else ""
            val prompt = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND,
                personalStyle = personal, generalStyle = general)
            assertEquals(usage.includesReply(), prompt.contains("【我的口吻"))
            assertEquals(usage.includesReply(), prompt.contains("专属口吻") || prompt.contains("通用口吻"))
        }
        assertTrue(ReplyContextUsage.REPLY.includesReply())
        assertFalse(ReplyContextUsage.REPLY.includesAnalysis())
        assertFalse(ReplyContextUsage.ANALYSIS.includesReply())
        assertTrue(ReplyContextUsage.ANALYSIS.includesAnalysis())
    }

    @Test fun replySelectionDropsBothMaterialsForAnalysisOnlyAndNone() {
        val archive = MemoryTurn(emptyList(), emptyList())
        for (styleUsage in ReplyContextUsage.entries) for (profileUsage in ReplyContextUsage.entries) {
            val routed = ReplyContextUsage.routeReply(styleUsage, profileUsage, "专属口吻", "通用口吻", archive)
            assertEquals(styleUsage.includesReply(), routed.personalStyle.isNotBlank())
            assertEquals(styleUsage.includesReply(), routed.generalStyle.isNotBlank())
            assertEquals(profileUsage.includesReply(), routed.profile === archive)
        }
    }
}
