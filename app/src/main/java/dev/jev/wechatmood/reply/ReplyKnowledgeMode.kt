package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.AnalysisCacheKey

enum class ReplyKnowledgeMode(val id: Int, val label: String, detail: String) {
    FULL(1, "全量", "两组都完整发送"),
    HALF(2, "半裁剪", "人设全量 + 关系攻略师按对话裁剪"),
    TRIM_BOTH(3, "全裁剪", "两组都按对话裁剪，最省");

    val option = "$label（$detail）"
    val trimGoutou get() = this == TRIM_BOTH
    val trimGuanxi get() = this != FULL

    companion object {
        const val KEY = "reply_knowledge_mode"
        const val LEGACY_SELECT = "reply_knowledge_select"
        const val LEGACY_GUANXI = "reply_guanxi_knowledge"

        fun parse(value: Any?): ReplyKnowledgeMode? = entries.firstOrNull { value == it.id || value == it.id.toString() }

        fun global(values: Map<String, *>): ReplyKnowledgeMode {
            parse(values[KEY])?.let { return it }
            val select = legacyFlag(values[LEGACY_SELECT])
            val guanxi = legacyFlag(values[LEGACY_GUANXI])
            return when {
                select == true -> TRIM_BOTH
                guanxi == false -> HALF
                select == false || guanxi == true -> FULL
                else -> HALF
            }
        }

        private fun legacyFlag(value: Any?): Boolean? = when (value) {
            true, "true", 1, "1" -> true
            false, "false", 0, "0" -> false
            else -> null
        }

        fun chatKey(talker: String): String {
            require(talker.isNotBlank()) { "当前聊天未识别" }
            return "${KEY}_${AnalysisCacheKey.digest(talker)}"
        }

        fun overrideKeys(keys: Set<String>): Set<String> = keys.filterTo(linkedSetOf()) {
            it.startsWith("${KEY}_") && it.removePrefix("${KEY}_").matches(Regex("[a-f0-9]{64}"))
        }
    }
}

data class ChatKnowledgeMode(val global: ReplyKnowledgeMode, val chatOverride: ReplyKnowledgeMode?) {
    val effective get() = chatOverride ?: global
    val menuLabel get() = if (chatOverride == null) "知识库：跟随全局（当前：${global.label}）"
        else "知识库：${chatOverride.label}（仅本聊天）"

    fun nextOverride(): ReplyKnowledgeMode? = when (chatOverride) {
        null -> ReplyKnowledgeMode.FULL
        ReplyKnowledgeMode.FULL -> ReplyKnowledgeMode.HALF
        ReplyKnowledgeMode.HALF -> ReplyKnowledgeMode.TRIM_BOTH
        ReplyKnowledgeMode.TRIM_BOTH -> null
    }

    companion object {
        fun read(values: Map<String, *>, talker: String) = ChatKnowledgeMode(
            ReplyKnowledgeMode.global(values), ReplyKnowledgeMode.parse(values[ReplyKnowledgeMode.chatKey(talker)]))
    }
}
