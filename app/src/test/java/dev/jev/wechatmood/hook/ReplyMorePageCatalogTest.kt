package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class ReplyMorePageCatalogTest {
    @Test fun groupsFollowTheIntendedReadingOrderAndThinkingControlsStayWithTheirTask() {
        assertEquals(listOf("找聊天内容", "聊天分析", "聊天防撤回", "回复设置", "整理与报告", "话术库", "口吻与档案", "朋友圈", "天气", "分析缓存与历史", "本机数据 / 工具"),
            ReplyMorePageCatalog.Group.entries.map { it.title })
        val placement = ReplyMorePageCatalog.entries.associate { it.item to it.group }
        assertEquals(ReplyMorePageCatalog.Group.CHAT_ANALYSIS, placement.getValue(ReplyMorePageCatalog.Item.ANALYSIS_EFFORT))
        listOf(ReplyMorePageCatalog.Item.CHAT_ANTI_RECALL, ReplyMorePageCatalog.Item.CHAT_ANTI_RECALL_OUTGOING,
            ReplyMorePageCatalog.Item.CHAT_ANTI_RECALL_BADGE).forEach {
            assertEquals(ReplyMorePageCatalog.Group.CHAT_ANTI_RECALL, placement.getValue(it))
        }
        assertEquals(ReplyMorePageCatalog.Group.REPLY_SETTINGS, placement.getValue(ReplyMorePageCatalog.Item.REPLY_EFFORT))
        assertEquals(ReplyMorePageCatalog.Group.ORGANIZE, placement.getValue(ReplyMorePageCatalog.Item.MEMORY_EFFORT))
        assertNotEquals(ReplyMorePageCatalog.Group.REPLY_SETTINGS, placement.getValue(ReplyMorePageCatalog.Item.MEMORY_EFFORT))
    }

    @Test fun analysisCacheActionsStayTogetherWithConversationClearOnlyInChat() {
        val expected = listOf(ReplyMorePageCatalog.Item.CACHE_CAPACITY, ReplyMorePageCatalog.Item.HISTORY_CAPACITY, ReplyMorePageCatalog.Item.CACHE_CLEAR_OLDER,
            ReplyMorePageCatalog.Item.CACHE_KEEP_NEWEST, ReplyMorePageCatalog.Item.CACHE_CLEAR_NEWEST,
            ReplyMorePageCatalog.Item.CLEAR_CONVERSATION, ReplyMorePageCatalog.Item.CLEAR_ANALYSIS_CACHE)
        for (momentsOnly in listOf(false, true)) {
            val visible = ReplyMorePageCatalog.visible(momentsOnly)
            assertEquals(if (momentsOnly) expected - ReplyMorePageCatalog.Item.CLEAR_CONVERSATION else expected,
                visible.filter { it.group == ReplyMorePageCatalog.Group.ANALYSIS_CACHE }.map { it.item })
            assertEquals(visible.map { it.item }.distinct().size, visible.size)
            assertEquals(visible.map { it.group }.distinct().sortedBy { it.ordinal }, visible.map { it.group }.distinct())
        }
        assertEquals(listOf(ReplyMorePageCatalog.Item.RESET, ReplyMorePageCatalog.Item.COPY_DIAGNOSTICS,
            ReplyMorePageCatalog.Item.EXPORT_DIAGNOSTICS, ReplyMorePageCatalog.Item.DATA_TOOLS),
            ReplyMorePageCatalog.entries.filter { it.group == ReplyMorePageCatalog.Group.LOCAL_TOOLS }.map { it.item })
        assertEquals(ReplyMorePageCatalog.Item.entries.toSet(), ReplyMorePageCatalog.entries.map { it.item }.toSet())
    }

    @Test fun momentsAndLearningControlsArePlacedAndFilteredByMode() {
        val placement = ReplyMorePageCatalog.entries.associate { it.item to it.group }
        listOf(ReplyMorePageCatalog.Item.MOMENTS_ANTI_DELETE, ReplyMorePageCatalog.Item.MOMENTS_SHOW_CACHED,
            ReplyMorePageCatalog.Item.MOMENTS_LOCATION, ReplyMorePageCatalog.Item.MOMENTS_DENSITY).forEach {
            assertEquals(it.name, ReplyMorePageCatalog.Group.MOMENTS, placement.getValue(it))
        }
        assertEquals(ReplyMorePageCatalog.Group.REPLY_SETTINGS, placement.getValue(ReplyMorePageCatalog.Item.MOMENTS_LENGTH))
        assertEquals(ReplyMorePageCatalog.Group.REPLY_SETTINGS, placement.getValue(ReplyMorePageCatalog.Item.MOMENTS_TONE))
        assertEquals(ReplyMorePageCatalog.Group.LEARNING, placement.getValue(ReplyMorePageCatalog.Item.LEARNING_ENABLED))
        assertEquals(ReplyMorePageCatalog.Group.LEARNING, placement.getValue(ReplyMorePageCatalog.Item.STYLE_USAGE))
        assertEquals(ReplyMorePageCatalog.Group.LEARNING, placement.getValue(ReplyMorePageCatalog.Item.PROFILE_USAGE))
        assertEquals(ReplyMorePageCatalog.Group.WEATHER, placement.getValue(ReplyMorePageCatalog.Item.WEATHER_REFRESH))

        val chat = ReplyMorePageCatalog.visible(momentsOnly = false).mapTo(linkedSetOf()) { it.item }
        val moments = ReplyMorePageCatalog.visible(momentsOnly = true).mapTo(linkedSetOf()) { it.item }
        assertTrue(ReplyMorePageCatalog.Item.SEARCH in chat)
        assertFalse(ReplyMorePageCatalog.Item.SEARCH in moments)
        assertTrue(ReplyMorePageCatalog.Item.ANALYSIS_IMAGE in moments)
        assertTrue(ReplyMorePageCatalog.Item.ANALYSIS_EMOJI in moments)
        assertFalse(ReplyMorePageCatalog.Item.ANALYSIS_CONTEXT in moments)
        assertTrue(ReplyMorePageCatalog.Item.ANALYSIS_EFFORT in moments)
        assertTrue(ReplyMorePageCatalog.Item.CHAT_ANTI_RECALL in chat)
        assertTrue(ReplyMorePageCatalog.Item.CHAT_ANTI_RECALL_OUTGOING in chat)
        assertTrue(ReplyMorePageCatalog.Item.CHAT_ANTI_RECALL_BADGE in chat)
        assertFalse(ReplyMorePageCatalog.Item.CHAT_ANTI_RECALL in moments)
        assertFalse(ReplyMorePageCatalog.Item.CHAT_ANTI_RECALL_OUTGOING in moments)
        assertFalse(ReplyMorePageCatalog.Item.CHAT_ANTI_RECALL_BADGE in moments)
        assertTrue(ReplyMorePageCatalog.Item.MOMENTS_LOCATION in chat && ReplyMorePageCatalog.Item.MOMENTS_LOCATION in moments)
        assertTrue(ReplyMorePageCatalog.Item.MOMENTS_LENGTH in moments && ReplyMorePageCatalog.Item.MOMENTS_LENGTH !in chat)
        assertTrue(ReplyMorePageCatalog.Item.MOMENTS_DENSITY in moments && ReplyMorePageCatalog.Item.MOMENTS_DENSITY !in chat)
        assertFalse(ReplyMorePageCatalog.entries.any { it.item.name.contains("OPACITY") })
        assertFalse(ReplyMorePageCatalog.Group.entries.any { it.name == "APPEARANCE" })
        assertTrue(ReplyMorePageCatalog.Item.WEATHER_REFRESH in chat && ReplyMorePageCatalog.Item.WEATHER_REFRESH !in moments)
        assertTrue(ReplyMorePageCatalog.Item.RESET in chat && ReplyMorePageCatalog.Item.RESET in moments)
        assertTrue(ReplyMorePageCatalog.Item.CLEAR_ANALYSIS_CACHE in chat && ReplyMorePageCatalog.Item.CLEAR_ANALYSIS_CACHE in moments)
        assertTrue(ReplyMorePageCatalog.Item.COPY_DIAGNOSTICS in chat && ReplyMorePageCatalog.Item.EXPORT_DIAGNOSTICS in moments)
    }
}
