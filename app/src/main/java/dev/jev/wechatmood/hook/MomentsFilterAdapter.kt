package dev.jev.wechatmood.hook

import android.database.DataSetObserver
import android.widget.BaseAdapter
import android.widget.ListAdapter

/** Keeps WeChat's adapter and view holders intact while presenting only matching post positions. */
internal class MomentsFilterAdapter(
    val source: ListAdapter,
    private val selectedAuthors: () -> Set<String>,
    private val onAuthorsChanged: (Collection<MomentsAuthor>) -> Unit,
) : BaseAdapter() {
    private var dirty = true
    private var mappedPositions = IntArray(0)
    private var lastSelection = emptySet<String>()
    private var lastAuthors = emptyList<MomentsAuthor>()

    private val sourceObserver = object : DataSetObserver() {
        override fun onChanged() {
            dirty = true
            notifyDataSetChanged()
        }

        override fun onInvalidated() {
            dirty = true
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
        val selection = MomentsFilterLogic.normalizedSelection(selectedAuthors())
        if (!dirty && selection == lastSelection) return
        val positions = ArrayList<Int>()
        val authors = LinkedHashMap<String, MomentsAuthor>()
        val sourceCount = runCatching { source.count }.getOrDefault(0).coerceAtLeast(0)
        for (position in 0 until sourceCount) {
            val item = runCatching { source.getItem(position) }.getOrNull()
            val post = runCatching { MomentsSnsReflection.extract(item) }.getOrNull()
            post?.author?.takeIf { it.id.isNotBlank() }?.let { author ->
                val old = authors[author.id]
                authors[author.id] = if (old == null || (old.name == old.id && author.name != author.id)) author else old
            }
            val include = selection.isEmpty() || post?.author?.id in selection ||
                (post == null && !MomentsSnsReflection.isLikelyPostItem(item))
            if (include) positions += position
        }
        mappedPositions = positions.toIntArray()
        lastSelection = selection
        dirty = false
        val nextAuthors = authors.values.toList()
        if (nextAuthors != lastAuthors) {
            lastAuthors = nextAuthors
            onAuthorsChanged(nextAuthors)
        }
    }
}
