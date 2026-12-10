package dev.jev.wechatmood.reply

import android.content.Context

/** Original MIT sources are bundled, pinned and read locally, never fetched at chat time. */
object ReplyKnowledge {
    const val SOURCE_URL = "https://github.com/shengjidaguai-china/goutoujunshi"
    const val REVISION = "6db7354a4002dc7c448a9c87ffdad8132570c9d3"
    /** 「按对话裁剪知识库」开关；关闭时注入内容与本改动之前逐字节相同。 */
    const val KEY_SELECT = "reply_knowledge_select"
    private val cached = mutableMapOf<ReplyRelationship, String>()
    @Synchronized fun load(context: Context, relationship: ReplyRelationship = ReplyRelationship.UNSPECIFIED): String {
        cached[relationship]?.let { return it }
        val module = if (context.packageName == "dev.jev.wechatmood") context else
            context.createPackageContext("dev.jev.wechatmood", Context.CONTEXT_IGNORE_SECURITY)
        val assets = module.assets
        val paths = ReplyKnowledgeCatalog.paths(relationship)
        return paths.joinToString("\n\n") { path ->
            "## 来源：$path\n" + assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.also { cached[relationship] = it }
    }

    /**
     * 按当前对话裁剪相关片段，减少 token。
     *
     * 三道保险，任何一道不成立都退回整份知识库（＝与旧行为逐字节相同）：
     * 1. [enabled] 为 false（默认）；
     * 2. 样本里提不出关键词；
     * 3. 没有任何段落达到最低相关度。
     */
    fun loadFor(context: Context, relationship: ReplyRelationship, sample: String,
        enabled: Boolean = false): String {
        val full = load(context, relationship)
        if (!enabled) return full
        return ReplyKnowledgeSelector.select(full, sample)
    }
}
