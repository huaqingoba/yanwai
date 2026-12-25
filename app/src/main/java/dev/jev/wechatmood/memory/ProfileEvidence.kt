package dev.jev.wechatmood.memory

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONArray
import org.json.JSONObject

/** An unverified candidate is kept out of the fact book and never injected into model context. */
internal data class UnconfirmedProfileFact(val key: String, val topic: String, val text: String,
    val sourceIds: Set<Long>, val reason: String = ProfileEvidence.INVALID_EVIDENCE, val validity: String = "",
    /** Captured attribution survives history pruning; never taken from the model's speaker field. */
    val speaker: String = "") {
    fun json() = JSONObject().put("key", key).put("topic", topic).put("text", text)
        .put("source_ids", JSONArray(sourceIds.sorted())).put("reason", reason).put("validity", validity).put("speaker", speaker)
    fun evidenceIds(): Set<Long> {
        val ordered = sourceIds.filter { it > 0 }.sorted()
        return (ordered.take(1) + ordered.takeLast(FactEvidence.LIMIT - 1)).toSet()
    }

    companion object {
        fun read(value: JSONObject) = UnconfirmedProfileFact(value.getString("key"), value.getString("topic"),
            value.getString("text"), value.getJSONArray("source_ids").ids().toSet(), value.getString("reason"),
            value.optString("validity"), value.optString("speaker"))
    }
}

internal object ProfileEvidenceReview {
    const val FIELD = "profileEvidenceReview"
    fun read(row: JSONObject): List<UnconfirmedProfileFact> =
        row.optJSONArray(FIELD)?.objects().orEmpty().map(UnconfirmedProfileFact::read)

    /** Return only newly saved candidates so a replay cannot increment the skipped count twice. */
    fun record(row: JSONObject, candidates: List<UnconfirmedProfileFact>): List<UnconfirmedProfileFact> {
        if (candidates.isEmpty()) return emptyList()
        val saved = read(row)
        val keys = saved.mapTo(hashSetOf()) { it.key }
        val added = candidates.filter { keys.add(it.key) }
        row.put(FIELD, JSONArray((saved + added).map { it.json() }))
        return added
    }
}

/** Normalize each manual profile operation independently; no invented reference can veto its siblings. */
internal object ProfileEvidence {
    const val INVALID_EVIDENCE = "证据引用无效"
    const val UNCLASSIFIED_RELATION = "缺少关系标签，原档案保持不变"
    private const val INVALID_FIELDS = "档案字段无效"
    private data class Reference(val message: MemoryMessage, val quote: String)

    fun candidate(op: JSONObject?, messages: List<MemoryMessage>, known: List<MemoryFact> = emptyList()): UnconfirmedProfileFact {
        val topic = (op?.opt("topic") as? String).orEmpty().trim().take(32)
        val text = (op?.opt("text") as? String).orEmpty().trim().take(120)
        val byId = messages.associateBy { it.id }
        val referenced = buildSet {
            exactId(op?.opt("id"))?.takeIf { it in byId }?.let(::add)
            op?.optJSONArray("evidence")?.objects()?.forEach { ref ->
                exactId(ref.opt("id"))?.takeIf { it in byId }?.let(::add)
            }
        }.ifEmpty { byId.keys }
        val identity = (op?.opt("fact_id") as? String)?.trim().orEmpty()
        val sourceSpeaker = referenced.firstNotNullOfOrNull(byId::get)?.speaker
        val matchesKnown = known.any { fact ->
            (identity.isNotBlank() && fact.identity == identity) ||
                (fact.topic.equals(topic, true) && sourceSpeaker != null && fact.speaker == sourceSpeaker)
        }
        val safeTopic = topic.takeUnless(MemoryTurn::sensitiveText).orEmpty()
        val safeText = text.takeUnless(MemoryTurn::sensitiveText).orEmpty()
        val owner = referenced.mapNotNull(byId::get).map { it.speaker }
            .filter { it == "对方" || memberWxid(it) != null }.distinct().singleOrNull().orEmpty()
        return UnconfirmedProfileFact(AnalysisCacheKey.digest("invalid-profile", topic, text,
            referenced.sorted().joinToString(","), op?.toString().orEmpty()), safeTopic.ifBlank { "未识别主题" }, safeText,
            referenced, when {
                fieldsValid(op) && matchesKnown && op?.optString("relation").isNullOrBlank() -> UNCLASSIFIED_RELATION
                fieldsValid(op) -> INVALID_EVIDENCE
                else -> INVALID_FIELDS
            },
            op?.optString("validity").orEmpty(), owner)
    }

    fun normalize(op: JSONObject?, messages: List<MemoryMessage>, known: List<MemoryFact>): JSONObject? {
        if (!fieldsValid(op)) return null
        val value = requireNotNull(op)
        val byId = messages.associateBy { it.id }
        fun reference(ref: JSONObject): Reference? {
            val msg = byId[exactId(ref.opt("id"))] ?: return null
            if (!msg.complete || msg.image != null || MemoryTurn.sensitiveText(msg.text)) return null
            if (ref.has("speaker") && ref.opt("speaker") != msg.speaker) return null
            val quote = (ref.opt("quote") as? String)?.trim()?.trim('"', '“', '”', '「', '」', ' ') ?: return null
            if (quote.isBlank() || quote.length > 160 || !msg.text.contains(quote)) return null
            val member = msg.speaker.removePrefix("群成员 · ").trim()
            val eligible = when (value.optString("subject")) {
                "contact" -> msg.speaker == "对方" || (msg.speaker.startsWith("群成员 · ") && member.isNotEmpty() && member !in setOf("未知", "未知成员"))
                "shared" -> msg.speaker == "我" || msg.speaker == "对方"
                else -> false
            }
            return if (eligible) Reference(msg, quote) else null
        }
        val supportRefs = value.optJSONArray("support_ids")?.let { ids ->
            (0 until ids.length()).mapNotNull { index ->
                val msg = byId[exactId(ids.opt(index))] ?: return@mapNotNull null
                reference(JSONObject().put("id", msg.id).put("speaker", msg.speaker).put("quote", msg.text.take(160)))
            }
        }.orEmpty()
        val refs = listOfNotNull(reference(value)) + value.optJSONArray("evidence")?.objects().orEmpty().mapNotNull(::reference) + supportRefs
        val source = refs.firstOrNull() ?: return null
        val valid = refs.filter { it.message.speaker == source.message.speaker }.distinctBy { it.message.id }
        val normalized = JSONObject(value.toString()).put("id", source.message.id).put("quote", source.quote)
        normalized.put("evidence", JSONArray(valid.map { ref -> JSONObject().put("id", ref.message.id)
            .put("speaker", ref.message.speaker).put("quote", ref.quote) }))
        val support = valid.mapTo(linkedSetOf()) { it.message.id }
        normalized.put("support_ids", JSONArray(support.sorted()))
        val requestedIdentity = (value.opt("fact_id") as? String)?.trim().orEmpty()
        val topicMatch = known.firstOrNull { it.topic.equals(value.getString("topic"), true) && it.speaker == source.message.speaker }
        val old = if (requestedIdentity.isNotBlank()) known.firstOrNull {
            it.identity == requestedIdentity && it.speaker == source.message.speaker
        } ?: topicMatch else topicMatch
        if (requestedIdentity.isNotBlank() && old === topicMatch && topicMatch != null &&
            topicMatch.identity != requestedIdentity && value.optString("split_from").isBlank()) return null
        val relationLabel = value.optString("relation")
        // Missing semantic classification must never turn an old conclusion into a support-count conflict.
        if (old != null && relationLabel.isBlank()) return null
        val identity = when {
            requestedIdentity.isNotEmpty() -> requestedIdentity
            old != null -> old.identity
            else -> "auto:${dev.jev.wechatmood.core.AnalysisCacheKey.digest(source.message.speaker, value.getString("topic").trim().lowercase())}"
        }
        if (identity.length !in 1..96 || identity.any { !it.isLetterOrDigit() && it !in "_.:-" }) return null
        normalized.put("fact_id", identity)
        if (relationLabel.isNotBlank() && FactRelation.fromModel(relationLabel) == null) return null
        if (relationLabel.isNotBlank()) normalized.put("relation", relationLabel)
        else if (value.optString("op") == "forget") normalized.put("relation", FactRelation.ENDED.label)
        val validity = value.optString("validity")
        if (validity.isNotBlank() && FactValidity.fromModel(validity) == null) return null
        if (validity.isNotBlank()) normalized.put("validity", validity)
        val splitFrom = value.optString("split_from").trim()
        if (splitFrom.isNotBlank()) {
            val sourceFact = known.firstOrNull { it.identity == splitFrom || it.key == splitFrom } ?: return null
            val splitCount = value.optInt("split_count", -1)
            if (splitCount !in 2..12 || identity == sourceFact.identity) return null
            normalized.put("split_from", sourceFact.identity).put("split_count", splitCount)
        } else if (value.has("split_count")) return null
        // An optional invalid question can be removed. A shared agreement requires both parties.
        if (value.has("question_id")) {
            val question = byId[exactId(value.opt("question_id"))]
            if (question == null || !question.complete || question.image != null || question.speaker != "我" ||
                MemoryTurn.sensitiveText(question.text) || question.id >= source.message.id || question.time > source.message.time)
                normalized.remove("question_id")
        }
        if (value.optString("subject") == "shared") {
            if (value.optString("op") == "forget") {
                if (known.none { it.topic.equals(value.getString("topic"), true) && it.proposal != null }) return null
            } else {
                val proposal = byId[exactId(value.opt("proposal_id"))] ?: return null
                val quote = (value.opt("proposal_quote") as? String)?.trim()?.trim('"', '“', '”', '「', '」', ' ') ?: return null
                if (!proposal.complete || proposal.image != null || MemoryTurn.sensitiveText(proposal.text) ||
                    proposal.speaker == source.message.speaker || quote.isBlank() || quote.length > 160 || !proposal.text.contains(quote) ||
                    messages.indexOf(proposal) >= messages.indexOf(source.message) ||
                    proposal.time > source.message.time || (proposal.time == source.message.time && proposal.id >= source.message.id)) return null
                normalized.put("proposal_quote", quote)
            }
        }
        return normalized
    }

    private fun fieldsValid(value: JSONObject?): Boolean {
        if (value == null || value.opt("op") !in listOf("keep", "forget", "add", "update") ||
            value.opt("subject") !in listOf("contact", "shared")) return false
        val topic = (value.opt("topic") as? String)?.trim() ?: return false
        val text = (value.opt("text") as? String)?.trim() ?: return false
        val identity = value.opt("fact_id") as? String
        return topic.length in 1..32 && text.length <= 120 &&
            (value.opt("op") == "forget" || text.length >= 2) &&
            (identity == null || identity.trim().length in 1..96 && identity.trim().all { it.isLetterOrDigit() || it in "_.:-" }) &&
            (!value.has("relation") || FactRelation.fromModel(value.optString("relation")) != null) &&
            (!value.has("validity") || FactValidity.fromModel(value.optString("validity")) != null) &&
            !topic.any(Char::isISOControl) && !text.any(Char::isISOControl) &&
            !MemoryTurn.sensitiveText(topic) && !MemoryTurn.sensitiveText(text)
    }

    private fun exactId(value: Any?): Long? = (value as? Number)?.let {
        it.toLong().takeIf { id -> id > 0 && it.toDouble() == id.toDouble() }
    }
}
