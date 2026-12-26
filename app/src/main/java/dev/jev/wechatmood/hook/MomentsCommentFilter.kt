package dev.jev.wechatmood.hook

/** Pure text rules for separating visible Moments comments from row metadata and controls. */
internal object MomentsCommentFilter {
    private val timeTextPattern = Regex(
        """^(?:(?:\d{4}[-/.年]\d{1,2}[-/.月]\d{1,2}日?)(?:[ T]\d{1,2}:\d{2}(?::\d{2})?)?|(?:今天|昨天|前天)?\s*\d{1,2}:\d{2}(?::\d{2})?|今天|昨天|前天|刚刚|\d+\s*(?:秒|分钟|小时|天)前|星期[一二三四五六日天])(?:\s*[·|丨].*)?$""",
    )

    private val nonCommentLabels = setOf(
        "赞", "点赞", "评论", "删除", "转发", "全文", "收起", "展开",
    )

    /** Text emitted by the module's inline analysis card and range controls. */
    private val moduleTextMarkers = listOf(
        "· 已选", "已选0图", "展开全文", "收起全文", "朋友圈分析", "分析范围", "意图解析",
    )

    private val likeSummaryPattern = Regex("等\\s*\\d+\\s*人(?:觉得很赞|点赞)?")
    private val bareProfileIdentifierPattern = Regex("""^[\p{IsHan}A-Za-z][\p{IsHan}A-Za-z0-9_@.-]{1,48}$""")

    private val corporateSuffixPattern = Regex("""^@[\p{IsHan}A-Za-z0-9_.·\-]{1,32}$""")

    internal fun isTimeText(value: String): Boolean = timeTextPattern.matches(value.trim())

    internal fun isVisibleComment(value: String, author: String, body: String): Boolean {
        val text = value.trim()
        return text.length in 2..180 && text != author.trim() && text != body.trim() &&
            text !in nonCommentLabels && !isTimeText(text) &&
            !isLikeSummary(text) && !isCorporateAuthorLabel(text, author) && !isBareProfileIdentifier(text) &&
            !moduleTextMarkers.any(text::contains) &&
            !Regex("^评论\\s*\\d+\\s*[·•]").containsMatchIn(text)
    }

    /** WeCom renders the company separately from the nickname; neither label is a comment. */
    private fun isCorporateAuthorLabel(text: String, author: String): Boolean {
        if (corporateSuffixPattern.matches(text)) return true
        val name = author.trim()
        return name.isNotEmpty() && text.startsWith("$name@") &&
            corporateSuffixPattern.matches(text.removePrefix(name))
    }

    private fun isLikeSummary(text: String): Boolean =
        text.contains("觉得很赞") || likeSummaryPattern.containsMatchIn(text)

    /** Compact account-style labels are common in likes/nickname rows, but not comment bodies. */
    private fun isBareProfileIdentifier(text: String): Boolean =
        (text.any(Char::isDigit) || '_' in text || '@' in text) && bareProfileIdentifierPattern.matches(text)
}
