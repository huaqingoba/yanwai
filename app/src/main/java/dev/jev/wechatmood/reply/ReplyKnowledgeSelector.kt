package dev.jev.wechatmood.reply

/**
 * 在单组资料中按当前对话的中文二元组和英文词检索。没有达标段落时原样返回这一组。
 */
object ReplyKnowledgeSelector {
    private const val MAX_CHARS = 1_600
    private const val MAX_SECTIONS = 2
    private const val MIN_SECTION_CHARS = 120
    private const val MIN_SCORE = 2

    /**
     * @param knowledge 整份知识库
     * @param sample 本次对话样本，检索使用末尾 4000 字符
     * @return 命中时返回裁剪后的片段；未命中、样本无关键词、或原文本来就不长时，返回 [knowledge] 原文
     */
    fun select(knowledge: String, sample: String): String = Index(knowledge).select(sample)

    /** One immutable index per bundled group; never retain the conversation sample. */
    class Index(private val knowledge: String) {
        private val sections by lazy { sections(knowledge) }
        fun select(sample: String): String = selectIndexed(knowledge, sample) { sections }
    }

    private fun selectIndexed(knowledge: String, sample: String, sections: () -> List<String>): String {
        if (knowledge.length <= MAX_CHARS) return knowledge
        val keywords = keywords(sample)
        if (keywords.isEmpty()) return knowledge
        val picked = sections()
            .map { it to score(it, keywords) }
            .filter { it.second >= MIN_SCORE }
            .sortedByDescending { it.second }
            .take(MAX_SECTIONS)
        if (picked.isEmpty()) return knowledge
        val builder = StringBuilder()
        var budget = MAX_CHARS
        for ((text, _) in picked) {
            if (budget <= MIN_SECTION_CHARS) break
            if (builder.isNotEmpty()) {
                if (budget <= 2 + MIN_SECTION_CHARS) break
                builder.append("\n\n")
                budget -= 2
            }
            val chunk = text.take(budget)
            builder.append(chunk)
            budget -= chunk.length
        }
        return if (builder.isEmpty()) knowledge else builder.toString()
    }

    private fun sections(knowledge: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        for (line in knowledge.lineSequence()) {
            if ((line.startsWith("## ") || line.startsWith("### ")) && current.isNotEmpty()) {
                result += current.toString().trim()
                current.setLength(0)
            }
            current.append(line).append('\n')
        }
        if (current.isNotBlank()) result += current.toString().trim()
        return result.filter { it.length >= MIN_SECTION_CHARS }
    }

    /** 中文取二元组，拉丁取整词；忽略虚词与纯标点。优先检索末尾最近消息。 */
    private fun keywords(sample: String): Set<String> {
        val text = sample.takeLast(4_000)
        val result = mutableSetOf<String>()
        var cjk = StringBuilder()
        var latin = StringBuilder()
        fun flushCjk() {
            val s = cjk.toString()
            for (i in 0 until s.length - 1) {
                val bigram = s.substring(i, i + 2)
                if (bigram.any { it in STOP_CHARS }) continue
                result += bigram
            }
            cjk = StringBuilder()
        }
        fun flushLatin() {
            if (latin.length >= 2) result += latin.toString()
            latin = StringBuilder()
        }
        for (ch in text) {
            when {
                ch.code in 0x4e00..0x9fff -> {
                    flushLatin()
                    cjk.append(ch)
                }
                ch.code < 128 && ch.isLetterOrDigit() -> {
                    if (cjk.isNotEmpty()) flushCjk()
                    latin.append(ch.lowercaseChar())
                }
                else -> {
                    if (cjk.isNotEmpty()) flushCjk()
                    flushLatin()
                }
            }
        }
        if (cjk.isNotEmpty()) flushCjk()
        flushLatin()
        return result
    }

    private fun score(section: String, keywords: Set<String>): Int =
        keywords.count { section.contains(it) }

    private val STOP_CHARS = "的了是我你他她它在和就都也很不没这那什么啊吧呢吗着过把被让给对说".toSet()
}
