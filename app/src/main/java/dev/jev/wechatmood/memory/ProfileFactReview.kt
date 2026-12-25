package dev.jev.wechatmood.memory

import dev.jev.wechatmood.core.AnalysisCacheKey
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

    internal data class Change(val rows: Map<String, JSONObject>, val fact: MemoryFact?)
    internal data class Confirmation(val candidate: UnconfirmedProfileFact, val sources: List<ProfileSource> = emptyList())
    internal data class Batch(val rows: Map<String, JSONObject>, val confirmed: List<String>,
        val failures: Map<String, String>)

    fun relatedMembers(row: JSONObject, items: List<Confirmation>): Set<String> {
        if (!row.optString("talker").endsWith("@chatroom") || items.isEmpty()) return emptySet()
        val saved = candidates(row).associateBy { it.key }
        return items.filter { saved[it.candidate.key] == it.candidate }.flatMapTo(linkedSetOf()) { item ->
            (references(row, item.candidate, item.sources).map { it.speaker } + item.candidate.speaker)
                .mapNotNull(::memberWxid)
        }
    }

    /** Compatibility for a single raw document; publish only after the complete change validates. */
    fun resolve(row: JSONObject, expected: UnconfirmedProfileFact, confirm: Boolean,
        sources: List<ProfileSource> = emptyList()): MemoryFact? {
        val result = change("local", row, emptyList(), expected, confirm, sources)
        result.rows["local"]?.let { updated ->
            row.keys().asSequence().toList().forEach(row::remove)
            updated.keys().forEach { row.put(it, updated.get(it)) }
        }
        return result.fact
    }

    /** Fresh source rows, detached writes and one saveDocuments transaction, as with WxidProfiles.change. */
    fun change(key: String, row: JSONObject, documents: List<ProfileDocument>, expected: UnconfirmedProfileFact,
        confirm: Boolean, sources: List<ProfileSource> = emptyList()): Change {
        val decision = if (confirm) "confirmed" else "ignored"
        if (row.optJSONObject(DECISIONS)?.optString(expected.key) == decision) return Change(emptyMap(), null)
        check(candidates(row).any { it == expected }) { "待确认条目已更新或移除，请重新查看" }
        val changes = linkedMapOf<String, JSONObject>()
        fun detached(document: ProfileDocument) = changes.getOrPut(document.key) { JSONObject(document.row.toString()) }
        val local = ProfileDocument(key, row)
        val incoming = if (confirm) confirmation(row, expected, sources) else null
        var fact: MemoryFact? = null
        if (incoming != null) {
            val account = row.optString("account")
            val related = listOf(local) + documents.filter { it.key != key && account.isNotBlank() &&
                it.row.optString("account") == account }.distinctBy { it.key }
            val matchedRows = related.associateWith { document -> MemoryStorage.book(document.row).facts.values.filter { old ->
                sameSubject(document.row, old, incoming, document.key == key)
            } }
            val storedMatches = matchedRows.values.flatten()
            val draftMatches = if (storedMatches.isEmpty() && ProfileTidyPreview.ready(row)) {
                MemoryStorage.book(ProfileTidyPreview.working(row)).facts.values.filter {
                    sameSubject(row, it, incoming, local = true)
                }
            } else emptyList()
            val existing = storedMatches + draftMatches
            val protected = existing.filter { it.manual }.maxWithOrNull(compareBy({ it.time }, { it.messageId }))
            val combined = existing + incoming
            val ids = combined.flatMapTo(linkedSetOf()) { it.sources }
            val evidence = FactEvidence.bounded(combined.flatMap(FactEvidence::recorded))
            val newest = evidence.lastOrNull()
            val fallback = combined.maxWith(compareBy({ it.time }, { it.messageId }))
            val now = System.currentTimeMillis()
            fun merge(document: ProfileDocument, original: MemoryFact?): MemoryFact {
                val base = original ?: incoming
                val merged = WxidProfiles.bind(document.row, base.copy(
                    text = if (original?.manual == true) original.text else protected?.let(WxidProfiles::text) ?: incoming.text,
                    // Repair legacy private facts that were published without a readable original.
                    speaker = if (!document.row.optString("talker").endsWith("@chatroom") && base.speaker in setOf("", "未知"))
                        "对方" else base.speaker,
                    quote = newest?.quote ?: fallback.quote, messageId = newest?.id ?: fallback.messageId,
                    time = newest?.time ?: fallback.time, manual = true,
                    support = maxOf(ids.size, incoming.support, existing.maxOfOrNull { it.support } ?: 0),
                    supportIds = ids, evidenceSources = evidence,
                    validity = if (original?.manual == true) original.validity else
                        FactValidity.fromModel(expected.validity) ?: base.validity ?: incoming.validity,
                    relation = if (original == null || original.manual) base.relation else FactRelation.STATE_UPDATE,
                    origins = emptyList(), conflicts = emptyList()))
                // Versions belong to the origin: restoring a private version in a group would change its speaker/key.
                return merged.copy(versions = (original?.historyWithCurrent().orEmpty() + merged.version(now)).distinctBy { it.id })
            }
            for ((document, matches) in matchedRows) {
                val isLocal = document.key == key
                val originals = matches + draftMatches.takeIf { isLocal }.orEmpty()
                if (!isLocal && originals.isEmpty()) continue
                val target = detached(document)
                val book = MemoryStorage.book(target)
                val published = originals.map { merge(document, it) }.ifEmpty {
                    if (!isLocal || existing.isNotEmpty()) emptyList() else {
                        val new = merge(document, null)
                        // Legacy keys in private chats omit the speaker. A shared agreement or
                        // other subject can occupy the key without being the candidate's fact.
                        val available = if (new.key !in book.facts) new else new.copy(
                            factId = "review:${AnalysisCacheKey.digest(expected.key)}").let {
                            it.copy(versions = listOf(it.version(now)))
                        }
                        check(available.key !in book.facts) { "无法分配独立档案标识，请刷新后重试" }
                        listOf(available)
                    }
                }
                published.forEach { book.facts[it.key] = it }
                if (fact == null) fact = published.firstOrNull()
                clearPending(book, target, incoming, expected.key, isLocal)
                MemoryStorage.storeBook(target, book)
                if (isLocal && target.optString("talker").endsWith("@chatroom") && incoming.wxid != null) {
                    val names = target.optJSONObject("memberNames") ?: JSONObject().also { target.put("memberNames", it) }
                    if (!names.has(incoming.wxid)) names.put(incoming.wxid, "")
                }
                if (ProfileTidyPreview.exists(target)) {
                    val working = ProfileTidyPreview.working(target)
                    val draftBook = MemoryStorage.book(working)
                    published.forEach { draftBook.facts[it.key] = it }
                    clearPending(draftBook, target, incoming, expected.key, isLocal)
                    MemoryStorage.storeBook(working, draftBook)
                    ProfileTidyPreview.saveWorking(target, working)
                }
            }
        }
        val target = detached(local)
        fun removeCandidate(value: JSONObject) {
            val remaining = ProfileEvidenceReview.read(value).filterNot { it.key == expected.key }
            if (remaining.isEmpty()) value.remove(ProfileEvidenceReview.FIELD)
            else value.put(ProfileEvidenceReview.FIELD, JSONArray(remaining.map { it.json() }))
            val book = MemoryStorage.book(value)
            book.pending.remove(expected.key)
            MemoryStorage.storeBook(value, book)
        }
        if (ProfileTidyPreview.exists(target)) {
            val working = ProfileTidyPreview.working(target)
            removeCandidate(working)
            ProfileTidyPreview.saveWorking(target, working)
        }
        removeCandidate(target)
        val decisions = target.optJSONObject(DECISIONS) ?: JSONObject().also { target.put(DECISIONS, it) }
        // Outside the preview snapshot, so discarding it cannot resurrect a decision.
        decisions.put(expected.key, decision)
        for (document in documents.filter { it.key != key } + local)
            changes[document.key]?.let { ProfileTidyPreview.rebaseReview(it, document.row) }
        return Change(changes, fact)
    }

    /** Sequential, idempotent confirmations; failed items never leak detached writes into siblings. */
    fun confirmAll(key: String, row: JSONObject, documents: List<ProfileDocument>, items: List<Confirmation>): Batch {
        require(items.isNotEmpty() && items.distinctBy { it.candidate.key }.size == items.size) { "待确认清单为空或重复" }
        val changes = linkedMapOf<String, JSONObject>()
        val confirmed = mutableListOf<String>()
        val failures = linkedMapOf<String, String>()
        for (item in items) {
            try {
                val current = changes[key] ?: row
                val currentDocuments = documents.map { ProfileDocument(it.key, changes[it.key] ?: it.row) }
                changes.putAll(change(key, current, currentDocuments, item.candidate, true, item.sources).rows)
                confirmed += item.candidate.key
            } catch (error: IllegalArgumentException) {
                failures[item.candidate.key] = error.message ?: "候选内容无效"
            } catch (error: IllegalStateException) {
                failures[item.candidate.key] = error.message ?: "候选已变化，请重新查看"
            } catch (error: Exception) {
                // A malformed legacy record must not abort its siblings or leave the UI with a
                // generic save error. Keep the candidate visible and return an actionable reason.
                val reason = error.message?.takeIf { it.isNotBlank() } ?: "候选处理失败，请刷新后重试"
                failures[item.candidate.key] = reason
                dev.jev.wechatmood.core.MoodLog.w("MEMORY_PROFILE_REVIEW_FAILED candidate=${item.candidate.key} reason=$reason")
            }
        }
        return Batch(changes, confirmed, failures)
    }

    private fun sameSubject(row: JSONObject, fact: MemoryFact, incoming: MemoryFact, local: Boolean): Boolean {
        if (fact.proposal != null || !fact.topic.trim().equals(incoming.topic.trim(), true)) return false
        val id = WxidProfiles.wxid(row, fact)
        if (id != null) return id == incoming.wxid
        if (!local) return false
        return fact.speaker == incoming.speaker || (incoming.speaker == "对方" &&
            fact.speaker in setOf("", "未知", "用户录入"))
    }

    private fun clearPending(book: MemoryBook, row: JSONObject, incoming: MemoryFact, candidateKey: String, local: Boolean) {
        book.pending.entries.removeAll { (key, change) ->
            (local && key == candidateKey) || sameSubject(row, change.fact, incoming, local)
        }
    }

    private fun references(row: JSONObject, candidate: UnconfirmedProfileFact, sources: List<ProfileSource>): List<ProfileSource> {
        val group = row.optString("talker").endsWith("@chatroom")
        val originals = sources.filter { it.time > 0 && (if (group) memberWxid(it.speaker) != null else it.speaker == "对方") }
            .associateBy { it.id }
        return evidence(row, candidate = candidate).sources.map { saved ->
            val supplied = originals[saved.id]
            if ((saved.text == null || !saved.complete) && supplied != null) {
                val compatible = (saved.time <= 0 || saved.time == supplied.time) &&
                    (saved.speaker.isBlank() || saved.speaker == "未知" || saved.speaker == supplied.speaker)
                if (compatible) saved.copy(speaker = supplied.speaker, time = supplied.time,
                    text = supplied.text?.takeUnless(String::isBlank) ?: saved.text,
                    complete = if (supplied.text.isNullOrBlank()) saved.complete else supplied.complete,
                    voice = supplied.voice) else saved
            } else saved
        }
    }

    private fun confirmation(row: JSONObject, expected: UnconfirmedProfileFact, sources: List<ProfileSource>): MemoryFact {
        val topic = expected.topic.trim()
        val text = expected.text.trim()
        require(topic.length in 1..32 && text.length in 1..FactEdit.MAX_CHARS &&
            !topic.any(Char::isISOControl) && !text.any(Char::isISOControl) &&
            !MemoryTurn.sensitiveText(topic) && !MemoryTurn.sensitiveText(text)) { "候选内容无效，请忽略后手动核对" }
        val references = references(row, expected, sources)
        val group = row.optString("talker").endsWith("@chatroom")
        val speaker = if (!group) "对方" else {
            val members = (references.map { it.speaker } + expected.speaker).mapNotNull(::memberWxid).distinct()
            check(members.size == 1) { "无法确定候选所属群成员，请核对依据后重试" }
            "$GROUP_MEMBER_PREFIX${members.single()}"
        }
        val source = references.filter { it.speaker == speaker }.maxWithOrNull(compareBy({ it.time }, { it.id }))
        return WxidProfiles.bind(row, MemoryFact(topic, text, source?.text?.take(160) ?: source?.quote.orEmpty(), speaker,
            source?.id ?: expected.sourceIds.filter { it > 0 }.maxOrNull() ?: 0, source?.time ?: 0,
            manual = true, support = expected.sourceIds.count { it > 0 }.coerceAtLeast(1),
            supportIds = expected.sourceIds.filter { it > 0 }.toSet(),
            evidenceSources = FactEvidence.bounded(references.filter { it.speaker == speaker }.map {
                FactEvidenceSource(it.id, it.time, it.speaker, it.quote.ifBlank { it.text.orEmpty().take(160) })
            }), validity = FactValidity.fromModel(expected.validity) ?: FactValidity.DEFAULT))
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
            val pending = requireNotNull(candidate)
            boundedEvidenceIds.addAll(pending.evidenceIds())
            boundedEvidenceIds.forEach { add(ProfileSource(it)) }
        }

        if (candidate != null) {
            // Reuse metadata or a saved excerpt only for the same message ID; neither is full text.
            val snapshots = listOf(row) + if (ProfileTidyPreview.exists(row)) listOf(ProfileTidyPreview.working(row)) else emptyList()
            for (snapshot in snapshots) {
                val book = MemoryStorage.book(snapshot)
                for (known in book.facts.values + book.pending.values.map { it.fact }) {
                    val recorded = FactEvidence.recorded(known) + FactEvidenceSource(known.messageId,
                        FactEvidence.primaryTime(known), known.speaker, known.quote)
                    for (source in recorded) {
                        val saved = references[source.id] ?: continue
                        if ((saved.speaker.isBlank() || saved.speaker == "未知" || saved.speaker == source.speaker) &&
                            (saved.time <= 0 || saved.time == source.time)) references[source.id] = saved.copy(
                            speaker = source.speaker, time = source.time, quote = saved.quote.ifBlank { source.quote })
                    }
                }
            }
        }

        fun message(value: JSONObject) {
            val id = value.optLong("id")
            val saved = references[id] ?: return
            val source = MemoryMessage(id, value.optLong("time"), value.optString("speaker"),
                (value.opt("text") as? String).orEmpty(), complete = value.optBoolean("complete", true),
                image = value.opt("image") as? String, voice = value.optString("kind") == "voice")
            if ((saved.time > 0 && saved.time != source.time) ||
                (saved.speaker.isNotBlank() && saved.speaker != "未知" && saved.speaker != source.speaker)) return
            val attributed = saved.copy(speaker = source.speaker, time = source.time)
            references[id] = if (saved.text == null || (!saved.complete && source.complete))
                attributed.withOriginal(source) else attributed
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
        // Candidate-level attribution is known even if an individual original was pruned.
        if (!candidate?.speaker.isNullOrBlank()) {
            val speaker = requireNotNull(candidate).speaker
            references.replaceAll { _, source -> if (source.speaker.isBlank()) source.copy(speaker = speaker) else source }
        }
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
