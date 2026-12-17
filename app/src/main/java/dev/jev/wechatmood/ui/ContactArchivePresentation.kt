package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.MemoryContactSummary
import java.util.Locale

data class ArchiveFact(val topic: String, val text: String)

/** A read-only contact snapshot, independent of Android views and storage. */
data class ArchiveContactSource(
    val key: String,
    val label: String,
    val rawName: String,
    val wxid: String,
    val facts: List<ArchiveFact>,
    val personalStyle: String,
)

data class ArchiveContact(
    val key: String,
    val displayName: String,
    val label: String,
    val rawName: String,
    val wxid: String,
    val facts: List<ArchiveFact>,
    val personalStyle: String,
)

/** Joins fact and style snapshots by contact key and omits contacts with neither result. */
object ContactArchivePresentation {
    fun aggregate(sources: Iterable<ArchiveContactSource>): List<ArchiveContact> {
        data class Joined(
            var label: String = "",
            var rawName: String = "",
            var wxid: String = "",
            val facts: LinkedHashSet<ArchiveFact> = linkedSetOf(),
            var personalStyle: String = "",
        )

        val byKey = linkedMapOf<String, Joined>()
        for (source in sources) {
            val joined = byKey.getOrPut(source.key) { Joined() }
            if (joined.label.isBlank()) joined.label = source.label.trim()
            if (joined.rawName.isBlank()) joined.rawName = source.rawName.trim()
            if (joined.wxid.isBlank()) joined.wxid = source.wxid.trim()
            joined.facts.addAll(source.facts.filter { it.text.isNotBlank() })
            if (joined.personalStyle.isBlank()) joined.personalStyle = source.personalStyle.trim()
        }
        return byKey.mapNotNull { (key, value) ->
            if (value.facts.isEmpty() && value.personalStyle.isBlank()) return@mapNotNull null
            val displayName = value.label.ifBlank { value.rawName.ifBlank { value.wxid } }
            ArchiveContact(key, displayName, value.label, value.rawName, value.wxid,
                value.facts.toList(), value.personalStyle)
        }
    }

    /** Matches the visible name, saved label/remark, original name, and WeChat ID. */
    fun filter(contacts: List<ArchiveContact>, query: String): List<ArchiveContact> {
        return contacts.filter { contact -> matches(query, contact.displayName, contact.label, contact.rawName, contact.wxid) }
    }

    /** Shared matching rule for the contact archive and per-chat voice/profile rows. */
    fun matches(query: String, displayName: String, label: String, rawName: String, wxid: String): Boolean {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return true
        return sequenceOf(displayName, label, rawName, wxid).any { it.lowercase(Locale.ROOT).contains(needle) }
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
