package dev.jev.wechatmood.hook

import java.util.Calendar
import java.util.TimeZone

internal enum class MomentsPostType(val label: String) {
    IMAGE("图片"),
    VIDEO("视频"),
    TEXT("文字"),
    LINK("链接");

    companion object {
        fun classify(
            body: String,
            mediaUrls: Collection<String> = emptyList(),
            type: Int? = null,
            hasVideo: Boolean = false,
            hasImage: Boolean = false,
        ): MomentsPostType {
            val urls = mediaUrls + MomentsExportNaming.extractUrls(body)
            if (hasVideo || type == 3 || urls.any { MomentsExportNaming.mediaKind(it) == MediaKind.VIDEO }) return VIDEO
            if (hasImage || type == 2 || urls.any { MomentsExportNaming.mediaKind(it) == MediaKind.IMAGE }) return IMAGE
            if (type == 5) return LINK
            if (MomentsExportNaming.extractUrls(body).isNotEmpty()) return LINK
            return TEXT
        }
    }
}

internal data class MomentsFilterCriteria(
    val authors: Set<String> = emptySet(),
    val interceptedOnly: Boolean = false,
    val dateFrom: Long? = null,
    val dateTo: Long? = null,
    val types: Set<MomentsPostType> = emptySet(),
    val tags: Set<String> = emptySet(),
    val query: String = "",
    val labels: Set<String> = emptySet(),
) {
    val hasPostConstraints: Boolean
        get() = dateFrom != null || dateTo != null || types.isNotEmpty() || tags.isNotEmpty() ||
            query.isNotBlank() || labels.isNotEmpty()

    val isActive: Boolean
        get() = authors.isNotEmpty() || interceptedOnly || hasPostConstraints

    fun normalized(): MomentsFilterCriteria = copy(
        authors = MomentsFilterLogic.normalizedSelection(authors),
        types = types.toSet(),
        tags = tags.map(String::trim).filter(String::isNotBlank).toSet(),
        query = query.trim(),
        labels = labels.map(String::trim).filter(String::isNotBlank).toSet(),
    )
}

internal object MomentsFilterDates {
    private val zone = TimeZone.getTimeZone("Asia/Shanghai")

    fun startOfDay(timestamp: Long): Long = calendar(timestamp).apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    fun endOfDay(timestamp: Long): Long = calendar(startOfDay(timestamp)).apply {
        add(Calendar.DAY_OF_MONTH, 1)
        add(Calendar.MILLISECOND, -1)
    }.timeInMillis

    fun recentDays(now: Long, days: Int): Pair<Long, Long> {
        require(days > 0)
        val from = calendar(startOfDay(now)).apply { add(Calendar.DAY_OF_MONTH, -(days - 1)) }.timeInMillis
        return from to endOfDay(now)
    }

    fun dateBoundary(year: Int, month: Int, day: Int, endOfDay: Boolean): Long {
        val selected = Calendar.getInstance(zone).apply {
            clear()
            set(year, month, day, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return if (endOfDay) endOfDay(selected) else selected
    }

    fun parts(timestamp: Long): Triple<Int, Int, Int> {
        val value = calendar(timestamp)
        return Triple(value.get(Calendar.YEAR), value.get(Calendar.MONTH), value.get(Calendar.DAY_OF_MONTH))
    }

    private fun calendar(timestamp: Long): Calendar = Calendar.getInstance(zone).apply { timeInMillis = timestamp }
}

internal object MomentsFilterTags {
    private val pattern = Regex("#[^#\\s]{1,30}#?")

    fun extract(body: String): Set<String> = if ('#' !in body) emptySet() else pattern.findAll(body)
        .map { it.value.removePrefix("#").removeSuffix("#").trim() }
        .filter(String::isNotBlank)
        .toCollection(LinkedHashSet())
}

internal object MomentsFilterCriteriaCodec {
    fun encode(
        criteria: MomentsFilterCriteria,
        authorKey: String,
        interceptedKey: String,
        labelsKey: String = MomentsFilterState.KEY_CONTACT_LABELS,
    ): Map<String, Any> {
        val value = criteria.normalized()
        return buildMap {
            put(authorKey, value.authors)
            put(interceptedKey, value.interceptedOnly)
            put(MomentsFilterState.KEY_TYPES, value.types.map { it.name }.toSet())
            put(MomentsFilterState.KEY_TAGS, value.tags)
            put(MomentsFilterState.KEY_QUERY, value.query)
            put(labelsKey, value.labels)
            value.dateFrom?.let { put(MomentsFilterState.KEY_DATE_FROM, it) }
            value.dateTo?.let { put(MomentsFilterState.KEY_DATE_TO, it) }
        }
    }

    fun decode(
        values: Map<String, *>,
        authorKey: String,
        interceptedKey: String,
        labelsKey: String = MomentsFilterState.KEY_CONTACT_LABELS,
    ): MomentsFilterCriteria {
        val types = (values[MomentsFilterState.KEY_TYPES] as? Set<*>)
            .orEmpty().filterIsInstance<String>().mapNotNull { runCatching { MomentsPostType.valueOf(it) }.getOrNull() }.toSet()
        val tags = (values[MomentsFilterState.KEY_TAGS] as? Set<*>)
            .orEmpty().filterIsInstance<String>().toSet()
        return MomentsFilterCriteria(
            authors = (values[authorKey] as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty(),
            interceptedOnly = values[interceptedKey] as? Boolean ?: false,
            dateFrom = values[MomentsFilterState.KEY_DATE_FROM] as? Long,
            dateTo = values[MomentsFilterState.KEY_DATE_TO] as? Long,
            types = types,
            tags = tags,
            query = values[MomentsFilterState.KEY_QUERY] as? String ?: "",
            labels = (values[labelsKey] as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty(),
        ).normalized()
    }
}
