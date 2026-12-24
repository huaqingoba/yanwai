package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.MemoryContactSummary
import java.util.Locale

data class ArchiveFact(val topic: String, val text: String, val updatedAt: Long = 0, val sources: List<String> = emptyList())

/** A read-only contact snapshot, independent of Android views and storage. */
data class ArchiveContactSource(
    val key: String,
    val label: String,
    val rawName: String,
    val wxid: String,
    val facts: List<ArchiveFact>,
    val personalStyle: String,
    /** Best available source update timestamp, when the storage snapshot exposes one. */
    val updatedAt: Long = 0,
    val lastOrganizedAt: Long = 0,
    val styleUpdatedAt: Long = 0,
)

data class ArchiveContact(
    val key: String,
    val displayName: String,
    val label: String,
    val rawName: String,
    val wxid: String,
    val facts: List<ArchiveFact>,
    val personalStyle: String,
    val updatedAt: Long = 0,
    val lastOrganizedAt: Long = 0,
    val styleUpdatedAt: Long = 0,
)

enum class ArchiveSortMode { DEFAULT, RECENTLY_UPDATED }

data class ArchiveContactGroup(val initial: String, val contacts: List<ArchiveContact>)

/** Joins fact and style snapshots by contact key and omits contacts with neither result. */
object ContactArchivePresentation {
    fun aggregate(sources: Iterable<ArchiveContactSource>): List<ArchiveContact> {
        data class Joined(
            var label: String = "",
            var rawName: String = "",
            var wxid: String = "",
            val facts: LinkedHashSet<ArchiveFact> = linkedSetOf(),
            var personalStyle: String = "",
            var updatedAt: Long = 0,
            var lastOrganizedAt: Long = 0,
            var styleUpdatedAt: Long = 0,
        )

        val byKey = linkedMapOf<String, Joined>()
        for (source in sources) {
            val joined = byKey.getOrPut(source.key) { Joined() }
            if (joined.label.isBlank()) joined.label = source.label.trim()
            if (joined.rawName.isBlank()) joined.rawName = source.rawName.trim()
            if (joined.wxid.isBlank()) joined.wxid = source.wxid.trim()
            joined.facts.addAll(source.facts.filter { it.text.isNotBlank() })
            if (joined.personalStyle.isBlank()) joined.personalStyle = source.personalStyle.trim()
            joined.updatedAt = maxOf(joined.updatedAt, source.updatedAt,
                source.facts.maxOfOrNull { it.updatedAt } ?: 0, source.styleUpdatedAt, source.lastOrganizedAt)
            joined.lastOrganizedAt = maxOf(joined.lastOrganizedAt, source.lastOrganizedAt)
            joined.styleUpdatedAt = maxOf(joined.styleUpdatedAt, source.styleUpdatedAt)
        }
        return byKey.mapNotNull { (key, value) ->
            if (value.facts.isEmpty() && value.personalStyle.isBlank()) return@mapNotNull null
            val displayName = value.label.ifBlank { value.rawName.ifBlank { value.wxid } }
            ArchiveContact(key, displayName, value.label, value.rawName, value.wxid,
                value.facts.toList(), value.personalStyle, value.updatedAt,
                value.lastOrganizedAt, value.styleUpdatedAt)
        }
    }

    /** Matches visible identity fields and saved fact topics/text. */
    fun filter(contacts: List<ArchiveContact>, query: String): List<ArchiveContact> {
        val needle = query.trim()
        if (needle.isEmpty()) return contacts
        return contacts.filter { contact ->
            matches(query, contact.displayName, contact.label, contact.rawName, contact.wxid) ||
                contact.facts.any { fact -> containsIgnoreCase(fact.topic, needle) || containsIgnoreCase(fact.text, needle) }
        }
    }

    /** Favorites always lead. RECENTLY_UPDATED puts unknown timestamps last and preserves their input order. */
    fun sort(
        contacts: List<ArchiveContact>,
        favoriteKeys: Set<String> = emptySet(),
        mode: ArchiveSortMode = ArchiveSortMode.RECENTLY_UPDATED,
    ): List<ArchiveContact> = contacts.withIndex().sortedWith { left, right ->
        val favoriteOrder = (right.value.key in favoriteKeys).compareTo(left.value.key in favoriteKeys)
        if (favoriteOrder != 0) return@sortedWith favoriteOrder
        when (mode) {
            ArchiveSortMode.DEFAULT -> left.index.compareTo(right.index)
            ArchiveSortMode.RECENTLY_UPDATED -> {
                val leftTime = left.value.updatedAt
                val rightTime = right.value.updatedAt
                when {
                    leftTime > 0 && rightTime > 0 -> rightTime.compareTo(leftTime).takeIf { it != 0 }
                        ?: left.index.compareTo(right.index)
                    leftTime > 0 -> -1
                    rightTime > 0 -> 1
                    else -> left.index.compareTo(right.index)
                }
            }
        }
    }.map { it.value }

    /** Distinct, non-empty fact topics in stable alphabetic order for the category filter. */
    fun categories(contacts: List<ArchiveContact>): List<String> = contacts.asSequence()
        .flatMap { it.facts.asSequence() }
        .map { it.topic.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it })
        .toList()

    /** Keeps only contacts and facts matching a selected topic. A null/blank topic means all topics. */
    fun filterByCategory(contacts: List<ArchiveContact>, topic: String?): List<ArchiveContact> {
        val selected = topic?.trim().orEmpty()
        if (selected.isEmpty()) return contacts
        return contacts.mapNotNull { contact ->
            val matchingFacts = contact.facts.filter { it.topic.trim().equals(selected, ignoreCase = true) }
            contact.takeIf { matchingFacts.isNotEmpty() }?.copy(facts = matchingFacts)
        }
    }

    /** Groups already ordered contacts by their first Unicode character, preserving input order. */
    fun groupByInitial(contacts: List<ArchiveContact>): List<ArchiveContactGroup> {
        val groups = linkedMapOf<String, MutableList<ArchiveContact>>()
        contacts.forEach { contact ->
            val initial = initialOf(contact.displayName)
            groups.getOrPut(initial) { mutableListOf() }.add(contact)
        }
        return groups.map { (initial, members) -> ArchiveContactGroup(initial, members) }
    }

    /** A compact, single-line fact preview for collapsed cards. */
    fun factSummary(contact: ArchiveContact, maxLength: Int = 96): String {
        require(maxLength >= 0)
        val fact = contact.facts.firstOrNull() ?: return ""
        val topic = fact.topic.trim()
        val value = if (topic.isBlank()) fact.text.trim() else "$topic：${fact.text.trim()}"
        return if (value.length <= maxLength) value else value.take(maxLength).trimEnd() + "…"
    }

    /** Literal, case-insensitive UTF-16 ranges suitable for Spannable highlighting; metacharacters stay literal. */
    fun highlightRanges(text: String, query: String): List<IntRange> {
        val needle = query.trim()
        if (needle.isEmpty() || text.isEmpty() || needle.length > text.length) return emptyList()
        val ranges = mutableListOf<IntRange>()
        var from = 0
        while (from <= text.length - needle.length) {
            val found = text.indexOfIgnoreCase(needle, from)
            if (found < 0) break
            ranges += found until (found + needle.length)
            from = found + needle.length
        }
        return ranges
    }

    /** Shared matching rule for the contact archive and per-chat voice/profile rows. */
    fun matches(query: String, displayName: String, label: String, rawName: String, wxid: String): Boolean {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return true
        return sequenceOf(displayName, label, rawName, wxid).any { it.lowercase(Locale.ROOT).contains(needle) }
    }

    private fun initialOf(name: String): String {
        val first = name.trim().codePoints().findFirst().orElse(0)
        if (first == 0) return "#"
        val initial = String(Character.toChars(first))
        return if (Character.isLetterOrDigit(first)) initial.uppercase(Locale.ROOT) else "#"
    }

    private fun containsIgnoreCase(value: String, needle: String): Boolean = value.indexOfIgnoreCase(needle, 0) >= 0

    private fun String.indexOfIgnoreCase(needle: String, startIndex: Int): Int {
        if (needle.isEmpty()) return startIndex.coerceAtMost(length)
        val lastStart = length - needle.length
        for (index in startIndex.coerceAtLeast(0)..lastStart) {
            if (regionMatches(index, needle, 0, needle.length, ignoreCase = true)) return index
        }
        return -1
    }
}

/** Applies the archive search fields to the existing voice/profile management summaries. */
internal object VoiceProfilePresentation {
    fun filter(records: List<MemoryContactSummary>, query: String): List<MemoryContactSummary> =
        records.filter { contact ->
            ContactArchivePresentation.matches(
                query,
                contact.label.ifBlank { contact.rawName.ifBlank { contact.talker } },
                contact.label,
                contact.rawName,
                contact.talker,
            )
        }
}
