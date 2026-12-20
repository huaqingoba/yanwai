package dev.jev.wechatmood.hook

/** Pure formatting and selection rules shared by the host-view comment readers and tests. */
internal object MomentsCommentExtraction {
    private const val MAX_VISIBLE_COMMENTS = 30
    /** A null structured list means no known comment container was found; empty means it was found. */
    internal fun visibleCandidates(
        structuredCandidates: List<String>?,
        fallbackCandidates: List<String>,
        author: String,
        body: String,
    ): List<String> = (structuredCandidates ?: fallbackCandidates)
        .asSequence()
        .map(String::trim)
        .filter { MomentsCommentFilter.isVisibleComment(it, author, body) }
        .distinct()
        .take(MAX_VISIBLE_COMMENTS)
        .toList()

    /** Combines the detail-page author label and body without repeating a leading author label. */
    internal fun detailComment(nickname: String, body: String): String? {
        val content = body.trim()
        if (content.isBlank()) return null
        val author = nickname.trim()
        if (author.isBlank() || hasLeadingAuthor(content, author)) return content
        return "$author：$content"
    }

    /** ImproveCommentView can render multiple comments in one c6p TextView, separated by lines. */
    internal fun listCommentLines(text: String): List<String> = text.lineSequence()
        .map(String::trim)
        .filter(String::isNotBlank)
        .toList()

    private fun hasLeadingAuthor(body: String, author: String): Boolean {
        if (!body.startsWith(author)) return false
        if (body.length == author.length) return true
        val next = body[author.length]
        return next.isWhitespace() || next == ':' || next == '：' || next == ',' || next == '，'
    }
}
