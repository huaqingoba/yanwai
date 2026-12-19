package dev.jev.wechatmood.hook

/** Pure text rules for separating visible Moments comments from row metadata and controls. */
internal object MomentsCommentFilter {
    private val timeTextPattern = Regex(
        """^(?:(?:\d{4}[-/.年]\d{1,2}[-/.月]\d{1,2}日?)(?:[ T]\d{1,2}:\d{2}(?::\d{2})?)?|(?:今天|昨天|前天)?\s*\d{1,2}:\d{2}(?::\d{2})?|今天|昨天|前天|刚刚|\d+\s*(?:秒|分钟|小时|天)前|星期[一二三四五六日天])(?:\s*[·|丨].*)?$""",
    )

    private val nonCommentLabels = setOf(
        "赞", "点赞", "评论", "删除", "转发", "全文", "收起", "展开",
    )

    internal fun isTimeText(value: String): Boolean = timeTextPattern.matches(value.trim())

    internal fun isVisibleComment(value: String, author: String, body: String): Boolean {
        val text = value.trim()
        return text.length in 2..180 && text != author.trim() && text != body.trim() &&
            text !in nonCommentLabels && !isTimeText(text)
    }
}
