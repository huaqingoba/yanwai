package dev.jev.wechatmood.hook

import android.view.View
import dev.jev.wechatmood.core.MoodLog
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

internal data class MomentsFilterSnapshot(
    val sourceCount: Int,
    val authors: List<MomentsAuthor>,
    val unresolvedCount: Int,
    val loadedPosts: List<MomentsFeedItem>,
    val filteredPosts: List<MomentsFeedItem>,
)

/** Pure position mapping for RecyclerView adapters with header, data, and footer segments. */
internal class MomentsFilterRecyclerMapping private constructor(
    val headerCount: Int,
    val dataCount: Int,
    val footerCount: Int,
    val filteredDataIndices: IntArray,
) {
    val filteredTotal: Int
        get() = headerCount + filteredDataIndices.size + footerCount

    /** Maps a filtered adapter position to the original adapter position. */
    fun sourcePosition(filteredPosition: Int): Int {
        if (filteredPosition < 0) return filteredPosition
        if (filteredPosition < headerCount) return filteredPosition
        val dataOffset = filteredPosition - headerCount
        if (dataOffset < filteredDataIndices.size) {
            return headerCount + filteredDataIndices.getOrNull(dataOffset)!!
        }
        val footerOffset = dataOffset - filteredDataIndices.size
        if (footerOffset in 0 until footerCount) return headerCount + dataCount + footerOffset
        return filteredPosition
    }

    /** Returns a source data index only for positions in the data segment. */
    fun dataIndex(sourcePosition: Int): Int? = (sourcePosition - headerCount)
        .takeIf { sourcePosition >= headerCount && it < dataCount }

    companion object {
        fun create(
            headerCount: Int,
            dataCount: Int,
            footerCount: Int,
            dataItems: List<MomentsFeedItem?>,
            criteria: MomentsFilterCriteria,
            contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
            indexedPostsBySnsId: Map<String, MomentsDbPost>? = null,
        ): MomentsFilterRecyclerMapping {
            val headers = headerCount.coerceAtLeast(0)
            val data = dataCount.coerceAtLeast(0)
            val footers = footerCount.coerceAtLeast(0)
            val normalized = criteria.normalized()
            val included = (0 until data).filter { index ->
                val post = dataItems.getOrNull(index)
                if (post == null) {
                    MomentsFilterLogic.matchesUnresolvedLive(null, false, normalized)
                } else {
                    !normalized.isActive || MomentsFilterLogic.matchesLivePost(
                        post, normalized, contactLabels, indexedPostsBySnsId,
                    )
                }
            }.toIntArray()
            return MomentsFilterRecyclerMapping(headers, data, footers, included)
        }
    }
}

internal data class MomentsFilterAdapterState(
    val headerCount: Int,
    val dataCount: Int,
    val footerCount: Int,
)

/** Cached reflection accessors for the current WeChat adapter class hierarchy. */
private class MomentsFilterAdapterAccessors(type: Class<*>) {
    private val methods: List<Method> = generateSequence(type as Class<*>?) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .onEach { method -> runCatching { method.isAccessible = true } }
        .toList()
    private val fields: List<Field> = generateSequence(type as Class<*>?) { it.superclass }
        .flatMap { it.declaredFields.asSequence() }
        .onEach { field -> runCatching { field.isAccessible = true } }
        .toList()

    private val noArgMethods = methods.filter { it.parameterCount == 0 }.associateBy(Method::getName)
    private val indexedMethods = methods.filter {
        it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
    }.associateBy(Method::getName)
    private val fieldsByName = fields.associateBy(Field::getName)
    private val fallbackDataField = fieldsByName["data"] ?: fields.firstOrNull {
        !Modifier.isStatic(it.modifiers) &&
            (Iterable::class.java.isAssignableFrom(it.type) || it.type.isArray)
    }

    fun noArg(name: String): Method? = noArgMethods[name]

    fun indexed(name: String): Method? = indexedMethods[name]

    fun field(name: String): Field? = fieldsByName[name]

    fun dataField(): Field? = fallbackDataField
}

private object MomentsFilterAdapterReflection {
    private val accessors = ConcurrentHashMap<Class<*>, MomentsFilterAdapterAccessors>()

    private fun accessors(receiver: Any): MomentsFilterAdapterAccessors =
        accessors.getOrPut(receiver.javaClass) { MomentsFilterAdapterAccessors(receiver.javaClass) }

    fun rawAdapterState(adapter: Any, sourceTotal: Int): MomentsFilterAdapterState {
        val access = accessors(adapter)
        val headerCount = (invoke(adapter, access.noArg("m0")) as? Number)?.toInt()
            ?.coerceAtLeast(0) ?: collectionSize(readField(adapter, access.field("f493601i"))).coerceAtLeast(0)
        val footerCount = (invoke(adapter, access.noArg("j0")) as? Number)?.toInt()
            ?.coerceAtLeast(0) ?: collectionSize(readField(adapter, access.field("f493602m"))).coerceAtLeast(0)
        val dataValue = invoke(adapter, access.noArg("getData")) ?: readField(adapter, access.dataField())
        val dataCount = (invoke(adapter, access.noArg("F")) as? Number)?.toInt()
            ?.coerceAtLeast(0)
            ?: collectionSize(dataValue).takeIf { it >= 0 }
            ?: (sourceTotal - headerCount - footerCount).coerceAtLeast(0)
        return MomentsFilterAdapterState(headerCount, dataCount, footerCount)
    }

    fun readSourceItem(adapter: Any, dataIndex: Int): Any? {
        if (dataIndex < 0) return null
        if (adapter.javaClass.name == "androidx.recyclerview.widget.ConcatAdapter") {
            val children = (invoke(adapter, accessors(adapter).noArg("getAdapters")) as? Iterable<*>)
                ?.filterNotNull().orEmpty()
            var childPosition = dataIndex
            for (child in children) {
                val childCount = (invoke(child, accessors(child).noArg("getItemCount")) as? Number)
                    ?.toInt()?.coerceAtLeast(0) ?: 0
                if (childPosition < childCount) return readSourceItem(child, childPosition)
                childPosition -= childCount
            }
            return null
        }

        val access = accessors(adapter)
        val data = invoke(adapter, access.noArg("getData")) ?: readField(adapter, access.dataField())
        val fromData = when (data) {
            is List<*> -> if (dataIndex < data.size) data[dataIndex] else null
            is Array<*> -> data.getOrNull(dataIndex)
            is Iterable<*> -> data.elementAtOrNull(dataIndex)
            else -> null
        }
        if (fromData != null) return fromData
        return invoke(adapter, access.indexed("getItem"), dataIndex)
    }

    fun readItemView(holder: Any?): Any? {
        holder ?: return null
        return readField(holder, accessors(holder).field("itemView"))
    }

    private fun collectionSize(value: Any?): Int = when (value) {
        is Collection<*> -> value.size
        is Array<*> -> value.size
        else -> -1
    }

    private fun readField(receiver: Any, field: Field?): Any? {
        field ?: return null
        return runCatching { field.get(receiver) }.getOrNull()
    }

    private fun invoke(receiver: Any, method: Method?, vararg args: Any?): Any? {
        method ?: return null
        return runCatching { method.invoke(receiver, *args) }.getOrNull()
    }
}

internal class FilterBinding(
    adapter: Any,
    private var selectedCriteria: () -> MomentsFilterCriteria,
    private var onMappingChanged: (MomentsFilterSnapshot) -> Unit,
    private val indexProvider: () -> MomentsDbIndex? = { null },
) {
    private data class Row(val post: MomentsFeedItem?)

    private val adapterReference = WeakReference(adapter)
    private val recyclerReferences = Collections.synchronizedList(mutableListOf<WeakReference<View>>())
    private val feedItemCache = MomentsFeedItemCache()
    private val boundPosts = HashMap<Int, MomentsFeedItem>()
    private var rows = emptyList<Row>()
    private var mapping = MomentsFilterRecyclerMapping.create(
        0, 0, 0, emptyList(), MomentsFilterCriteria(),
    )
    private var adapterState = MomentsFilterAdapterState(0, 0, 0)
    private var lastAdapterState = adapterState
    private var lastCriteria = MomentsFilterCriteria()
    private var lastIndex: WeakReference<MomentsDbIndex>? = null
    private var lastIndexAvailable = false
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
        val adapter = adapterReference.get()
        adapterState = adapter?.let { MomentsFilterAdapterReflection.rawAdapterState(it, rawCount) }
            ?: MomentsFilterAdapterState(0, rawCount, 0)
        ensureMapping(currentCriteria(), adapterState)
        return mapping.filteredTotal
    }

    @Synchronized
    fun sourcePosition(filteredPosition: Int): Int {
        ensureMapping(currentCriteria(), adapterState)
        return mapping.sourcePosition(filteredPosition)
    }

    @Synchronized
    fun snapshot(): MomentsFilterSnapshot {
        ensureMapping(currentCriteria(), adapterState)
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
        ensureMapping(currentCriteria(), adapterState)
        val dataIndex = mapping.dataIndex(sourcePosition) ?: return false
        val snsInfo = MomentsSnsReflection.findSnsInfo(holder)
            ?: MomentsSnsReflection.findSnsInfo(MomentsFilterAdapterReflection.readItemView(holder)) ?: return false
        val post = MomentsSnsReflection.extract(snsInfo) ?: return false
        val sourcePost = MomentsFilterAdapterReflection.readSourceItem(adapter, dataIndex)?.let(feedItemCache::get)
        if (sourcePost == post || boundPosts[dataIndex] == post) return false
        boundPosts[dataIndex] = post
        dirty = true
        return true
    }

    @Synchronized
    private fun ensureMapping(criteria: MomentsFilterCriteria, state: MomentsFilterAdapterState) {
        val normalized = criteria.normalized()
        val index = if (normalized.query.isNotBlank()) indexProvider() else null
        if (!dirty && normalized == lastCriteria && state == lastAdapterState &&
            rows.size == state.dataCount && (index != null) == lastIndexAvailable &&
            (index == null || index === lastIndex?.get())) return
        val adapter = adapterReference.get()
        val nextRows = ArrayList<Row>(state.dataCount)
        val authors = LinkedHashMap<String, MomentsAuthor>()
        for (dataIndex in 0 until state.dataCount) {
            val sourceItem = adapter?.let { MomentsFilterAdapterReflection.readSourceItem(it, dataIndex) }
            val sourcePost = sourceItem?.let(feedItemCache::get)
            if (dataIndex < 3) {
                MoodLog.i("MOMENTS_FILTER_ITEM_SAMPLE dataIndex=$dataIndex item=${sourceItem?.javaClass?.name ?: "null"} " +
                    "hasSnsId=${sourcePost?.snsId?.isNotBlank() == true} " +
                    "hasAuthor=${sourcePost?.author?.id?.isNotBlank() == true}")
            }
            val post = sourcePost ?: boundPosts[dataIndex]
            nextRows += Row(post)
            if (!post?.author?.id.isNullOrBlank()) {
                val current = post!!
                val old = authors[current.author.id]
                if (old == null || (old.name == old.id && current.author.name != current.author.id)) {
                    authors[current.author.id] = current.author
                }
            }
        }
        val dataItems = nextRows.map(Row::post)
        val indexedPosts = MomentsFilterLogic.indexedPostsForCandidates(dataItems.asSequence(), normalized, index)
        val nextMapping = MomentsFilterRecyclerMapping.create(
            state.headerCount,
            state.dataCount,
            state.footerCount,
            dataItems,
            normalized,
            MomentsContactLabelCache.snapshot(),
            indexedPosts,
        )
        val nextSnapshot = MomentsFilterSnapshot(
            sourceCount = rawCount.coerceAtLeast(0),
            authors = authors.values.toList(),
            unresolvedCount = nextRows.count { it.post == null },
            loadedPosts = nextRows.mapNotNull(Row::post),
            filteredPosts = nextMapping.filteredDataIndices.asSequence()
                .mapNotNull { nextRows.getOrNull(it)?.post }.toList(),
        )
        val previousSnapshot = lastSnapshot
        rows = nextRows
        mapping = nextMapping
        adapterState = state
        lastAdapterState = state
        lastCriteria = normalized
        lastIndex = index?.let { WeakReference(it) }
        lastIndexAvailable = index != null
        lastSnapshot = nextSnapshot
        dirty = false
        val diagnostic = "source=${rawCount.coerceAtLeast(0)} headers=${state.headerCount} data=${state.dataCount} " +
            "footers=${state.footerCount} authors=${nextSnapshot.authors.size} included=${nextMapping.filteredDataIndices.size} " +
            "sel=${normalized.authors.size} labels=${normalized.labels.sorted()}"
        if (diagnostic != mappingDiagnostic) {
            mappingDiagnostic = diagnostic
            MoodLog.i("MOMENTS_FILTER_MAPPING $diagnostic")
        }
        if (nextSnapshot != previousSnapshot) onMappingChanged(nextSnapshot)
    }

    private fun currentCriteria(): MomentsFilterCriteria = runCatching { selectedCriteria().normalized() }
        .getOrDefault(MomentsFilterCriteria())
}
