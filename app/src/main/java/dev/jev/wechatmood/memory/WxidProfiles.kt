package dev.jev.wechatmood.memory

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONArray
import org.json.JSONObject

internal const val GROUP_MEMBER_PREFIX = "群成员 · "
private val usernamePattern = Regex("^[A-Za-z0-9_.@-]{4,64}$")

/** WeChat usernames are case-sensitive identifiers. A readable name is never an identity. */
internal fun normalizeWxid(value: String?): String? = value?.trim()?.takeIf {
    usernamePattern.matches(it) && !it.endsWith("@chatroom") && it !in setOf("未知", "未知成员")
}

internal fun memberWxid(speaker: String): String? = speaker.trim().takeIf { it.startsWith(GROUP_MEMBER_PREFIX) }
    ?.removePrefix(GROUP_MEMBER_PREFIX)?.let(::normalizeWxid)

/** Read metadata only: edits always resolve these references against freshly loaded source rows. */
data class ProfileFactOrigin(val contact: String, val factKey: String, val revision: String,
    val talker: String, val name: String) {
    val label: String get() = "来自${if (talker.endsWith("@chatroom")) "群聊" else "私聊"} · ${name.ifBlank { talker }}"
    fun json() = JSONObject().put("contact", contact).put("factKey", factKey).put("revision", revision)
        .put("talker", talker).put("name", name)
    companion object {
        fun read(row: JSONObject) = ProfileFactOrigin(row.getString("contact"), row.getString("factKey"),
            row.getString("revision"), row.getString("talker"), row.optString("name"))
    }
}

data class ProfileFactConflict(val text: String, val quote: String, val time: Long, val source: String) {
    fun json() = JSONObject().put("text", text).put("quote", quote).put("time", time).put("source", source)
    companion object {
        fun read(row: JSONObject) = ProfileFactConflict(row.getString("text"), row.getString("quote"),
            row.getLong("time"), row.getString("source"))
    }
}

internal data class ProfileDocument(val key: String, val row: JSONObject)

/** Projection only: a group keeps its own facts, receipts, role-map speakers and style. */
internal object WxidProfiles {
    fun wxid(row: JSONObject?, fact: MemoryFact): String? = when {
        fact.proposal != null -> null // A shared agreement belongs to its conversation.
        fact.speaker.startsWith(GROUP_MEMBER_PREFIX) -> memberWxid(fact.speaker)
        row == null || row.optString("talker").endsWith("@chatroom") -> null
        fact.speaker in setOf("对方", "用户录入") -> normalizeWxid(row.optString("talker"))
        else -> null
    }

    fun bind(row: JSONObject?, fact: MemoryFact): MemoryFact = fact.copy(wxid = wxid(row, fact))

    fun members(row: JSONObject, additional: Set<String> = emptySet()): Set<String> {
        val talker = row.optString("talker")
        if (!talker.endsWith("@chatroom")) return setOfNotNull(normalizeWxid(talker))
        return buildSet {
            addAll(additional.mapNotNull(::normalizeWxid))
            addAll(MemoryStorage.book(row).facts.values.mapNotNull { wxid(row, it) })
            // A newly observed member can use their existing profile before this group is tidied.
            row.optJSONObject("memberNames")?.keys()?.forEach { normalizeWxid(it)?.let(::add) }
            for (track in LearningTrack.entries) {
                val queue = row.optJSONObject(track.queueField)
                for (field in listOf("pending", "supplement")) queue?.optJSONArray(field)?.objects().orEmpty()
                    .forEach { memberWxid(it.optString("speaker"))?.let(::add) }
            }
        }
    }

    private fun label(row: JSONObject) = row.optString("alias").ifBlank {
        row.optString("name").ifBlank { row.optString("talker") }
    }

    private fun origin(document: ProfileDocument, fact: MemoryFact) = ProfileFactOrigin(document.key, fact.key,
        AnalysisCacheKey.digest(fact.json().toString()), document.row.optString("talker"), label(document.row))

    /** Drop only the exact old member prefix added by the group extractor. */
    internal fun text(fact: MemoryFact): String {
        if (!fact.speaker.startsWith(GROUP_MEMBER_PREFIX)) return fact.text
        val member = fact.speaker.removePrefix(GROUP_MEMBER_PREFIX)
        return listOf("$member：", "$member:", "${fact.speaker}：", "${fact.speaker}:")
            .firstOrNull(fact.text::startsWith)?.let { fact.text.removePrefix(it).trim() } ?: fact.text
    }

    private fun conclusion(fact: MemoryFact) = text(fact).filterNot {
        it.isWhitespace() || it in "。，、；：！？,.!?:;“”\"「」"
    }

    private fun sameFact(a: MemoryFact, b: MemoryFact): Boolean {
        if (a.wxid != b.wxid) return false
        // Deliberately independent user entries must not be collapsed by their shared topic.
        if (a.entryId.isNotBlank() || b.entryId.isNotBlank()) return a.entryId.isNotBlank() && a.entryId == b.entryId
        val left = conclusion(a)
        val right = conclusion(b)
        val near = a.topic.trim().equals(b.topic.trim(), true) && left.isNotEmpty() && right.isNotEmpty() &&
            levenshtein(left, right) <= maxOf(1, minOf(left.length, right.length) / 6)
        return a.identity == b.identity || a.key == b.key || left == right || near ||
            (a.topic.trim().equals(b.topic.trim(), true) &&
                (a.identity.startsWith("legacy:") || b.identity.startsWith("legacy:")))
    }

    private fun levenshtein(left: String, right: String): Int {
        if (left.length < right.length) return levenshtein(right, left)
        var previous = IntArray(right.length + 1) { it }
        var current = IntArray(right.length + 1)
        for (i in left.indices) {
            current[0] = i + 1
            for (j in right.indices) current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1,
                previous[j] + if (left[i] == right[j]) 0 else 1)
            val swap = previous; previous = current; current = swap
        }
        return previous[right.length]
    }

    fun aggregate(key: String, row: JSONObject, documents: List<ProfileDocument>,
        additional: Set<String> = emptySet()): List<MemoryFact> {
        val members = members(row, additional)
        val account = row.optString("account")
        val group = row.optString("talker").endsWith("@chatroom")
        val local = ProfileDocument(key, row)
        val rows = listOf(local) + documents.filter { it.key != key && account.isNotBlank() && it.row.optString("account") == account }
        val names = linkedMapOf<String, String>()
        // Saved private remarks/nicknames are a useful fallback even for old group facts.
        for (document in rows) {
            normalizeWxid(document.row.optString("talker"))?.let { id ->
                label(document.row).takeIf { it.isNotBlank() && it != id }?.let { names.putIfAbsent(id, it) }
            }
        }
        val buckets = mutableListOf<MutableList<MemoryFact>>()
        val unbound = mutableListOf<MemoryFact>()
        for (document in rows) for (raw in MemoryStorage.book(document.row).facts.values) {
            val id = wxid(document.row, raw)
            if (id == null || id !in members) {
                if (document.key == key) unbound += raw.copy(origins = listOf(origin(document, raw)))
                continue
            }
            val projected = raw.copy(speaker = if (group) "$GROUP_MEMBER_PREFIX$id" else "对方", text = text(raw),
                wxid = id, memberName = names[id] ?: raw.memberName.ifBlank {
                    row.optJSONObject("memberNames")?.optString(id).orEmpty()
                }, origins = listOf(origin(document, raw)), conflicts = emptyList())
            val matching = buckets.filter { bucket -> bucket.any { sameFact(it, projected) } }
            if (matching.isEmpty()) buckets += mutableListOf(projected) else {
                val bucket = matching.first()
                matching.drop(1).forEach { bucket.addAll(it); buckets.remove(it) }
                bucket += projected
            }
        }
        return unbound + buckets.map { merge(it, key) }
    }

    /** Replay the existing relation rules across snapshots without writing synthetic history to disk. */
    private fun merge(values: List<MemoryFact>, localKey: String): MemoryFact {
        val ordered = values.sortedWith(compareBy<MemoryFact>({ it.time }, { it.messageId }, { it.origins.first().contact }))
        var current = ordered.first()
        val conflicts = mutableListOf<ProfileFactConflict>()
        for (next in ordered.drop(1)) {
            val same = conclusion(current) == conclusion(next)
            if (current.manual && !next.manual) continue
            if (next.manual && (!current.manual || next.time >= current.time)) {
                current = next
                conflicts.clear()
            } else if (same) {
                current = current.copy(support = maxOf(current.support, next.support),
                    time = maxOf(current.time, next.time))
            } else if (!current.manual) when (next.relation) {
                FactRelation.CONTRADICTION -> conflicts += ProfileFactConflict(next.text, next.quote, next.time,
                    next.origins.first().label)
                FactRelation.STATE_UPDATE, FactRelation.SUPPLEMENT, FactRelation.REINFORCEMENT, FactRelation.RESTORED -> {
                    current = next.copy(versions = (current.historyWithCurrent() + next.historyWithCurrent()).distinctBy { it.id })
                    conflicts.clear()
                }
                FactRelation.ENDED -> {
                    // An ended fact already carries the source row's archived review in normal writes.
                    current = next
                    conflicts.clear()
                }
                null -> conflicts += ProfileFactConflict(next.text, next.quote, next.time, next.origins.first().label)
            }
        }
        val primary = current.origins.first()
        val origins = values.flatMap { it.origins }.distinctBy { it.contact to it.factKey }
            .sortedWith(compareBy<ProfileFactOrigin> { if (it == primary) 0 else if (it.contact == localKey) 1 else 2 }
                .thenBy { it.contact }.thenBy { it.factKey })
        return current.copy(origins = origins, conflicts = conflicts.distinctBy { it.text },
            important = values.any { it.important })
    }

    /** Validate every source before preparing any write; all returned rows commit together. */
    fun change(key: String, row: JSONObject, documents: List<ProfileDocument>, expected: List<MemoryFact>,
        operation: (MemoryBook, MemoryFact, MemoryFact) -> Unit): Map<String, JSONObject> {
        require(expected.isNotEmpty() && expected.distinctBy { it.key }.size == expected.size)
        val current = aggregate(key, row, documents)
        check(expected.all { it in current }) { "有档案已更新或删除，请重新查看后再保存" }
        val originals = (documents + ProfileDocument(key, row)).associateBy { it.key }
        val changes = linkedMapOf<String, JSONObject>()
        for (view in expected) for (source in view.origins) {
            val document = checkNotNull(originals[source.contact]) { "来源会话已移除，请重新查看" }
            val original = checkNotNull(MemoryStorage.book(document.row).facts[source.factKey]) { "来源档案已删除，请重新查看" }
            check(origin(document, original) == source) { "来源档案已更新，请重新查看" }
            val target = changes.getOrPut(source.contact) { JSONObject(document.row.toString()) }
            val book = MemoryStorage.book(target)
            val fact = checkNotNull(book.facts[source.factKey])
            operation(book, fact, view)
            MemoryStorage.storeBook(target, book)
        }
        return changes
    }

    fun edit(key: String, row: JSONObject, documents: List<ProfileDocument>, edits: List<FactEdit>): Map<String, JSONObject> {
        // Validate input before even mutating the detached copies.
        edits.forEach { require(it.text == null || it.text.trim().length in 1..FactEdit.MAX_CHARS) {
            "档案内容需为 1～${FactEdit.MAX_CHARS} 字"
        } }
        return change(key, row, documents, edits.map { it.expected }) { book, fact, view ->
            val edit = edits.first { it.expected == view }
            check(book.correct(listOf(FactEdit(fact, edit.text, edit.important, edit.longTerm))))
        }
    }

    fun evidence(key: String, row: JSONObject, documents: List<ProfileDocument>, expected: MemoryFact): ProfileFactEvidence {
        check(expected in aggregate(key, row, documents)) { "档案已更新，请重新查看" }
        val rows = (documents + ProfileDocument(key, row)).associateBy { it.key }
        val evidence = expected.origins.map { source ->
            val document = checkNotNull(rows[source.contact])
            val fact = checkNotNull(MemoryStorage.book(document.row).facts[source.factKey])
            ProfileFactReview.evidence(document.row, fact = fact)
        }
        return ProfileFactEvidence(expected.topic, evidence.flatMap { it.sources }.distinctBy { it.id },
            supportCount = expected.support, evidenceType = evidence.firstOrNull()?.evidenceType.orEmpty(),
            evidenceIds = evidence.flatMapTo(linkedSetOf()) { it.evidenceIds },
            sourceLabels = expected.origins.map { it.label }.distinct())
    }
}
