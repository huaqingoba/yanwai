package dev.jev.wechatmood.hook

/** Pure placement contract for the drawer's secondary settings page. */
internal object ReplyMorePageCatalog {
    enum class Group(val title: String) {
        FIND_CHAT("找聊天内容"),
        CHAT_ANALYSIS("聊天分析"),
        CHAT_ANTI_RECALL("聊天防撤回"),
        REPLY_SETTINGS("回复设置"),
        ORGANIZE("整理与报告"),
        PHRASES("话术库"),
        LEARNING("口吻与档案"),
        MOMENTS("朋友圈"),
        WEATHER("天气"),
        ANALYSIS_CACHE("分析缓存与历史"),
        LOCAL_TOOLS("本机数据 / 工具"),
    }

    enum class Item {
        SEARCH, MEMORY_TIMELINE,
        ANALYSIS_IMAGE, ANALYSIS_EMOJI, ANALYSIS_CONTEXT, ANALYSIS_CONTEXT_BEFORE, ANALYSIS_CONTEXT_AFTER,
        ANALYSIS_EFFORT, CHAT_LOCATION,
        CHAT_ANTI_RECALL, CHAT_ANTI_RECALL_OUTGOING, CHAT_ANTI_RECALL_BADGE,
        KNOWLEDGE, VARIANTS, REPLY_EFFORT,
        MEMORY_EFFORT,
        PHRASE_LIBRARY, SAVE_PHRASE, GROUP_ROLES,
        LEARNING_ENABLED, STYLE_USAGE, PROFILE_USAGE,
        MOMENTS_ANTI_DELETE, MOMENTS_SHOW_CACHED, MOMENTS_LOCATION, MOMENTS_LENGTH, MOMENTS_TONE, MOMENTS_DENSITY,
        WEATHER_REFRESH,
        CACHE_CAPACITY, HISTORY_CAPACITY, CACHE_CLEAR_OLDER, CACHE_KEEP_NEWEST, CACHE_CLEAR_NEWEST,
        CLEAR_CONVERSATION, CLEAR_ANALYSIS_CACHE,
        RESET, COPY_DIAGNOSTICS, EXPORT_DIAGNOSTICS, DATA_TOOLS,
    }

    data class Entry(val item: Item, val group: Group, val chat: Boolean = true, val moments: Boolean = true)

    val entries = listOf(
        Entry(Item.SEARCH, Group.FIND_CHAT, moments = false),
        Entry(Item.MEMORY_TIMELINE, Group.FIND_CHAT, moments = false),
        Entry(Item.ANALYSIS_IMAGE, Group.CHAT_ANALYSIS),
        Entry(Item.ANALYSIS_EMOJI, Group.CHAT_ANALYSIS),
        Entry(Item.ANALYSIS_CONTEXT, Group.CHAT_ANALYSIS, moments = false),
        Entry(Item.ANALYSIS_CONTEXT_BEFORE, Group.CHAT_ANALYSIS, moments = false),
        Entry(Item.ANALYSIS_CONTEXT_AFTER, Group.CHAT_ANALYSIS, moments = false),
        Entry(Item.ANALYSIS_EFFORT, Group.CHAT_ANALYSIS),
        Entry(Item.CHAT_LOCATION, Group.CHAT_ANALYSIS, moments = false),
        Entry(Item.CHAT_ANTI_RECALL, Group.CHAT_ANTI_RECALL, chat = true, moments = false),
        Entry(Item.CHAT_ANTI_RECALL_OUTGOING, Group.CHAT_ANTI_RECALL, chat = true, moments = false),
        Entry(Item.CHAT_ANTI_RECALL_BADGE, Group.CHAT_ANTI_RECALL, chat = true, moments = false),
        Entry(Item.KNOWLEDGE, Group.REPLY_SETTINGS, moments = false),
        Entry(Item.VARIANTS, Group.REPLY_SETTINGS, moments = false),
        Entry(Item.REPLY_EFFORT, Group.REPLY_SETTINGS, moments = false),
        Entry(Item.MOMENTS_LENGTH, Group.REPLY_SETTINGS, chat = false),
        Entry(Item.MOMENTS_TONE, Group.REPLY_SETTINGS, chat = false),
        Entry(Item.MEMORY_EFFORT, Group.ORGANIZE, moments = false),
        Entry(Item.PHRASE_LIBRARY, Group.PHRASES, moments = false),
        Entry(Item.SAVE_PHRASE, Group.PHRASES, moments = false),
        Entry(Item.GROUP_ROLES, Group.PHRASES, moments = false),
        Entry(Item.LEARNING_ENABLED, Group.LEARNING),
        Entry(Item.STYLE_USAGE, Group.LEARNING),
        Entry(Item.PROFILE_USAGE, Group.LEARNING),
        Entry(Item.MOMENTS_ANTI_DELETE, Group.MOMENTS),
        Entry(Item.MOMENTS_SHOW_CACHED, Group.MOMENTS),
        Entry(Item.MOMENTS_LOCATION, Group.MOMENTS),
        Entry(Item.MOMENTS_DENSITY, Group.MOMENTS, chat = false),
        Entry(Item.WEATHER_REFRESH, Group.WEATHER, moments = false),
        Entry(Item.CACHE_CAPACITY, Group.ANALYSIS_CACHE),
        Entry(Item.HISTORY_CAPACITY, Group.ANALYSIS_CACHE),
        Entry(Item.CACHE_CLEAR_OLDER, Group.ANALYSIS_CACHE),
        Entry(Item.CACHE_KEEP_NEWEST, Group.ANALYSIS_CACHE),
        Entry(Item.CACHE_CLEAR_NEWEST, Group.ANALYSIS_CACHE),
        Entry(Item.CLEAR_CONVERSATION, Group.ANALYSIS_CACHE, moments = false),
        Entry(Item.CLEAR_ANALYSIS_CACHE, Group.ANALYSIS_CACHE),
        Entry(Item.RESET, Group.LOCAL_TOOLS),
        Entry(Item.COPY_DIAGNOSTICS, Group.LOCAL_TOOLS),
        Entry(Item.EXPORT_DIAGNOSTICS, Group.LOCAL_TOOLS),
        Entry(Item.DATA_TOOLS, Group.LOCAL_TOOLS, moments = false),
    )

    fun visible(momentsOnly: Boolean): List<Entry> = entries.filter { if (momentsOnly) it.moments else it.chat }
}
