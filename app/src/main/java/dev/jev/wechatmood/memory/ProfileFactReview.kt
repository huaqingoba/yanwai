package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject

/** Full saved text and saved excerpts are deliberately separate: an excerpt is never an original. */
internal data class ProfileSource(val id: Long, val speaker: String = "", val time: Long = 0,
    val text: String? = null, val complete: Boolean = true, val quote: String = "", val voice: Boolean = false) {
    fun json() = JSONObject().put("id", id).put("speaker", speaker).put("time", time)
        .put("text", text ?: JSONObject.NULL).put("complete", complete).put("quote", quote).put("voice", voice)

    fun withOriginal(message: MemoryMessage): ProfileSource {
        if (message.id != id || (time > 0 && message.time != time) ||
            (speaker.isNotBlank() && speaker != "未知" && speaker != message.speaker)) return this
        if (message.text.isBlank() || message.image != null) return this
        return copy(speaker = message.speaker, time = message.time, text = message.text,
            complete = message.complete, voice = message.voice)
    }

    companion object {
        fun read(row: JSONObject) = ProfileSource(row.getLong("id"), row.optString("speaker"), row.optLong("time"),
            row.opt("text") as? String, row.optBoolean("complete", true), row.optString("quote"), row.optBoolean("voice"))
    }
}

internal data class ProfileFactEvidence(val topic: String, val sources: List<ProfileSource>, val reason: String = "",
    val supportCount: Int = 0, val evidenceType: String = "", val evidenceIds: Set<Long> = emptySet(),
    val sourceLabels: List<String> = emptyList()) {
    fun json() = JSONObject().put("topic", topic).put("reason", reason).put("sources", JSONArray(sources.map { it.json() }))
        .put("supportCount", supportCount).put("evidenceType", evidenceType).put("evidenceIds", JSONArray(evidenceIds.sorted()))
        .put("sourceLabels", JSONArray(sourceLabels))

    companion object {
        fun read(row: JSONObject) = ProfileFactEvidence(row.getString("topic"),
            row.getJSONArray("sources").objects().map(ProfileSource::read), row.optString("reason"),
            row.optInt("supportCount"), row.optString("evidenceType"), row.optJSONArray("evidenceIds")?.ids()?.toSet().orEmpty(),
            row.optJSONArray("sourceLabels")?.let { values -> (0 until values.length()).map { values.getString(it) } }.orEmpty())
    }
}

/** Manual review is independent of batch tidy confirmation and never publishes draft receipts. */
internal object ProfileFactReview {
    const val DECISIONS = "profileEvidenceDecisions"

    fun candidates(row: JSONObject): List<UnconfirmedProfileFact> {
        val effective = if (ProfileTidyPreview.ready(row)) ProfileTidyPreview.working(row) else row
        val decisions = row.optJSONObject(DECISIONS)
        return ProfileEvidenceReview.read(effective).filterNot { decisions?.has(it.key) == true }
    }

    fun resolve(row: JSONObject, expected: UnconfirmedProfileFact, confirm: Boolean,
        sources: List<ProfileSource> = emptyList()): MemoryFact? {
        check(candidates(row).any { it == expected }) { "待确认条目已更新或移除，请重新查看" }
        val hasPreview = ProfileTidyPreview.ready(row)
        val target = if (hasPreview) ProfileTidyPreview.working(row) else row
        val book = MemoryStorage.book(target)
        val fact = if (confirm) {
            val topic = expected.topic.trim()
            val text = expected.text.trim()
            require(topic.length in 1..32 && text.length in 1..FactEdit.MAX_CHARS &&
                !topic.any(Char::isISOControl) && !text.any(Char::isISOControl)) { "候选内容无效，请忽略后手动核对" }
            val stored = evidence(row, candidate = expected)
            val originals = sources.associateBy { it.id }
            val references = stored.sources.map { saved ->
                val supplied = originals[saved.id]
                if ((saved.text == null || !saved.complete) && supplied?.text != null)
                    saved.withOriginal(MemoryMessage(supplied.id, supplied.time, supplied.speaker, supplied.text,
                        complete = supplied.complete, voice = supplied.voice)) else saved
            }
            val source = references.firstOrNull { it.speaker == "对方" ||
                (it.speaker.startsWith("群成员 · ") && !it.speaker.endsWith("未知")) }
                ?: references.firstOrNull { it.text != null } ?: references.firstOrNull()
            val sourceId = source?.id ?: expected.sourceIds.firstOrNull { it > 0 } ?: 0
            val now = System.currentTimeMillis()
            MemoryFact(topic, text, source?.text.orEmpty().take(160), source?.speaker?.ifBlank { "未知" } ?: "未知",
                sourceId, source?.time ?: 0, manual = true,
                // Keep the number of distinct candidate references as the evidence strength;
                // the manual flag records that the user, rather than the batch, published it.
                support = expected.sourceIds.count { it > 0 }.coerceAtLeast(1),
                supportIds = expected.sourceIds.filter { it > 0 }.toSet(),
                evidenceSources = FactEvidence.bounded(references.map { ProfileSource ->
                    FactEvidenceSource(ProfileSource.id, ProfileSource.time, ProfileSource.speaker, ProfileSource.quote)
                }),
                validity = FactValidity.fromModel(expected.validity) ?: FactValidity.DEFAULT,
                versions = emptyList()).let { it.copy(versions = listOf(it.version(now))) }.also {
                check(it.key !in book.facts) { "这个主题已有档案，请编辑现有条目或忽略候选" }
            }
        } else null
        if (fact != null) {
            book.facts[fact.key] = fact
            book.pending.remove(fact.key)
            MemoryStorage.storeBook(target, book)
        }
        fun removeCandidate(value: JSONObject) {
            val remaining = ProfileEvidenceReview.read(value).filterNot { it.key == expected.key }
            if (remaining.isEmpty()) value.remove(ProfileEvidenceReview.FIELD)
            else value.put(ProfileEvidenceReview.FIELD, JSONArray(remaining.map { it.json() }))
        }
        removeCandidate(target)
        if (hasPreview) ProfileTidyPreview.saveWorking(row, target)
        if (target !== row) {
            val live = MemoryStorage.book(row)
            if (fact != null) live.facts[fact.key] = fact
            live.pending.remove(expected.key)
            MemoryStorage.storeBook(row, live)
        }
        removeCandidate(row)
        val decisions = row.optJSONObject(DECISIONS) ?: JSONObject().also { row.put(DECISIONS, it) }
        // Outside the preview snapshot, so confirming/discarding that snapshot cannot resurrect a decision.
        decisions.put(expected.key, if (confirm) "confirmed" else "ignored")
        return fact
    }

    fun evidence(row: JSONObject, fact: MemoryFact? = null, candidate: UnconfirmedProfileFact? = null): ProfileFactEvidence {
        require((fact == null) != (candidate == null))
        val references = linkedMapOf<Long, ProfileSource>()
        fun add(source: ProfileSource) { if (source.id > 0) references.putIfAbsent(source.id, source) }
        val boundedEvidenceIds = linkedSetOf<Long>()
        if (fact != null) {
            fact.evidenceSources.forEach { add(ProfileSource(it.id, it.speaker, it.time, quote = it.quote)) }
            if (fact.messageId > 0) add(ProfileSource(fact.messageId, fact.speaker, FactEvidence.primaryTime(fact), quote = fact.quote))
            boundedEvidenceIds.addAll(fact.evidenceSources.map { it.id }.filter { it > 0 })
            boundedEvidenceIds.add(fact.messageId.takeIf { it > 0 } ?: 0L)
            val knownIds = fact.supportIds.sorted()
            boundedEvidenceIds.addAll(knownIds.take(1))
            boundedEvidenceIds.addAll(knownIds.takeLast(FactEvidence.LIMIT))
            boundedEvidenceIds.remove(0L)
            while (boundedEvidenceIds.size > FactEvidence.LIMIT) boundedEvidenceIds.remove(boundedEvidenceIds.last())
            boundedEvidenceIds.forEach { id -> add(ProfileSource(id)) }
            fact.reviews.filter { it.state == FactReviewState.CONFIRMED }.flatMap { it.sources }
                .forEach { add(ProfileSource(it.id, it.speaker, it.time, quote = it.text.take(160))) }
            listOfNotNull(fact.proposal, fact.question).forEach { add(ProfileSource(it.id, it.speaker, it.time, quote = it.text)) }
        } else {
            val knownIds = requireNotNull(candidate).sourceIds.filter { it > 0 }.sorted()
            boundedEvidenceIds.addAll(knownIds.take(1))
            boundedEvidenceIds.addAll(knownIds.takeLast(FactEvidence.LIMIT))
            boundedEvidenceIds.forEach { add(ProfileSource(it)) }
        }

        fun message(value: JSONObject) {
            val id = value.optLong("id")
            val saved = references[id] ?: return
            val text = value.opt("text") as? String ?: return
            val source = MemoryMessage(id, value.optLong("time"), value.optString("speaker"), text,
                complete = value.optBoolean("complete", true),
                image = (value.opt("image") as? String), voice = value.optString("kind") == "voice")
            if (saved.text == null || (!saved.complete && source.complete)) references[id] = saved.withOriginal(source)
        }
        fun samples(values: JSONArray?) {
            for (sample in values?.objects().orEmpty()) {
                message(sample)
                sample.optJSONObject("before")?.let(::message)
                sample.optJSONObject("after")?.let(::message)
            }
        }
        fun document(value: JSONObject) {
            for (track in LearningTrack.entries) {
                val queue = value.optJSONObject(track.queueField)
                samples(queue?.optJSONArray("pending"))
                samples(queue?.optJSONArray("supplement"))
                samples(value.optJSONArray(track.historyField))
                samples(value.optJSONArray(track.bufferField))
            }
        }
        document(row)
        if (ProfileTidyPreview.exists(row)) document(ProfileTidyPreview.working(row))
        return ProfileFactEvidence(fact?.topic ?: requireNotNull(candidate).topic, references.values.toList(),
            candidate?.reason.orEmpty(), fact?.support ?: 0,
            when {
                fact == null -> "直接陈述"
                fact.entryId.isNotBlank() -> "用户手动录入"
                fact.proposal != null -> "双方约定"
                else -> "直接陈述"
            }, boundedEvidenceIds)
    }
}
