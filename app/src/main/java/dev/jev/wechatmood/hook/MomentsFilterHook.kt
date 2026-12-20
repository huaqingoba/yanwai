package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RelativeLayout
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.R
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

internal object MomentsFilterHook {
    private const val ACTIVITY_NAME = "com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI"
    private const val OVERLAY_TAG = "dev.jev.wechatmood.moments.filter.buttons"
    private val main = Handler(Looper.getMainLooper())
    private val adapters = Collections.synchronizedMap(WeakHashMap<ListView, MomentsFilterAdapter>())
    private val recyclerAdapters = Collections.synchronizedMap(WeakHashMap<RecyclerView, MomentsFilterRecyclerAdapter>())
    private val buttons = Collections.synchronizedMap(WeakHashMap<Activity, TopButtons>())
    private val panels = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<MomentsFilterPanel>>())
    private var installed = false

    private data class TopButtons(val filter: TopButton, val archive: TopButton)
    private data class ButtonHost(val parent: ViewGroup, val slotGroup: ViewGroup?, val reservedWidth: Int)

    private class TopButton(val root: ImageView, private val baseDescription: String) {
        fun setActive(active: Boolean, count: Int = 0, description: String = baseDescription) {
            val dark = root.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
            val color = if (active) MomentsGlassPalette.accent(dark) else MomentsGlassPalette.ink(dark)
            root.imageTintList = ColorStateList.valueOf(color)
            root.alpha = if (active) 1f else .82f
            root.contentDescription = description
        }
    }

    fun install(context: Context) {
        if (installed) return
        val activityClass = runCatching { Class.forName(ACTIVITY_NAME, false, context.classLoader) }.getOrNull()
        if (activityClass == null) {
            MoodLog.w("MOMENTS_FILTER_LOCATE_FAILED class=$ACTIVITY_NAME")
            return
        }
        var hooks = 0
        runCatching {
            XposedBridge.hookAllMethods(activityClass, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    (param.thisObject as? Activity)?.let { attach(it) }
                }
            })
            hooks++
        }.onFailure { MoodLog.e("MOMENTS_FILTER_HOOK_FAILED onResume", it) }
        installed = hooks > 0
        MoodLog.i("MOMENTS_FILTER_HOOKS class=$ACTIVITY_NAME count=$hooks installed=$installed")
    }

    fun attach(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        main.post { ensure(activity, 0) }
    }

    private fun ensure(activity: Activity, attempt: Int) {
        if (activity.isFinishing || activity.isDestroyed) return
        val list = findTimelineList(activity.window?.decorView)
        when (list) {
            is ListView -> installAdapter(activity, list)
            is RecyclerView -> installRecyclerAdapter(activity, list)
        }
        installButtons(activity)
        if (attempt < 30) {
            main.postDelayed({ ensure(activity, attempt + 1) }, 350L)
        }
    }

    private fun installAdapter(activity: Activity, list: ListView) {
        val source = list.adapter ?: return
        val existing = adapters[list]
        if (existing != null && existing.source === source) {
            existing.refresh()
            return
        }
        if (existing != null) existing.close()
        val filter = MomentsFilterAdapter(
            source = source,
            list = list,
            selectedAuthors = { MomentsFilterState.selectedAuthors(activity) },
            selectedInterceptedOnly = { MomentsFilterState.interceptedOnly(activity) },
            onMappingChanged = { authors, unresolved ->
                val state = panels[activity]?.get()
                state?.updateAuthors(authors, unresolved)
            },
        )
        adapters[list] = filter
        runCatching {
            list.tag = filter
            list.adapter = filter
            MoodLog.i("MOMENTS_FILTER_ADAPTER_ATTACHED class=${source.javaClass.name} count=${source.count}")
        }.onFailure { error ->
            adapters.remove(list)
            filter.close()
            MoodLog.e("MOMENTS_FILTER_ADAPTER_FAILED", error)
        }
    }

    private fun installRecyclerAdapter(activity: Activity, recycler: RecyclerView) {
        val source = recycler.adapter ?: return
        val existing = recyclerAdapters[recycler]
        if (existing != null && !MomentsTimelineSelection.adapterChanged(existing.source, source)) {
            existing.refresh()
            return
        }
        if (source is MomentsFilterRecyclerAdapter) {
            recyclerAdapters[recycler] = source
            return
        }
        existing?.close()
        val filter = MomentsFilterRecyclerAdapter(
            source = source,
            recyclerView = recycler,
            selectedAuthors = { MomentsFilterState.selectedAuthors(activity) },
            selectedInterceptedOnly = { MomentsFilterState.interceptedOnly(activity) },
            onMappingChanged = { authors, unresolved -> panels[activity]?.get()?.updateAuthors(authors, unresolved) },
        )
        recyclerAdapters[recycler] = filter
        runCatching {
            recycler.tag = filter
            recycler.adapter = filter
            MoodLog.i(MomentsTimelineSelection.attachmentLog(source.javaClass.name, source.itemCount, filter.observerRegistered))
            if (!filter.observerRegistered) MoodLog.w("MOMENTS_FILTER_RECYCLER_OBSERVER_UNAVAILABLE adapter=${source.javaClass.name}")
        }.onFailure { error ->
            recyclerAdapters.remove(recycler)
            filter.close()
            MoodLog.e("MOMENTS_FILTER_RECYCLER_FAILED", error)
        }
    }

    private fun installButtons(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val host = findButtonParent(activity.window?.decorView) ?: return
        val parent = host.parent
        val group = host.slotGroup
        if (group != null && group.width <= 0 && (group.layoutParams?.width ?: 0) <= 0) return
        if (parent.findViewWithTag<View>(OVERLAY_TAG) != null) {
            buttons[activity]?.let { updateButtonState(activity, it) }
            return
        }
        val slotWidth = group?.let { group.children().map { child -> child.width }.maxOrNull()?.takeIf { it > 0 } }
            ?: group?.layoutParams?.width?.takeIf { it > 0 }?.div(2)
            ?: dp(activity, 56)
        val slotHeight = group?.height?.takeIf { it > 0 } ?: group?.layoutParams?.height?.takeIf { it > 0 } ?: dp(activity, 56)
        val overlay = LinearLayout(activity).apply {
            tag = OVERLAY_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val filter = makeButton(activity, R.drawable.ic_moments_filter, "朋友圈筛选", onLongClick = { clearFilter(activity) }) {
            openFilter(activity)
        }
        val archive = makeButton(activity, R.drawable.ic_moments_save, "保存朋友圈") {
            openExport(activity)
        }
        overlay.addView(filter.root, LinearLayout.LayoutParams(slotWidth, slotHeight))
        overlay.addView(archive.root, LinearLayout.LayoutParams(slotWidth, slotHeight))
        val endMargin = host.reservedWidth.takeIf { it > 0 } ?: slotWidth * 2
        val params = if (parent is RelativeLayout) RelativeLayout.LayoutParams(slotWidth * 2, slotHeight).apply {
            addRule(RelativeLayout.ALIGN_PARENT_END, RelativeLayout.TRUE)
            marginEnd = endMargin
        } else FrameLayout.LayoutParams(slotWidth * 2, slotHeight, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = endMargin
        }
        runCatching {
            parent.addView(overlay, params)
            val state = TopButtons(filter, archive)
            buttons[activity] = state
            updateButtonState(activity, state)
            MoodLog.i("MOMENTS_FILTER_BUTTONS_ATTACHED parent=${parent.javaClass.name} width=$slotWidth height=$slotHeight")
        }.onFailure { MoodLog.e("MOMENTS_FILTER_BUTTONS_FAILED", it) }
    }

    private fun makeButton(
        activity: Activity,
        iconRes: Int,
        description: String,
        onLongClick: (() -> Boolean)? = null,
        onClick: () -> Unit,
    ): TopButton {
        val dark = activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val root = ImageView(activity).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER
            imageTintList = ColorStateList.valueOf(MomentsGlassPalette.ink(dark))
            isClickable = true
            isFocusable = true
            contentDescription = description
            background = RippleDrawable(
                ColorStateList.valueOf((MomentsGlassPalette.accent(dark) and 0x00FFFFFF) or 0x33000000),
                ColorDrawable(Color.TRANSPARENT),
                ColorDrawable(Color.WHITE),
            )
        }
        root.setOnClickListener { onClick() }
        onLongClick?.let { listener -> root.setOnLongClickListener { listener() } }
        return TopButton(root, description)
    }

    private fun openFilter(activity: Activity) {
        val list = findTimelineList(activity.window?.decorView)
        when (list) {
            is ListView -> adapters[list]?.refresh()
            is RecyclerView -> recyclerAdapters[list]?.refresh()
        }
        val authors = filterAuthors(list)
        val unresolved = when (list) {
            is ListView -> adapters[list]?.unresolvedCount ?: 0
            is RecyclerView -> recyclerAdapters[list]?.unresolvedCount ?: 0
            else -> 0
        }
        val selected = MomentsFilterState.selectedAuthors(activity)
        val interceptedOnly = MomentsFilterState.interceptedOnly(activity)
        val panel = MomentsFilterPanel.showAuthorFilter(activity, authors, selected, unresolved, interceptedOnly) { next, nextInterceptedOnly ->
            MomentsFilterState.saveSelectedAuthors(activity, next)
            MomentsFilterState.saveInterceptedOnly(activity, nextInterceptedOnly)
            adapters.values.toList().forEach(MomentsFilterAdapter::refresh)
            recyclerAdapters.values.toList().forEach(MomentsFilterRecyclerAdapter::refresh)
            updateButtonState(activity, buttons[activity])
            MoodLog.i("MOMENTS_FILTER_APPLY selected=${next.size}")
        }
        panels[activity] = WeakReference(panel)
        MoodLog.i("MOMENTS_FILTER_OPEN authors=${authors.size} unresolved=$unresolved selected=${selected.size} interceptedOnly=$interceptedOnly")
    }

    private fun openArchive(activity: Activity) {
        val selected = MomentsFilterState.selectedAuthors(activity, archive = true)
        val interceptedOnly = MomentsFilterState.interceptedOnly(activity, archive = true)
        MoodLog.i("WEKIT_MOMENTS_OPEN selected=${selected.size}")
        Thread {
            val page = runCatching { MomentsDatabaseHistory.load() }.onFailure {
                MoodLog.e("WEKIT_MOMENTS_LOAD_FAILED", it)
            }.getOrDefault(MomentsDatabaseHistory.Page(0, emptyList(), 0, emptyList()))
            main.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val panel = MomentsFilterPanel.showArchive(activity, page, selected, interceptedOnly) { next, nextInterceptedOnly ->
                    MomentsFilterState.saveSelectedAuthors(activity, next, archive = true)
                    MomentsFilterState.saveInterceptedOnly(activity, nextInterceptedOnly, archive = true)
                    updateButtonState(activity, buttons[activity])
                    MoodLog.i("WEKIT_MOMENTS_FILTER_APPLY selected=${next.size}")
                }
                panels[activity] = WeakReference(panel)
            }
        }.apply {
            name = "yanwai-wekit-moments"
            isDaemon = true
            start()
        }
    }

    private fun openExport(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val selectedAuthors = MomentsFilterState.selectedAuthors(activity)
        val timeline = findTimelineList(activity.window?.decorView)
        val feedItems = when (timeline) {
            is ListView -> adapters[timeline]?.filteredPosts.orEmpty()
            is RecyclerView -> recyclerAdapters[timeline]?.filteredPosts.orEmpty()
            else -> emptyList()
        }
        val current = feedItems.map { item ->
            SavedMoment(
                snsId = item.snsId,
                author = item.author,
                createdAt = item.createdAt,
                body = item.body,
                intercepted = item.intercepted,
                sourceType = item.sourceType,
                type = item.type,
                mediaUrls = (item.mediaUrls + MomentsExportNaming.extractUrls(item.body)).distinct(),
                comments = item.comments,
            )
        }.filter { MomentsFilterLogic.matchesAuthor(it.author.id, selectedAuthors) }
            .distinctBy { it.snsId.ifBlank { "${it.author.id}:${it.createdAt}:${it.body}" } }
        if (current.isNotEmpty()) {
            MomentsExportPanel.show(activity, current)
            MoodLog.i("MOMENTS_EXPORT_OPEN source=current count=${current.size} selectedAuthors=${selectedAuthors.size}")
            return
        }
        Thread {
            val page = runCatching { MomentsDatabaseHistory.load() }.onFailure {
                MoodLog.e("MOMENTS_EXPORT_HISTORY_FAILED", it)
            }.getOrDefault(MomentsDatabaseHistory.Page(0, emptyList(), 0, emptyList()))
            val fallback = page.records.filter { MomentsFilterLogic.matchesAuthor(it.author.id, selectedAuthors) }
            main.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                MomentsExportPanel.show(activity, fallback)
                MoodLog.i("MOMENTS_EXPORT_OPEN source=history count=${fallback.size} selectedAuthors=${selectedAuthors.size}")
            }
        }.apply {
            name = "yanwai-moments-export-history"
            isDaemon = true
            start()
        }
    }

    private fun updateButtonState(activity: Activity, state: TopButtons?) {
        state ?: return
        val count = MomentsFilterState.selectedAuthors(activity).size
        val interceptedOnly = MomentsFilterState.interceptedOnly(activity)
        val filterDescription = buildString {
            append("朋友圈筛选")
            if (count > 0) append("，已筛选 $count 位作者")
            if (interceptedOnly) append("，只看拦截删除")
        }
        state.filter.setActive(count > 0 || interceptedOnly, count, filterDescription)
        state.archive.setActive(false, description = "保存朋友圈")
    }

    private fun clearFilter(activity: Activity): Boolean {
        MomentsFilterState.saveSelectedAuthors(activity, emptySet())
        MomentsFilterState.saveInterceptedOnly(activity, false)
        adapters.values.toList().forEach(MomentsFilterAdapter::refresh)
        recyclerAdapters.values.toList().forEach(MomentsFilterRecyclerAdapter::refresh)
        updateButtonState(activity, buttons[activity])
        Toast.makeText(activity, "已清空筛选", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun filterAuthors(list: View?): List<MomentsAuthor> {
        val authors = when (list) {
            is ListView -> adapters[list]?.authors.orEmpty()
            is RecyclerView -> recyclerAdapters[list]?.authors.orEmpty()
            else -> emptyList()
        }
        return MomentsFilterLogic.filterAuthors(authors, "")
    }

    private fun findTimelineList(root: View?): View? {
        if (root == null) return null
        var fallback: ListView? = null
        var preferredList: ListView? = null
        val recyclers = ArrayList<RecyclerView>()
        fun visit(view: View) {
            if (view is RecyclerView) {
                val className = view.javaClass.name
                val resource = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
                if ((resource == "hbs" || className.contains("ImproveRecyclerView")) && view !in recyclers) recyclers += view
            }
            if (view is ListView) {
                val className = view.javaClass.name
                val resource = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
                if (className == "com.tencent.mm.ui.widget.listview.PullDownListView") preferredList = view
                else if (resource == "list" || view.id == android.R.id.list) fallback = view
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(root)
        val candidates = recyclers.map { candidate ->
            val adapter = candidate.adapter
            MomentsTimelineCandidate(adapter != null, runCatching { adapter?.itemCount ?: 0 }.getOrDefault(0))
        }
        val recyclerIndex = MomentsTimelineSelection.choose(candidates, preferredList != null || fallback != null)
        return recyclerIndex?.let(recyclers::getOrNull) ?: preferredList ?: fallback ?: recyclers.firstOrNull()
    }

    private fun findButtonParent(root: View?): ButtonHost? {
        if (root == null) return null
        var toolbar: ViewGroup? = null
        var group: ViewGroup? = null
        fun visit(view: View) {
            val name = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
            if (view is ViewGroup && name == "coy") group = view
            if (view is ViewGroup && view.javaClass.name == "androidx.appcompat.widget.Toolbar") toolbar = view
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(root)
        val directParent = group?.parent as? ViewGroup
        if (directParent != null) {
            val directName = runCatching { directParent.resources.getResourceEntryName(directParent.id) }.getOrDefault("")
            val host = if (directName == "coz") directParent.parent as? ViewGroup ?: directParent else directParent
            val reserved = directParent.width.takeIf { it > 0 } ?: directParent.layoutParams?.width?.takeIf { it > 0 } ?: 0
            return ButtonHost(host, group, reserved)
        }
        val host = toolbar ?: return null
        return ButtonHost(host, null, 0)
    }

    private fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density + .5f).toInt()

    private fun ViewGroup.children(): Sequence<View> = sequence {
        for (index in 0 until childCount) yield(getChildAt(index))
    }
}
