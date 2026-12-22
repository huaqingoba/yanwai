package dev.jev.wechatmood.hook

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Immutable data shared by the live timeline filter and the WeKit archive view. */
internal data class MomentsAuthor(
    val id: String,
    val name: String = id,
    val postCount: Int = 0,
) {
    val label: String
        get() = name.takeIf(String::isNotBlank)?.let { value ->
            if (value == id || id.isBlank()) value else "$value · $id"
        } ?: id
}

internal data class MomentsTimelineCandidate(val hasAdapter: Boolean, val itemCount: Int)

internal object MomentsTimelineSelection {
    fun choose(candidates: List<MomentsTimelineCandidate>, hasLegacyList: Boolean): Int? =
        candidates.indexOfFirst { it.hasAdapter && it.itemCount > 0 }.takeIf { it >= 0 }
            ?: if (hasLegacyList) null
            else candidates.indexOfFirst(MomentsTimelineCandidate::hasAdapter).takeIf { it >= 0 }
                ?: candidates.indices.firstOrNull()

    fun adapterChanged(wrappedSource: Any?, currentAdapter: Any?): Boolean =
        currentAdapter != null && wrappedSource !== currentAdapter

    fun attachmentLog(adapterName: String, count: Int): String =
        "MOMENTS_FILTER_RECYCLER_ATTACHED adapter=$adapterName count=$count mode=hooked"
}

internal data class SavedMoment(
    val snsId: String,
    val author: MomentsAuthor,
    val createdAt: Long,
    val body: String,
    val intercepted: Boolean,
    val sourceType: Int? = null,
    val type: Int? = null,
    val attrBuf: ByteArray? = null,
    val postBuf: ByteArray? = null,
    val mediaUrls: List<String> = emptyList(),
    val comments: List<String> = emptyList(),
) {
    fun searchableText(): String = listOf(author.id, author.name, body, snsId).joinToString(" ")
}

internal fun MomentsFeedItem.toSavedMoment(): SavedMoment = SavedMoment(
    snsId = snsId,
    author = author,
    createdAt = createdAt,
    body = body,
    intercepted = intercepted,
    sourceType = sourceType,
    type = type,
    mediaUrls = (mediaUrls + MomentsExportNaming.extractUrls(body)).distinct(),
    comments = comments,
)

internal object MomentsFilterLogic {
    fun normalizedSelection(selection: Set<String>): Set<String> = selection
        .map(String::trim)
        .filter(String::isNotBlank)
        .toSet()

    fun matchesAuthor(authorId: String?, selected: Set<String>): Boolean =
        selected.isEmpty() || (authorId != null && authorId in selected)

    fun matchesLiveFilter(
        authorId: String?,
        intercepted: Boolean,
        selected: Set<String>,
        interceptedOnly: Boolean,
    ): Boolean = (authorId == null || matchesAuthor(authorId, selected)) &&
        (!interceptedOnly || intercepted)

    fun shouldShowUnresolvedAuthorHint(count: Int, selected: Set<String>): Boolean =
        count > 0 && selected.isEmpty()

    fun isIntercepted(sourceType: Int?, values: Iterable<Any?>): Boolean =
        sourceType == 0 || values.any(MomentsContentDecoder::isIntercepted)

    fun filteredPositions(authorIds: List<String?>, selected: Set<String>): List<Int> = authorIds.indices.filter { position ->
        val authorId = authorIds[position]
        authorId == null || matchesAuthor(authorId, selected)
    }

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

    fun visibleAuthorIds(authors: Collection<MomentsAuthor>, query: String): Set<String> =
        filterAuthors(authors, query).map { it.id }.filter(String::isNotBlank).toSet()

    fun filterMoments(
        moments: Collection<SavedMoment>,
        selected: Set<String>,
        query: String,
        interceptedOnly: Boolean = false,
    ): List<SavedMoment> = filterMoments(
        moments,
        MomentsFilterCriteria(authors = selected, query = query, interceptedOnly = interceptedOnly),
    )

    fun filterMoments(
        moments: Collection<SavedMoment>,
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
    ): List<SavedMoment> = moments
        .filter { matches(it, criteria, contactLabels) }
        .sortedByDescending { it.createdAt }

    fun matches(
        moment: SavedMoment,
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
    ): Boolean {
        val filter = criteria.normalized()
        return matchesAuthor(moment.author.id, filter.authors) &&
            matchesContactLabels(moment.author.id, filter.labels, contactLabels) &&
            (!filter.interceptedOnly || moment.intercepted || moment.sourceType == 0) &&
            (filter.dateFrom == null || moment.createdAt >= filter.dateFrom) &&
            (filter.dateTo == null || moment.createdAt <= filter.dateTo) &&
            (filter.types.isEmpty() || MomentsPostType.classify(moment.body, moment.mediaUrls, moment.type) in filter.types) &&
            (filter.tags.isEmpty() || MomentsFilterTags.extract(moment.body).any(filter.tags::contains)) &&
            matchesSearch(moment, filter.query)
    }

    fun matchesLivePost(
        post: MomentsFeedItem,
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
        indexedPostsBySnsId: Map<String, MomentsDbPost>? = null,
    ): Boolean {
        // Database query rows can expose an empty description or a wxid instead of the body.
        val indexed = if (criteria.query.isNotBlank()) {
            indexedPostsBySnsId?.get(MomentsSnsId.canonical(post.snsId))
        } else null
        return if (indexed != null) matches(indexed, criteria, contactLabels)
            else matches(post.toSavedMoment(), criteria, contactLabels)
    }

    /** Uses the same decoded fields and per-field keyword checks as MomentsDbIndex.countMatches. */
    fun matches(
        post: MomentsDbPost,
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
    ): Boolean {
        val filter = criteria.normalized()
        val time = post.createTimeSeconds.coerceAtLeast(0L) * 1_000L
        return matchesAuthor(post.userName, filter.authors) &&
            matchesContactLabels(post.userName, filter.labels, contactLabels) &&
            (!filter.interceptedOnly || post.intercepted) &&
            (filter.dateFrom == null || time >= filter.dateFrom) &&
            (filter.dateTo == null || time <= filter.dateTo) &&
            (filter.types.isEmpty() || post.postType in filter.types) &&
            (filter.tags.isEmpty() || MomentsFilterTags.extract(post.text).any(filter.tags::contains)) &&
            (filter.query.isBlank() || post.text.contains(filter.query, true) ||
                post.userName.contains(filter.query, true) || post.authorName.contains(filter.query, true) ||
                post.snsId.contains(filter.query, true))
    }

    /** Mapping-local lookup: one index scan, with at most one entry per current candidate ID. */
    fun indexedPostsForCandidates(
        candidates: Sequence<MomentsFeedItem?>,
        criteria: MomentsFilterCriteria,
        index: MomentsDbIndex?,
    ): Map<String, MomentsDbPost>? {
        if (criteria.query.isBlank() || index == null) return null
        val candidateIds = candidates.mapNotNull { it?.snsId?.let(MomentsSnsId::canonical) }
            .filter(String::isNotBlank).toHashSet()
        if (candidateIds.isEmpty()) return emptyMap()
        val matches = HashMap<String, MomentsDbPost>()
        // A partial index can still resolve its known rows; other candidates keep the live fallback.
        for (post in index.posts) {
            val id = MomentsSnsId.canonical(post.snsId)
            if (id in candidateIds) matches[id] = post
        }
        return matches
    }

    private fun matchesContactLabels(
        authorId: String,
        selected: Set<String>,
        contactLabels: MomentsContactLabelSnapshot,
    ): Boolean = selected.isEmpty() || selected.any { label ->
        label in contactLabels.labelsByAuthor[authorId].orEmpty() ||
            label in contactLabels.labelIdsByAuthor[authorId].orEmpty()
    }

    fun matchesUnresolvedLive(authorId: String?, intercepted: Boolean, criteria: MomentsFilterCriteria): Boolean =
        !criteria.hasPostConstraints &&
            (criteria.authors.isEmpty() || authorId != null && authorId in criteria.authors) &&
            (!criteria.interceptedOnly || intercepted)

    fun selectedOrAll(authors: Collection<MomentsAuthor>, selectAll: Boolean): Set<String> =
        if (selectAll) authors.map { it.id }.filter(String::isNotBlank).toSet() else emptySet()
}

/** Merge complementary database/contact and live timeline fields before applying the current filter. */
internal object MomentsExportMomentCollection {
    fun mergeAndFilter(
        indexed: Collection<SavedMoment>,
        loaded: Collection<SavedMoment>,
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
    ): List<SavedMoment> {
        val merged = LinkedHashMap<String, SavedMoment>()
        loaded.forEach { moment ->
            val identity = MomentsExportNaming.exportIdentity(moment)
            merged[identity] = merged[identity]?.let { merge(moment, it) } ?: moment
        }
        indexed.forEach { moment ->
            val identity = MomentsExportNaming.exportIdentity(moment)
            merged[identity] = merged[identity]?.let { merge(moment, it) } ?: moment
        }
        return MomentsFilterLogic.filterMoments(merged.values, criteria, contactLabels)
    }

    private fun merge(indexed: SavedMoment, loaded: SavedMoment): SavedMoment {
        val authorId = indexed.author.id.takeIf(String::isNotBlank) ?: loaded.author.id
        fun validName(author: MomentsAuthor): String? = author.name.trim()
            .takeIf { it.isNotBlank() && it != author.id.trim() && it != authorId.trim() }
        val authorName = validName(loaded.author) ?: validName(indexed.author) ?: authorId
        return indexed.copy(
            snsId = MomentsSnsId.canonical(indexed.snsId).ifBlank { MomentsSnsId.canonical(loaded.snsId) },
            author = MomentsAuthor(authorId, authorName, maxOf(indexed.author.postCount, loaded.author.postCount)),
            createdAt = indexed.createdAt.takeIf { it > 0L } ?: loaded.createdAt,
            body = listOf(loaded.body, indexed.body).filter(String::isNotBlank).maxByOrNull(String::length).orEmpty(),
            intercepted = indexed.intercepted || loaded.intercepted || indexed.sourceType == 0 || loaded.sourceType == 0,
            sourceType = indexed.sourceType ?: loaded.sourceType,
            type = indexed.type ?: loaded.type,
            attrBuf = indexed.attrBuf ?: loaded.attrBuf,
            postBuf = indexed.postBuf ?: loaded.postBuf,
            mediaUrls = (loaded.mediaUrls + indexed.mediaUrls).distinct(),
            comments = (loaded.comments + indexed.comments).distinct(),
        )
    }
}

internal object MomentsContentDecoder {
    const val INTERCEPTED_MARKER = "[拦截删除]"
    internal const val FALLBACK = "（正文暂无法从 SnsObject protobuf 提取）"
    private val markerBytes = INTERCEPTED_MARKER.toByteArray(StandardCharsets.UTF_8)

    private data class Varint(val value: Long, val nextOffset: Int)
    private data class TextField(val number: Int, val text: String?)

    fun decode(value: Any?): String {
        if (value is ByteArray) return decodeSnsObject(value)
        val text = value?.toString()?.takeIf(String::isNotBlank)
        return format(text, isIntercepted(value))
    }

    fun decodeMedia(value: Any?): List<MomentsSnsMedia> = MomentsSnsMediaDecoder.decode(value)

    fun isIntercepted(value: Any?): Boolean = when (value) {
        is ByteArray -> containsMarker(value)
        else -> value?.toString()?.contains(INTERCEPTED_MARKER) == true
    }

    private fun decodeSnsObject(bytes: ByteArray): String {
        if (bytes.isEmpty()) return FALLBACK
        val start = if (bytes.size >= 4 && bytes[0].toInt() == 0) 4 else 0
        val fields = readTextFields(bytes, start)
        val body = fields.asSequence()
            .filter { it.number == 5 }
            .mapNotNull { it.text?.let(::readableText) }
            .firstOrNull()
            ?: fields.asSequence()
                .filter { it.number != 5 }
                .mapNotNull { it.text?.let(::fallbackText) }
                .firstOrNull()
        val location = MomentsContentLocation.decode(bytes)
        val combined = listOfNotNull(body, location).joinToString("\n").takeIf(String::isNotBlank)
        return format(combined, containsMarker(bytes))
    }

    private fun readTextFields(bytes: ByteArray, start: Int): List<TextField> {
        val fields = ArrayList<TextField>()
        var offset = start
        while (offset < bytes.size) {
            val tag = readVarint(bytes, offset) ?: break
            offset = tag.nextOffset
            val fieldNumber = tag.value ushr 3
            if (fieldNumber !in 1L..536_870_911L) break
            when ((tag.value and 7L).toInt()) {
                0 -> {
                    val next = readVarint(bytes, offset) ?: break
                    offset = next.nextOffset
                }
                1 -> {
                    if (bytes.size - offset < 8) break
                    offset += 8
                }
                2 -> {
                    val length = readVarint(bytes, offset) ?: break
                    offset = length.nextOffset
                    if (length.value < 0L || length.value > (bytes.size - offset).toLong()) break
                    val count = length.value.toInt()
                    fields += TextField(fieldNumber.toInt(), decodeUtf8(bytes, offset, count))
                    offset += count
                }
                5 -> {
                    if (bytes.size - offset < 4) break
                    offset += 4
                }
                else -> break
            }
        }
        return fields
    }

    private fun readVarint(bytes: ByteArray, start: Int): Varint? {
        var value = 0L
        var offset = start
        for (index in 0 until 10) {
            if (offset >= bytes.size) return null
            val next = bytes[offset++].toInt() and 0xff
            if (index == 9 && next > 1) return null
            value = value or ((next and 0x7f).toLong() shl (index * 7))
            if (next and 0x80 == 0) return Varint(value, offset)
        }
        return null
    }

    private fun decodeUtf8(bytes: ByteArray, offset: Int, length: Int): String? = runCatching {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, length))
            .toString()
    }.getOrNull()

    private fun readableText(value: String): String? = value.trim().takeIf { text ->
        text.isNotBlank() && text.none { it.isISOControl() && it !in "\n\r\t" }
    }

    private fun fallbackText(value: String): String? {
        val text = readableText(value) ?: return null
        if (text.startsWith("wxid_", ignoreCase = true) || text.startsWith("gh_", ignoreCase = true)) return null
        val hasCjk = text.any { it.code in 0x2E80..0x9FFF || it.code in 0xF900..0xFAFF }
        val hasWhitespace = text.any { it.isWhitespace() }
        val hasSentencePunctuation = text.any { it in "，。！？；：,.!?;:" }
        return text.takeIf { hasCjk || hasWhitespace || hasSentencePunctuation }
    }

    private fun format(body: String?, intercepted: Boolean): String {
        val text = body?.let(::readableText)
        val hasMarker = intercepted || text?.contains(INTERCEPTED_MARKER) == true
        val cleanBody = text.orEmpty().replace(INTERCEPTED_MARKER, "").trim()
        return when {
            cleanBody.isNotBlank() && hasMarker -> "$INTERCEPTED_MARKER $cleanBody"
            cleanBody.isNotBlank() -> cleanBody
            hasMarker -> INTERCEPTED_MARKER
            else -> FALLBACK
        }
    }

    private fun containsMarker(bytes: ByteArray): Boolean {
        if (bytes.size < markerBytes.size) return false
        for (start in 0..bytes.size - markerBytes.size) {
            var matches = true
            for (index in markerBytes.indices) {
                if (bytes[start + index] != markerBytes[index]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
        }
        return false
    }
}
