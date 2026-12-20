package dev.jev.wechatmood.hook

import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import dev.jev.wechatmood.core.MoodLog
import java.lang.reflect.Method

internal class MomentsFilterRecyclerAdapter(
    val source: RecyclerView.Adapter<*>,
    private val recyclerView: RecyclerView,
    private val selectedCriteria: () -> MomentsFilterCriteria,
    private val onMappingChanged: (Collection<MomentsAuthor>, Int, Collection<MomentsFeedItem>) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    @Suppress("UNCHECKED_CAST")
    private val delegatedSource = source as RecyclerView.Adapter<RecyclerView.ViewHolder>
    private var dirty = true
    private var mappedPositions = IntArray(0)
    private var lastCriteria = MomentsFilterCriteria()
    private var lastAuthors = emptyList<MomentsAuthor>()
    private var lastLoadedPosts = emptyList<MomentsFeedItem>()
    private var lastUnresolvedCount = 0
    private var lastMappingDiagnostic: String? = null
    private val resolvedItems = HashMap<Int, Any>()
    private val feedItemCache = MomentsFeedItemCache()
    private val loggedItemResolutions = HashSet<String>()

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
                feedItemCache.get(sourceItemAt(position))
            }.toList()
        }

    val loadedPosts: List<MomentsFeedItem>
        get() {
            ensureMapping()
            return lastLoadedPosts
        }

    private val observer = object : RecyclerView.AdapterDataObserver() {
        override fun onChanged() = sourceChanged()
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = sourceChanged()
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) = sourceChanged()
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = sourceChanged()
        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = sourceChanged()
        override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) = sourceChanged()
    }
    val observerRegistered: Boolean

    init {
        setHasStableIds(source.hasStableIds())
        observerRegistered = runCatching {
            source.registerAdapterDataObserver(observer)
            true
        }.onFailure { MoodLog.e("MOMENTS_FILTER_RECYCLER_OBSERVER_REGISTER_FAILED", it) }.getOrDefault(false)
    }

    fun refresh() {
        dirty = true
        notifyDataSetChanged()
    }

    fun close() {
        runCatching { source.unregisterAdapterDataObserver(observer) }
        resolvedItems.clear()
        feedItemCache.clear()
    }

    override fun getItemCount(): Int {
        ensureMapping()
        return mappedPositions.size
    }

    override fun getItemId(position: Int): Long {
        ensureMapping()
        return delegatedSource.getItemId(mappedPositions[position])
    }

    override fun getItemViewType(position: Int): Int {
        ensureMapping()
        return delegatedSource.getItemViewType(mappedPositions[position])
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        delegatedSource.onCreateViewHolder(parent, viewType)

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        bindSource(holder, position, null)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        bindSource(holder, position, payloads)
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) = delegatedSource.onAttachedToRecyclerView(recyclerView)
    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) = delegatedSource.onDetachedFromRecyclerView(recyclerView)

    private fun bindSource(holder: RecyclerView.ViewHolder, position: Int, payloads: List<Any>?) {
        ensureMapping()
        val sourcePosition = mappedPositions[position]
        if (payloads == null) delegatedSource.onBindViewHolder(holder, sourcePosition)
        else delegatedSource.onBindViewHolder(holder, sourcePosition, payloads)
        if (feedItemCache.get(sourceItemAt(sourcePosition)) == null) {
            val snsInfo = runCatching {
                MomentsSnsReflection.findSnsInfo(holder) ?: MomentsSnsReflection.findSnsInfo(holder.itemView)
            }.getOrNull()
            if (snsInfo != null && resolvedItems.putIfAbsent(sourcePosition, snsInfo) == null) recyclerView.post { refresh() }
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) = delegatedSource.onViewAttachedToWindow(holder)
    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) = delegatedSource.onViewDetachedFromWindow(holder)
    override fun onViewRecycled(holder: RecyclerView.ViewHolder) = delegatedSource.onViewRecycled(holder)
    override fun onFailedToRecycleView(holder: RecyclerView.ViewHolder): Boolean = delegatedSource.onFailedToRecycleView(holder)

    private fun sourceChanged() {
        feedItemCache.clear()
        recyclerView.post {
            resolvedItems.clear()
            refresh()
        }
    }

    private fun sourceItemAt(position: Int): Any? {
        val item = readSourceItem(source, position)
        if (item != null && feedItemCache.get(item) != null) return item
        return resolvedItems[position] ?: item
    }

    private fun readSourceItem(adapter: RecyclerView.Adapter<*>, position: Int): Any? {
        if (adapter.javaClass.name == "androidx.recyclerview.widget.ConcatAdapter") {
            val children = runCatching {
                adapter.javaClass.getMethod("getAdapters").invoke(adapter) as? List<*>
            }.getOrNull().orEmpty().filterIsInstance<RecyclerView.Adapter<*>>()
            var childPosition = position
            for (child in children) {
                val childCount = runCatching { child.itemCount }.getOrDefault(0).coerceAtLeast(0)
                if (childPosition < childCount) return readSourceItem(child, childPosition)
                childPosition -= childCount
            }
            return null
        }
        val method = locateGetItem(adapter.javaClass) ?: return null
        return runCatching { method.invoke(adapter, position) }.getOrNull()
    }

    private fun ensureMapping() {
        val criteria = selectedCriteria().normalized()
        if (!dirty && criteria == lastCriteria) return
        val sourceCount = runCatching { source.itemCount }.getOrDefault(0).coerceAtLeast(0)
        val items = ArrayList<Pair<Int, MomentsFeedItem?>>(sourceCount)
        val authors = LinkedHashMap<String, MomentsAuthor>()
        for (position in 0 until sourceCount) {
            val item = sourceItemAt(position)
            val post = feedItemCache.get(item)
            logResolution(item, post)
            if (post?.author?.id?.isNotBlank() == true) {
                val old = authors[post.author.id]
                if (old == null || (old.name == old.id && post.author.name != post.author.id)) authors[post.author.id] = post.author
            }
            items += position to post
        }
        val positions = items.indices.filter { index ->
            val post = items[index].second
            post?.let { MomentsFilterLogic.matchesLivePost(it, criteria) }
                ?: MomentsFilterLogic.matchesUnresolvedLive(null, false, criteria)
        }
        mappedPositions = positions.toIntArray()
        lastCriteria = criteria
        val unresolvedCount = items.count { it.second == null }
        dirty = false
        val nextAuthors = authors.values.toList()
        val nextLoadedPosts = items.mapNotNull { it.second }
        val diagnostic = "source=$sourceCount authors=${nextAuthors.size} selected=${criteria.authors.size} " +
            "interceptedOnly=${criteria.interceptedOnly} dateFrom=${criteria.dateFrom} dateTo=${criteria.dateTo} " +
            "types=${criteria.types.map { it.name }.sorted()} tags=${criteria.tags.sorted()} " +
            "queryActive=${criteria.query.isNotBlank()} included=${positions.size} unresolved=$unresolvedCount"
        if (diagnostic != lastMappingDiagnostic) {
            lastMappingDiagnostic = diagnostic
            MoodLog.i("MOMENTS_FILTER_MAPPING $diagnostic")
        }
        if (nextAuthors != lastAuthors || unresolvedCount != lastUnresolvedCount || nextLoadedPosts != lastLoadedPosts) {
            lastAuthors = nextAuthors
            lastUnresolvedCount = unresolvedCount
            lastLoadedPosts = nextLoadedPosts
            onMappingChanged(nextAuthors, unresolvedCount, nextLoadedPosts)
        }
    }

    private fun logResolution(item: Any?, post: MomentsFeedItem?) {
        val resolution = if (post == null) "nonPost" else "snsInfo"
        val key = "${item?.javaClass?.name ?: "null"}/$resolution"
        if (loggedItemResolutions.add(key)) {
            MoodLog.i("MOMENTS_FILTER_RECYCLER_ITEM class=${item?.javaClass?.name ?: "null"} resolution=$resolution")
        }
    }

    private fun locateGetItem(type: Class<*>): Method? = generateSequence(type) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { it.name == "getItem" && it.parameterCount == 1 && it.parameterTypes[0] == Integer.TYPE }
        ?.also { runCatching { it.isAccessible = true } }
}
