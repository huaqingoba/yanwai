package dev.jev.wechatmood.hook

/** Pure candidate filtering shared by WeChat view discovery and local tests. */
internal object ChatInputGlassPolicy {
    data class Candidate(val className: String, val visible: Boolean, val centerX: Float,
        val centerY: Float, val editText: Boolean = false)
    data class Roles(val voice: Candidate?, val emoji: Candidate?, val plus: Candidate?, val input: Candidate?)

    fun locate(candidates: List<Candidate>): Roles {
        val buttons = candidates.asSequence()
            .filter { it.visible && it.className == "com.tencent.mm.ui.widget.imageview.WeImageButton" }
            .sortedWith(compareBy<Candidate> { it.centerY }.thenBy { it.centerX })
            .toList()
        val line = buttons.groupBy { (it.centerY / 24f).toInt() }
            .values.maxWithOrNull(compareBy<List<Candidate>> { it.size }.thenBy { it.maxOfOrNull(Candidate::centerY) ?: 0f })
            .orEmpty().sortedBy(Candidate::centerX)
        val edits = candidates.filter { it.visible && it.editText }
            .sortedWith(compareByDescending<Candidate> { it.centerY }.thenBy { it.centerX })
        return Roles(line.firstOrNull(), line.getOrNull(1), line.lastOrNull(), edits.firstOrNull())
    }

    fun isPanel(className: String) = className == "com.tencent.mm.pluginsdk.ui.chat.ChatFooterBottom"
    fun isCommentFooter(className: String) = className == "com.tencent.mm.plugin.sns.ui.SnsCommentFooter"
    fun isChatFooter(className: String) = className == "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"
}
