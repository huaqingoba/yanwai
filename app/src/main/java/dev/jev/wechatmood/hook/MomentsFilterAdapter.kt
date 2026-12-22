package dev.jev.wechatmood.hook

import android.database.DataSetObserver
import android.widget.BaseAdapter
import android.widget.ListAdapter
import android.widget.ListView
import dev.jev.wechatmood.core.MoodLog
import java.lang.ref.WeakReference

/** Keeps WeChat's adapter and view holders intact while presenting only matching post positions. */
internal class MomentsFilterAdapter(
    val source: ListAdapter,
    private val list: ListView,
    private val selectedCriteria: () -> MomentsFilterCriteria,
    private val onMappingChanged: (Collection<MomentsAuthor>, Int, Collection<MomentsFeedItem>) -> Unit,
    private val indexProvider: () -> MomentsDbIndex? = { null },
) : BaseAdapter() {
    private var dirty = true
    private var mappedPositions = IntArray(0)
    private var lastCriteria = MomentsFilterCriteria()
    private var lastIndex: WeakReference<MomentsDbIndex>? = null
    private var lastIndexAvailable = false
    private var lastAuthors = emptyList<MomentsAuthor>()
    private var lastLoadedPosts = emptyList<MomentsFeedItem>()
    private var lastUnresolvedCount = 0
    private var lastMappingDiagnostic: String? = null
    private val fallbackNames = HashMap<Int, String?>()
    private val loggedItemResolutions = HashSet<String>()
    private val feedItemCache = MomentsFeedItemCache()

    private data class SourceItem(
        val position: Int,
        val post: MomentsFeedItem?,
        val fallbackName: String?,
    )

    val authors: List<MomentsAuthor>
        get() {
            ensureMapping()
            return lastAuthors
        }

    val unresolvedCount: Int
        get() {
            ensureMapping()
            return lastUnresolvedCount
        }

    val filteredPosts: List<MomentsFeedItem>
        get() {
            ensureMapping()
            return mappedPositions.asSequence().mapNotNull { position ->
                feedItemCache.get(source.getItem(position))
            }.toList()
        }

    val loadedPosts: List<MomentsFeedItem>
        get() {
            ensureMapping()
            return lastLoadedPosts
        }

    private val sourceObserver = object : DataSetObserver() {
        override fun onChanged() {
            dirty = true
            fallbackNames.clear()
            feedItemCache.clear()
            notifyDataSetChanged()
        }

        override fun onInvalidated() {
            dirty = true
            fallbackNames.clear()
            feedItemCache.clear()
            notifyDataSetInvalidated()
        }
    }

    init {
        runCatching { source.registerDataSetObserver(sourceObserver) }
    }

    fun refresh() {
        dirty = true
        notifyDataSetChanged()
    }

    fun close() {
        runCatching { source.unregisterDataSetObserver(sourceObserver) }
        feedItemCache.clear()
    }

    override fun getCount(): Int {
        ensureMapping()
        return mappedPositions.size
    }

    override fun getItem(position: Int): Any? {
        ensureMapping()
        return source.getItem(mappedPositions[position])
    }

    override fun getItemId(position: Int): Long {
        ensureMapping()
        return source.getItemId(mappedPositions[position])
    }

    override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
        ensureMapping()
        return source.getView(mappedPositions[position], convertView, parent)
    }

    override fun getItemViewType(position: Int): Int {
        ensureMapping()
        return source.getItemViewType(mappedPositions[position])
    }

    override fun getViewTypeCount(): Int = source.viewTypeCount

    override fun hasStableIds(): Boolean = source.hasStableIds()

    override fun areAllItemsEnabled(): Boolean = source.areAllItemsEnabled()

    override fun isEnabled(position: Int): Boolean {
        ensureMapping()
        return source.isEnabled(mappedPositions[position])
    }

    override fun isEmpty(): Boolean = count == 0

    private fun ensureMapping() {
        val criteria = selectedCriteria().normalized()
        val index = if (criteria.query.isNotBlank()) indexProvider() else null
        if (!dirty && criteria == lastCriteria && (index != null) == lastIndexAvailable &&
            (index == null || index === lastIndex?.get())) return
        val contactLabels = MomentsContactLabelCache.snapshot()
        val sourceCount = runCatching { source.count }.getOrDefault(0).coerceAtLeast(0)
        val items = ArrayList<SourceItem>(sourceCount)
        var snsInfoCount = 0
        var rowAuthorCount = 0
        var unresolvedCount = 0
        for (position in 0 until sourceCount) {
            val item = runCatching { source.getItem(position) }.getOrNull()
            val post = feedItemCache.get(item)
            val fallbackName = if (post?.author?.id.isNullOrBlank()) rowFallbackName(position) else null
            val hasSnsAuthor = !post?.author?.id.isNullOrBlank()
            val resolution = when {
                hasSnsAuthor -> "snsInfo"
                !fallbackName.isNullOrBlank() -> "rowAuthor"
                else -> "unresolved"
            }
            logItemResolution(item, resolution)
            when (resolution) {
                "snsInfo" -> snsInfoCount++
                "rowAuthor" -> rowAuthorCount++
                else -> unresolvedCount++
            }
            items += SourceItem(position, post, fallbackName)
        }

        val canonicalAuthors = LinkedHashMap<String, MomentsAuthor>()
        items.mapNotNull { it.post?.author?.takeIf { author -> author.id.isNotBlank() } }
            .forEach { author -> putAuthor(canonicalAuthors, author) }
        val canonicalIdsByName = canonicalAuthors.values.groupBy { normalizedName(it) }
            .mapValues { (_, authors) -> authors.map { it.id }.toSet() }
        val authorsByPosition = HashMap<Int, MomentsAuthor>()
        val authors = LinkedHashMap(canonicalAuthors)
        for (item in items) {
            val postAuthor = item.post?.author?.takeIf { it.id.isNotBlank() }
            val author = postAuthor ?: item.fallbackName?.let { name ->
                val matchingIds = canonicalIdsByName[normalizedName(name)].orEmpty()
                when {
                    matchingIds.size == 1 -> canonicalAuthors[matchingIds.single()]
                    matchingIds.size > 1 -> null
                    else -> MomentsAuthor(name, name)
                }
            }
            if (author != null) {
                authorsByPosition[item.position] = author
                putAuthor(authors, author)
            }
        }

        val indexedPosts = MomentsFilterLogic.indexedPostsForCandidates(items.asSequence().map { it.post }, criteria, index)
        val positions = ArrayList<Int>()
        for (item in items) {
            val authorId = authorsByPosition[item.position]?.id
            val matches = item.post?.let { MomentsFilterLogic.matchesLivePost(it, criteria, contactLabels, indexedPosts) }
                ?: MomentsFilterLogic.matchesUnresolvedLive(authorId, false, criteria)
            if (matches) {
                positions += item.position
            }
        }
        mappedPositions = positions.toIntArray()
        lastCriteria = criteria
        lastIndex = index?.let { WeakReference(it) }
        lastIndexAvailable = index != null
        dirty = false
        val nextAuthors = authors.values.toList()
        val nextLoadedPosts = items.mapNotNull { it.post }
        val selectionKey = java.lang.Integer.toHexString(criteria.authors.sorted().joinToString("\u0000").hashCode())
        val nextUnresolvedCount = unresolvedCount
        val diagnostic = "sourceCount=$sourceCount authors=${nextAuthors.size} selected=${criteria.authors.size} " +
            "selectionKey=$selectionKey interceptedOnly=${criteria.interceptedOnly} dateFrom=${criteria.dateFrom} " +
            "dateTo=${criteria.dateTo} types=${criteria.types.map { it.name }.sorted()} tags=${criteria.tags.sorted()} " +
            "labels=${criteria.labels.sorted()} queryActive=${criteria.query.isNotBlank()} included=${positions.size} " +
            "snsInfo=$snsInfoCount rowAuthor=$rowAuthorCount unresolved=$nextUnresolvedCount"
        if (diagnostic != lastMappingDiagnostic) {
            lastMappingDiagnostic = diagnostic
            MoodLog.i("MOMENTS_FILTER_MAPPING $diagnostic")
        }
        if (nextAuthors != lastAuthors || nextUnresolvedCount != lastUnresolvedCount || nextLoadedPosts != lastLoadedPosts) {
            lastAuthors = nextAuthors
            lastUnresolvedCount = nextUnresolvedCount
            lastLoadedPosts = nextLoadedPosts
            onMappingChanged(nextAuthors, nextUnresolvedCount, nextLoadedPosts)
        }
    }

    private fun rowFallbackName(position: Int): String? {
        if (fallbackNames.containsKey(position)) return fallbackNames[position]
        val name = runCatching {
            val row = source.getView(position, null, list)
            MomentsSnsReflection.rowAuthorName(row, list.context.packageName)
        }.getOrNull()
        fallbackNames[position] = name
        return name
    }

    private fun putAuthor(target: LinkedHashMap<String, MomentsAuthor>, author: MomentsAuthor) {
        val old = target[author.id]
        target[author.id] = if (old == null || (old.name == old.id && author.name != author.id)) author else old
    }

    private fun normalizedName(author: MomentsAuthor): String = normalizedName(author.name.ifBlank { author.id })

    private fun normalizedName(name: String): String = name.trim().lowercase(java.util.Locale.ROOT)

    private fun logItemResolution(item: Any?, resolution: String) {
        val className = item?.javaClass?.name ?: "null"
        if (loggedItemResolutions.add("$className/$resolution")) {
            MoodLog.i("MOMENTS_FILTER_ITEM_CLASS class=$className resolution=$resolution")
        }
    }
}
