package dev.jev.wechatmood.hook

/** Immutable data shared by the live timeline filter and the WeKit archive view. */
internal data class MomentsAuthor(
    val id: String,
    val name: String = id,
) {
    val label: String
        get() = name.takeIf(String::isNotBlank)?.let { value ->
            if (value == id || id.isBlank()) value else "$value · $id"
        } ?: id
}

internal data class SavedMoment(
    val snsId: String,
    val author: MomentsAuthor,
    val createdAt: Long,
    val body: String,
    val intercepted: Boolean,
    val sourceType: Int? = null,
    val type: Int? = null,
) {
    fun searchableText(): String = listOf(author.id, author.name, body, snsId).joinToString(" ")
}

internal object MomentsFilterLogic {
    fun normalizedSelection(selection: Set<String>): Set<String> = selection
        .map(String::trim)
        .filter(String::isNotBlank)
        .toSet()

    fun matchesAuthor(authorId: String, selected: Set<String>): Boolean =
        selected.isEmpty() || authorId in selected

    fun matchesSearch(author: MomentsAuthor, query: String): Boolean {
        val needle = query.trim().lowercase()
        return needle.isBlank() || "${author.name} ${author.id}".lowercase().contains(needle)
    }

    fun matchesSearch(moment: SavedMoment, query: String): Boolean {
        val needle = query.trim().lowercase()
        return needle.isBlank() || moment.searchableText().lowercase().contains(needle)
    }

    fun filterAuthors(authors: Collection<MomentsAuthor>, query: String): List<MomentsAuthor> = authors
        .filter { matchesSearch(it, query) }
        .distinctBy { it.id }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name.ifBlank { it.id } })

    fun filterMoments(
        moments: Collection<SavedMoment>,
        selected: Set<String>,
        query: String,
    ): List<SavedMoment> = moments
        .filter { matchesAuthor(it.author.id, selected) && matchesSearch(it, query) }
        .sortedByDescending { it.createdAt }

    fun selectedOrAll(authors: Collection<MomentsAuthor>, selectAll: Boolean): Set<String> =
        if (selectAll) authors.map { it.id }.filter(String::isNotBlank).toSet() else emptySet()
}

internal object MomentsContentDecoder {
    const val INTERCEPTED_MARKER = "[拦截删除]"
    private const val FALLBACK = "（正文暂无法从 SnsObject protobuf 提取）"

    fun decode(value: Any?): String {
        val raw = when (value) {
            null -> ""
            is ByteArray -> value.toString(Charsets.UTF_8)
            else -> value.toString()
        }
        val marker = raw.contains(INTERCEPTED_MARKER)
        val readable = printableRuns(raw).joinToString(" ").trim()
        val body = readable.replace(INTERCEPTED_MARKER, "").trim()
        return when {
            body.isNotBlank() && marker -> "$INTERCEPTED_MARKER $body"
            body.isNotBlank() -> body
            marker -> INTERCEPTED_MARKER
            else -> FALLBACK
        }
    }

    fun isIntercepted(value: Any?): Boolean = when (value) {
        is ByteArray -> value.toString(Charsets.UTF_8).contains(INTERCEPTED_MARKER)
        else -> value?.toString()?.contains(INTERCEPTED_MARKER) == true
    }

    private fun printableRuns(value: String): List<String> {
        val runs = ArrayList<String>()
        var current = StringBuilder()
        fun flush() {
            val text = current.toString().trim()
            if (text.length >= 2) runs += text
            current = StringBuilder()
        }
        for (char in value) {
            val printable = !char.isISOControl() && !char.isWhitespace() || char == ' ' || char == '\n'
            if (printable) current.append(char) else flush()
        }
        flush()
        return runs
            .flatMap { it.split(Regex("\\s{2,}")) }
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
            .take(8)
    }
}
