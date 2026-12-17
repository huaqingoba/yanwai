package dev.jev.wechatmood.reply

/** Per-drawer Moments controls; none of these choices are persisted between openings. */
internal enum class MomentsReplyTone(val label: String, val instruction: String) {
    LIGHT("轻松", "语气轻松自然，像熟人间随手互动，避免刻意活跃气氛。"),
    SINCERE("真诚", "表达真诚具体的关注，不夸张、不奉承。"),
    RESTRAINED("克制", "表达克制简洁，保留分寸，不使用过多感叹或亲昵称呼。"),
    HUMOROUS("幽默", "可以有轻微幽默感，但不挖苦、不冒犯，也不强行抖机灵。"),
}

internal enum class MomentsReplyLength(val label: String, val instruction: String) {
    ONE_SENTENCE("一句话", "只生成一句话，尽量一条短句，不追加解释或追问。"),
    SHORT("简短", "保持简短，优先一条自然评论，通常不超过两句。"),
    FULLER("稍完整", "可以稍完整地回应，最多两三句，仍保持朋友圈评论的自然长度。"),
}

internal enum class MomentsCandidateDensity(val label: String, val paddingVerticalDp: Int,
    val textSizeSp: Float, val lineSpacingDp: Int, val rowGapDp: Int) {
    COMFORTABLE("舒适", 8, 14f, 2, 12),
    COMPACT("紧凑", 4, 13f, 0, 3),
}

internal object MomentsReplyOptions {
    fun direction(base: String, tone: MomentsReplyTone?, length: MomentsReplyLength): String {
        val presets = buildList {
            add("【朋友圈评论长度】${length.instruction}")
            tone?.let { add("【朋友圈评论语气】${it.instruction}") }
        }.joinToString("\n")
        val notes = base.trim().take((MAX_DIRECTION_LENGTH - presets.length - 1).coerceAtLeast(0))
        return listOf(notes, presets).filter(String::isNotBlank).joinToString("\n")
            .take(MAX_DIRECTION_LENGTH)
    }

    private const val MAX_DIRECTION_LENGTH = 2000

    fun targetDirective(comment: String?): String? = comment?.trim()?.takeIf(String::isNotEmpty)
}
