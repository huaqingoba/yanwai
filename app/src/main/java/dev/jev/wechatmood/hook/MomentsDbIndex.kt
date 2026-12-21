package dev.jev.wechatmood.hook

import android.os.SystemClock
import dev.jev.wechatmood.core.MoodLog
import java.util.concurrent.Executors

internal data class MomentsDbPost(
    val snsId: String,
    val userName: String,
    val authorName: String,
    val createTimeSeconds: Long,
    val type: Int?,
    val sourceType: Int?,
    val text: String,
    val mediaUrls: List<String>,
) {
    val postType: MomentsPostType
        get() = MomentsPostType.classify(text, mediaUrls, type)

    val intercepted: Boolean
        get() = sourceType == 0 || text.contains(MomentsContentDecoder.INTERCEPTED_MARKER)

    fun toSavedMoment(): SavedMoment = SavedMoment(
        snsId = snsId,
        author = MomentsAuthor(userName, authorName),
        createdAt = createTimeSeconds.coerceAtLeast(0L) * 1_000L,
        body = text,
        intercepted = intercepted,
        sourceType = sourceType,
        type = type,
        mediaUrls = mediaUrls,
    )
}

internal data class MomentsDbIndex(
    val posts: List<MomentsDbPost>,
    val authors: List<MomentsAuthor>,
    val minCreateTimeSeconds: Long?,
    val maxCreateTimeSeconds: Long?,
    val typeCounts: Map<MomentsPostType, Int>,
    val tagCounts: Map<String, Int>,
    val unresolvedCount: Int,
    val handles: Int,
    val truncated: Boolean,
    val totalRowCount: Int = posts.size,
) {
    fun toSavedMoments(): List<SavedMoment> = posts.map(MomentsDbPost::toSavedMoment)

    fun matchingSnsIds(criteria: MomentsFilterCriteria): Set<String> {
        val filter = criteria.normalized()
        return posts.asSequence()
            .filter { post ->
                (!filter.interceptedOnly || post.intercepted) &&
                    (filter.types.isEmpty() || post.postType in filter.types) &&
                    (filter.tags.isEmpty() || MomentsFilterTags.extract(post.text).any(filter.tags::contains))
            }
            .map(MomentsDbPost::snsId)
            .filter(String::isNotBlank)
            .toCollection(LinkedHashSet())
    }

    internal class Builder {
        private val posts = ArrayList<MomentsDbPost>()

        fun add(
            snsId: String?,
            userName: String?,
            createTimeSeconds: Long?,
            type: Int?,
            sourceType: Int?,
            content: Any?,
        ) {
            val decodedText = MomentsContentDecoder.decode(content)
            val text = decodedText.takeUnless { it == MomentsContentDecoder.FALLBACK }.orEmpty()
            val normalizedUser = userName.orEmpty().trim()
            posts += MomentsDbPost(
                snsId = snsId.orEmpty().trim(),
                userName = normalizedUser,
                authorName = normalizedUser,
                createTimeSeconds = createTimeSeconds ?: 0L,
                type = type,
                sourceType = sourceType,
                text = text,
                mediaUrls = MomentsExportNaming.extractUrls(text).distinct(),
            )
        }

        fun authorIds(): Set<String> = posts.asSequence()
            .map(MomentsDbPost::userName)
            .filter(String::isNotBlank)
            .toCollection(LinkedHashSet())

        fun build(
            contactNames: Map<String, String>,
            handles: Int,
            truncated: Boolean,
            totalRowCount: Int = posts.size,
        ): MomentsDbIndex {
            val namedPosts = posts.map { post ->
                post.copy(authorName = contactNames[post.userName]?.trim()?.takeIf(String::isNotBlank) ?: post.userName)
            }
            val authorCounts = namedPosts.asSequence()
                .map(MomentsDbPost::userName)
                .filter(String::isNotBlank)
                .groupingBy { it }
                .eachCount()
            val authorsById = namedPosts.asSequence()
                .filter { it.userName.isNotBlank() }
                .associate { it.userName to it.authorName }
            val authors = authorCounts.map { (userName, count) ->
                MomentsAuthor(userName, authorsById[userName] ?: userName, count)
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name.ifBlank { it.id } })
            val validDates = namedPosts.asSequence().map(MomentsDbPost::createTimeSeconds).filter { it > 0L }.toList()
            val typeCounts = namedPosts.groupingBy(MomentsDbPost::postType).eachCount()
            val tagCounts = namedPosts.asSequence()
                .flatMap { MomentsFilterTags.extract(it.text).asSequence() }
                .groupingBy { it }
                .eachCount()
            return MomentsDbIndex(
                posts = namedPosts,
                authors = authors,
                minCreateTimeSeconds = validDates.minOrNull(),
                maxCreateTimeSeconds = validDates.maxOrNull(),
                typeCounts = typeCounts,
                tagCounts = tagCounts,
                unresolvedCount = namedPosts.count { it.userName.isBlank() },
                handles = handles,
                truncated = truncated,
                totalRowCount = totalRowCount.coerceAtLeast(namedPosts.size),
            )
        }
    }

    companion object {
        fun build(
            rows: Iterable<Row>,
            contactNames: Map<String, String> = emptyMap(),
            handles: Int = 1,
            truncated: Boolean = false,
            totalRowCount: Int = -1,
        ): MomentsDbIndex {
            val builder = Builder()
            var rowCount = 0
            rows.forEach { row ->
                builder.add(row.snsId, row.userName, row.createTimeSeconds, row.type, row.sourceType, row.content)
                rowCount++
            }
            return builder.build(
                contactNames = contactNames,
                handles = handles,
                truncated = truncated,
                totalRowCount = totalRowCount.takeIf { it >= 0 } ?: rowCount,
            )
        }
    }

    internal data class Row(
        val snsId: String?,
        val userName: String?,
        val createTimeSeconds: Long?,
        val type: Int?,
        val sourceType: Int?,
        val content: Any?,
    )
}

internal object MomentsDbIndexCache {
    private const val CACHE_TTL_MS = 60_000L
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "yanwai-moments-db-index").apply { isDaemon = true }
    }
    private val callbacks = ArrayList<(MomentsDbIndex?) -> Unit>()
    @Volatile private var cached: MomentsDbIndex? = null
    @Volatile private var cachedAt = 0L
    private var generation = 0
    private var loadingGeneration: Int? = null

    fun current(): MomentsDbIndex? = cached

    fun isFresh(): Boolean = cached != null && SystemClock.elapsedRealtime() - cachedAt < CACHE_TTL_MS

    fun invalidate() {
        synchronized(this) {
            generation++
            cached = null
            cachedAt = 0L
        }
    }

    fun loadAsync(callback: (MomentsDbIndex?) -> Unit) {
        var ready: MomentsDbIndex? = null
        var readyNow = false
        var startGeneration: Int? = null
        synchronized(this) {
            val value = cached
            if (value != null && SystemClock.elapsedRealtime() - cachedAt < CACHE_TTL_MS) {
                ready = value
                readyNow = true
            } else {
                callbacks += callback
                if (loadingGeneration != generation) {
                    loadingGeneration = generation
                    startGeneration = generation
                }
            }
        }
        if (readyNow) {
            callback(ready)
            return
        }
        startGeneration?.let(::scheduleLoad)
    }

    private fun scheduleLoad(token: Int) {
        executor.execute {
            val loaded = runCatching { MomentsDatabaseHistory.loadFilterIndex() }
                .onFailure { MoodLog.e("MOMENTS_FILTER_DB_INDEX_FAILED", it) }
                .getOrNull()
            val outcome = synchronized(this) {
                if (generation != token) {
                    if (loadingGeneration == token) {
                        loadingGeneration = generation
                        emptyList<(MomentsDbIndex?) -> Unit>() to generation
                    } else {
                        emptyList<(MomentsDbIndex?) -> Unit>() to null
                    }
                } else {
                    if (loaded != null) {
                        cached = loaded
                        cachedAt = SystemClock.elapsedRealtime()
                    }
                    loadingGeneration = null
                    callbacks.toList().also { callbacks.clear() } to null
                }
            }
            outcome.first.forEach { it(loaded) }
            outcome.second?.let(::scheduleLoad)
        }
    }
}
