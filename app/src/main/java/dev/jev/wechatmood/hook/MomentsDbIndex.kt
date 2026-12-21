package dev.jev.wechatmood.hook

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
    val postType: MomentsPostType = MomentsPostType.classify(text, mediaUrls, type)

    val intercepted: Boolean = sourceType == 0 || text.contains(MomentsContentDecoder.INTERCEPTED_MARKER)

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
    val truncatedTextCount: Int = 0,
) {
    internal val sqlCache = MomentsDbIndexSqlCache()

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

    /** Worker-thread only: count without allocating a second collection of full-library posts. */
    fun countMatches(criteria: MomentsFilterCriteria, labels: MomentsContactLabelSnapshot): Int {
        val filter = criteria.normalized()
        if (!filter.isActive) return posts.size
        return posts.count { post ->
            val time = post.createTimeSeconds.coerceAtLeast(0L) * 1_000L
            (filter.authors.isEmpty() || post.userName in filter.authors) &&
                (filter.labels.isEmpty() || filter.labels.any { label ->
                    label in labels.labelsByAuthor[post.userName].orEmpty() ||
                        label in labels.labelIdsByAuthor[post.userName].orEmpty()
                }) &&
                (!filter.interceptedOnly || post.intercepted) &&
                (filter.dateFrom == null || time >= filter.dateFrom) &&
                (filter.dateTo == null || time <= filter.dateTo) &&
                (filter.types.isEmpty() || post.postType in filter.types) &&
                (filter.tags.isEmpty() || MomentsFilterTags.extract(post.text).any(filter.tags::contains)) &&
                (filter.query.isBlank() || post.text.contains(filter.query, true) ||
                    post.userName.contains(filter.query, true) || post.authorName.contains(filter.query, true) ||
                    post.snsId.contains(filter.query, true))
        }
    }

    internal class Builder {
        private var posts = ArrayList<MomentsDbPost>()
        private val seenSnsIds = HashSet<String>()
        private val users = HashMap<String, String>()
        private var built = false
        var truncatedTextCount = 0
            private set
        var longestText = 0
            private set
        val size: Int get() = posts.size

        fun add(
            snsId: String?,
            userName: String?,
            createTimeSeconds: Long?,
            type: Int?,
            sourceType: Int?,
            content: Any?,
        ): Boolean {
            check(!built) { "Index builder already published" }
            val id = snsId.orEmpty().trim()
            if (id.isNotBlank() && !seenSnsIds.add(id)) return false
            val decodedText = MomentsContentDecoder.decode(content)
            val body = decodedText.takeUnless { it == MomentsContentDecoder.FALLBACK }.orEmpty()
            longestText = maxOf(longestText, body.length)
            if (body.length > MAX_TEXT_LENGTH) truncatedTextCount++
            val text = body.take(MAX_TEXT_LENGTH)
            val rawUser = userName.orEmpty().trim()
            val normalizedUser = users.getOrPut(rawUser) { rawUser }
            posts += MomentsDbPost(
                snsId = id,
                userName = normalizedUser,
                authorName = normalizedUser,
                createTimeSeconds = createTimeSeconds ?: 0L,
                type = type,
                sourceType = sourceType,
                text = text,
                mediaUrls = MomentsExportNaming.extractUrls(text).distinct(),
            )
            return true
        }

        fun authorIds(): Set<String> = users.keys.filterTo(HashSet(), String::isNotBlank)

        fun build(
            contactNames: Map<String, String>,
            handles: Int,
            truncated: Boolean,
            totalRowCount: Int = posts.size,
        ): MomentsDbIndex {
            check(!built) { "Index builder already published" }
            built = true
            val names = contactNames.mapValues { (id, name) -> name.trim().ifBlank { id } }
            val authorCounts = HashMap<String, Int>()
            val typeCounts = HashMap<MomentsPostType, Int>()
            val tagCounts = HashMap<String, Int>()
            var minDate: Long? = null
            var maxDate: Long? = null
            var unresolved = 0
            // Replace each post in the owned list, then transfer that list to the immutable index.
            // Strings/media lists are shared; there is no second full list or searchable-text copy.
            posts.indices.forEach { position ->
                val post = posts[position]
                val name = names[post.userName] ?: post.userName
                if (name != post.authorName) posts[position] = post.copy(authorName = name)
                if (post.userName.isBlank()) unresolved++
                else authorCounts[post.userName] = (authorCounts[post.userName] ?: 0) + 1
                if (post.createTimeSeconds > 0L) {
                    minDate = minDate?.let { minOf(it, post.createTimeSeconds) } ?: post.createTimeSeconds
                    maxDate = maxDate?.let { maxOf(it, post.createTimeSeconds) } ?: post.createTimeSeconds
                }
                typeCounts[post.postType] = (typeCounts[post.postType] ?: 0) + 1
                MomentsFilterTags.extract(post.text).forEach { tag -> tagCounts[tag] = (tagCounts[tag] ?: 0) + 1 }
            }
            val authors = authorCounts.map { (userName, count) ->
                MomentsAuthor(userName, names[userName] ?: userName, count)
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name.ifBlank { it.id } })
            val namedPosts = posts
            posts = ArrayList(0)
            seenSnsIds.clear()
            users.clear()
            return MomentsDbIndex(
                posts = namedPosts,
                authors = authors,
                minCreateTimeSeconds = minDate,
                maxCreateTimeSeconds = maxDate,
                typeCounts = typeCounts,
                tagCounts = tagCounts,
                unresolvedCount = unresolved,
                handles = handles,
                truncated = truncated,
                totalRowCount = totalRowCount.coerceAtLeast(namedPosts.size),
                truncatedTextCount = truncatedTextCount,
            )
        }

        companion object {
            const val MAX_TEXT_LENGTH = 8_000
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
