package dev.jev.wechatmood.hook

import android.view.View
import dev.jev.wechatmood.core.MoodLog
import java.lang.reflect.Method
import java.lang.ref.WeakReference
import java.util.Collections

internal data class MomentsFilterSnapshot(
    val sourceCount: Int,
    val authors: List<MomentsAuthor>,
    val unresolvedCount: Int,
    val loadedPosts: List<MomentsFeedItem>,
    val filteredPosts: List<MomentsFeedItem>,
)

internal object MomentsFilterPositionMap {
    fun create(
        items: List<MomentsFeedItem?>,
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
    ): IntArray {
        val normalized = criteria.normalized()
        return items.indices.filter { position ->
            val post = items[position]
            post == null || !normalized.isActive || MomentsFilterLogic.matchesLivePost(post, normalized, contactLabels)
        }.toIntArray()
    }

    fun sourcePosition(mapped: IntArray, filteredPosition: Int): Int =
        mapped.getOrNull(filteredPosition) ?: filteredPosition
}

internal class FilterBinding(
    adapter: Any,
    private var selectedCriteria: () -> MomentsFilterCriteria,
    private var onMappingChanged: (MomentsFilterSnapshot) -> Unit,
) {
    private data class Row(val post: MomentsFeedItem?)

    private val adapterReference = WeakReference(adapter)
    private val recyclerReferences = Collections.synchronizedList(mutableListOf<WeakReference<View>>())
    private val feedItemCache = MomentsFeedItemCache()
    private val boundPosts = HashMap<Int, MomentsFeedItem>()
    private var rows = emptyList<Row>()
    private var mapped = IntArray(0)
    private var lastCriteria = MomentsFilterCriteria()
    private var lastSnapshot: MomentsFilterSnapshot? = null
    private var mappingDiagnostic: String? = null
    private var rawCount = -1
    private var dirty = true
    private var internalRefreshDepth = 0

    val adapter: Any?
        get() = adapterReference.get()

    val sourceCount: Int
        @Synchronized get() = rawCount

    @Synchronized
    fun addRecycler(recycler: View) {
        recyclerReferences.removeAll { it.get() == null || it.get() === recycler }
        recyclerReferences += WeakReference(recycler)
    }

    @Synchronized
    fun updateCallbacks(
        criteriaProvider: () -> MomentsFilterCriteria,
        mappingChanged: (MomentsFilterSnapshot) -> Unit,
    ) {
        selectedCriteria = criteriaProvider
        onMappingChanged = mappingChanged
        dirty = true
    }

    @Synchronized
    fun removeRecycler(recycler: View): Boolean {
        recyclerReferences.removeAll { it.get() == null || it.get() === recycler }
        return recyclerReferences.isEmpty()
    }

    fun recyclers(): List<View> = synchronized(recyclerReferences) {
        recyclerReferences.mapNotNull { it.get() }
    }

    @Synchronized
    fun filteredCount(sourceCount: Int): Int {
        rawCount = sourceCount.coerceAtLeast(0)
        val criteria = currentCriteria()
        if (!criteria.isActive) return rawCount
        ensureMapping(criteria)
        return mapped.size
    }

    @Synchronized
    fun sourcePosition(filteredPosition: Int): Int {
        val criteria = currentCriteria()
        if (!criteria.isActive) return filteredPosition
        ensureMapping(criteria)
        return MomentsFilterPositionMap.sourcePosition(mapped, filteredPosition)
    }

    @Synchronized
    fun snapshot(): MomentsFilterSnapshot {
        ensureMapping(currentCriteria())
        return lastSnapshot ?: MomentsFilterSnapshot(rawCount.coerceAtLeast(0), emptyList(), 0, emptyList(), emptyList())
    }

    @Synchronized
    fun markCriteriaChanged() {
        dirty = true
    }

    @Synchronized
    fun markSourceChanged() {
        dirty = true
        boundPosts.clear()
        feedItemCache.clear()
    }

    @Synchronized
    fun isInternalRefresh(): Boolean = internalRefreshDepth > 0

    @Synchronized
    fun beginInternalRefresh() {
        internalRefreshDepth++
    }

    @Synchronized
    fun endInternalRefresh() {
        internalRefreshDepth = (internalRefreshDepth - 1).coerceAtLeast(0)
    }

    @Synchronized
    fun captureBoundHolder(sourcePosition: Int, holder: Any?): Boolean {
        val adapter = adapterReference.get() ?: return false
        if (sourcePosition < 0 || sourcePosition >= rawCount) return false
        val snsInfo = MomentsSnsReflection.findSnsInfo(holder)
            ?: MomentsSnsReflection.findSnsInfo(readItemView(holder)) ?: return false
        val post = MomentsSnsReflection.extract(snsInfo) ?: return false
        val sourcePost = readSourceItem(adapter, sourcePosition)?.let(feedItemCache::get)
        if (sourcePost == post || boundPosts[sourcePosition] == post) return false
        boundPosts[sourcePosition] = post
        dirty = true
        return true
    }

    @Synchronized
    private fun ensureMapping(criteria: MomentsFilterCriteria) {
        val normalized = criteria.normalized()
        val count = rawCount.coerceAtLeast(0)
        if (!dirty && normalized == lastCriteria && rows.size == count) return
        val adapter = adapterReference.get()
        val nextRows = ArrayList<Row>(count)
        val authors = LinkedHashMap<String, MomentsAuthor>()
        for (position in 0 until count) {
            val sourceItem = adapter?.let { readSourceItem(it, position) }
            val sourcePost = sourceItem?.let(feedItemCache::get)
            if (position < 3) {
                MoodLog.i("MOMENTS_FILTER_ITEM_SAMPLE position=$position item=${sourceItem?.javaClass?.name ?: "null"} " +
                    "hasSnsId=${sourcePost?.snsId?.isNotBlank() == true} " +
                    "hasAuthor=${sourcePost?.author?.id?.isNotBlank() == true}")
            }
            val post = sourcePost ?: boundPosts[position]
            nextRows += Row(post)
            if (!post?.author?.id.isNullOrBlank()) {
                val current = post!!
                val old = authors[current.author.id]
                if (old == null || (old.name == old.id && current.author.name != current.author.id)) {
                    authors[current.author.id] = current.author
                }
            }
        }
        val positions = MomentsFilterPositionMap.create(
            nextRows.map(Row::post), normalized, MomentsContactLabelCache.snapshot(),
        )
        val nextSnapshot = MomentsFilterSnapshot(
            sourceCount = count,
            authors = authors.values.toList(),
            unresolvedCount = nextRows.count { it.post == null },
            loadedPosts = nextRows.mapNotNull(Row::post),
            filteredPosts = positions.asSequence().mapNotNull { nextRows.getOrNull(it)?.post }.toList(),
        )
        val previousSnapshot = lastSnapshot
        rows = nextRows
        mapped = positions
        lastCriteria = normalized
        lastSnapshot = nextSnapshot
        dirty = false
        val diagnostic = "source=$count authors=${nextSnapshot.authors.size} included=${positions.size} " +
            "sel=${normalized.authors.size} labels=${normalized.labels.sorted()}"
        if (diagnostic != mappingDiagnostic) {
            mappingDiagnostic = diagnostic
            MoodLog.i("MOMENTS_FILTER_MAPPING $diagnostic")
        }
        if (nextSnapshot != previousSnapshot) onMappingChanged(nextSnapshot)
    }

    private fun currentCriteria(): MomentsFilterCriteria = runCatching { selectedCriteria().normalized() }
        .getOrDefault(MomentsFilterCriteria())

    private fun readItemView(holder: Any?): Any? {
        holder ?: return null
        val field = generateSequence(holder.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name == "itemView" } ?: return null
        return runCatching {
            field.isAccessible = true
            field.get(holder)
        }.getOrNull()
    }

    private fun readSourceItem(adapter: Any, position: Int): Any? {
        if (adapter.javaClass.name == "androidx.recyclerview.widget.ConcatAdapter") {
            val children = (invokeNoArg(adapter, "getAdapters") as? Iterable<*>)?.filterNotNull().orEmpty()
            var childPosition = position
            for (child in children) {
                val childCount = invokeNoArg(child, "getItemCount") as? Int ?: 0
                if (childPosition < childCount) return readSourceItem(child, childPosition)
                childPosition -= childCount
            }
            return null
        }
        val method = generateSequence(adapter.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == "getItem" && it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType }
        val item = method?.let { runCatching {
            it.isAccessible = true
            it.invoke(adapter, position)
        }.getOrNull() }
        if (item != null) return item
        val data = invokeNoArg(adapter, "getData") ?: readAdapterDataField(adapter) ?: return null
        return when (data) {
            is List<*> -> data.getOrNull(position)
            is Array<*> -> data.getOrNull(position)
            is Iterable<*> -> data.elementAtOrNull(position)
            else -> null
        }
    }

    private fun readAdapterDataField(adapter: Any): Any? {
        val fields = generateSequence(adapter.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }.toList()
        val dataField = fields.firstOrNull { it.name == "data" }
            ?: fields.firstOrNull { field ->
                !java.lang.reflect.Modifier.isStatic(field.modifiers) &&
                    (Iterable::class.java.isAssignableFrom(field.type) || field.type.isArray)
            } ?: return null
        return runCatching {
            dataField.isAccessible = true
            dataField.get(adapter)
        }.getOrNull()
    }

    private fun invokeNoArg(receiver: Any?, name: String): Any? {
        receiver ?: return null
        val method: Method = generateSequence(receiver.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == name && it.parameterCount == 0 } ?: return null
        return runCatching {
            method.isAccessible = true
            method.invoke(receiver)
        }.getOrNull()
    }
}
