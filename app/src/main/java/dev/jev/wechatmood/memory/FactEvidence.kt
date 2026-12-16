package dev.jev.wechatmood.memory

import org.json.JSONObject

/** A saved excerpt and its source date, never presented as the full original message. */
data class FactEvidenceSource(val id: Long, val time: Long, val speaker: String, val quote: String) {
    fun json() = JSONObject().put("id", id).put("time", time).put("speaker", speaker).put("quote", quote)

    companion object {
        fun read(row: JSONObject) = FactEvidenceSource(row.getLong("id"), row.getLong("time"),
            row.optString("speaker"), row.optString("quote").take(160))
        fun from(message: MemoryMessage) = FactEvidenceSource(message.id, message.time, message.speaker, message.text.take(160))
    }
}

internal object FactEvidence {
    const val LIMIT = 32

    /** Keep the earliest known date and the most recent sources even after many tidy runs. */
    fun bounded(sources: List<FactEvidenceSource>): List<FactEvidenceSource> {
        val ordered = sources.filter { it.id > 0 && it.time > 0 }.distinctBy { it.id }
            .map { it.copy(quote = it.quote.take(160)) }.sortedWith(compareBy({ it.time }, { it.id }))
        return if (ordered.size <= LIMIT) ordered else listOf(ordered.first()) + ordered.takeLast(LIMIT - 1)
    }

    /** Older rule renewals advanced time without changing the primary quote/message ID. */
    fun primaryTime(fact: MemoryFact): Long = fact.evidenceSources.firstOrNull { it.id == fact.messageId }?.time
        ?: fact.reviews.flatMap { it.sources }.firstOrNull { it.id == fact.messageId }?.time
        ?: if (fact.reviews.any { it.origin == FactReviewOrigin.RULE && it.evidenceAt == fact.time &&
                it.sources.none { source -> source.id == fact.messageId } }) 0 else fact.time

    fun recorded(fact: MemoryFact): List<FactEvidenceSource> = bounded(fact.evidenceSources +
        fact.reviews.filter { it.state == FactReviewState.CONFIRMED }.flatMap { it.sources }.map(FactEvidenceSource::from) +
        FactEvidenceSource(fact.messageId, primaryTime(fact), fact.speaker, fact.quote))

    fun merge(vararg facts: MemoryFact) = bounded(facts.flatMap(::recorded))
}
