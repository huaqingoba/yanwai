package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
    private val ensureStates = Collections.synchronizedMap(WeakHashMap<Activity, EnsureState>())
    private val installStates = Collections.synchronizedMap(WeakHashMap<View, String>())
    private var installed = false

    private data class TopButtons(val filter: TopButton, val archive: TopButton)
    private data class ButtonHost(val parent: ViewGroup, val slotGroup: ViewGroup?, val reservedWidth: Int)

    private class EnsureState(activity: Activity) : Runnable {
        val activity = WeakReference(activity)
        val startedAt = SystemClock.uptimeMillis()
        var attempts = 0
        var lastTimelineSignature: String? = null

        override fun run() {
            val host = activity.get() ?: return
            ensure(host, this)
        }
    }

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
        listOf("setAdapter", "swapAdapter").forEach { methodName ->
            runCatching {
                XposedBridge.hookAllMethods(RecyclerView::class.java, methodName, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.args.firstOrNull() is MomentsFilterRecyclerAdapter) return
                        val recycler = param.thisObject as? RecyclerView ?: return
                        val activity = activityFrom(recycler.context) ?: return
                        if (activity.javaClass.name == ACTIVITY_NAME) attach(activity)
                    }
                })
                hooks++
            }.onFailure { MoodLog.e("MOMENTS_FILTER_HOOK_FAILED $methodName", it) }
        }
        installed = hooks > 0
        MoodLog.i("MOMENTS_FILTER_HOOKS class=$ACTIVITY_NAME count=$hooks installed=$installed")
    }

    fun attach(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        main.post {
            if (activity.isFinishing || activity.isDestroyed || ensureStates.containsKey(activity)) return@post
            val state = EnsureState(activity)
            ensureStates[activity] = state
            main.post(state)
        }
    }

    private fun ensure(activity: Activity, state: EnsureState) {
        if (activity.isFinishing || activity.isDestroyed) {
            ensureStates.remove(activity)
            return
        }
        val list = findTimelineList(activity.window?.decorView, ++state.attempts, state)
        val attached = when (list) {
            is ListView -> installAdapter(activity, list)
            is RecyclerView -> installRecyclerAdapter(activity, list)
            else -> false
        }
        installButtons(activity)
        if (attached) {
            ensureStates.remove(activity)
            return
        }
        val interval = if (SystemClock.uptimeMillis() - state.startedAt < 10_000L) 350L else 1_000L
        main.postDelayed(state, interval)
    }

    private fun installAdapter(activity: Activity, list: ListView): Boolean {
        val source = list.adapter ?: return false
        val existing = adapters[list]
        if (existing != null && existing.source === source) {
            existing.refresh()
            logInstallState(list, "list-source:${source.javaClass.name}", "MOMENTS_FILTER_ADAPTER_REUSED class=${source.javaClass.name} count=${source.count}")
            return true
        }
        if (existing != null) existing.close()
        val filter = MomentsFilterAdapter(
            source = source,
            list = list,
            selectedCriteria = { MomentsFilterState.criteria(activity) },
            onMappingChanged = { authors, unresolved, posts ->
                val state = panels[activity]?.get()
                state?.updateData(authors, unresolved, posts.map(MomentsFeedItem::toSavedMoment))
            },
        )
        adapters[list] = filter
        return runCatching {
            list.tag = filter
            list.adapter = filter
            MoodLog.i("MOMENTS_FILTER_ADAPTER_ATTACHED class=${source.javaClass.name} count=${source.count}")
            true
        }.onFailure { error ->
            adapters.remove(list)
            filter.close()
            MoodLog.e("MOMENTS_FILTER_ADAPTER_FAILED", error)
            false
        }.getOrDefault(false)
    }

    private fun installRecyclerAdapter(activity: Activity, recycler: RecyclerView): Boolean {
        val source = recycler.adapter
        if (source == null) {
            recyclerAdapters.remove(recycler)?.close()
            logInstallState(recycler, "recycler:null", "MOMENTS_FILTER_RECYCLER_STATE adapterNull=true action=wait")
            return false
        }
        val existing = recyclerAdapters[recycler]
        if (existing != null && !MomentsTimelineSelection.adapterChanged(existing.source, source)) {
            existing.refresh()
            logInstallState(recycler, "recycler:wrapped:${source.javaClass.name}", "MOMENTS_FILTER_RECYCLER_STATE adapterNull=false status=wrapped source=${source.javaClass.name}")
            return true
        }
        if (source is MomentsFilterRecyclerAdapter) {
            recyclerAdapters[recycler] = source
            logInstallState(recycler, "recycler:filter:${source.source.javaClass.name}", "MOMENTS_FILTER_RECYCLER_STATE adapterNull=false status=alreadyWrapped source=${source.source.javaClass.name}")
            return true
        }
        existing?.close()
        val filter = MomentsFilterRecyclerAdapter(
            source = source,
            recyclerView = recycler,
            selectedCriteria = { MomentsFilterState.criteria(activity) },
            onMappingChanged = { authors, unresolved, posts ->
                panels[activity]?.get()?.updateData(authors, unresolved, posts.map(MomentsFeedItem::toSavedMoment))
            },
        )
        recyclerAdapters[recycler] = filter
        return runCatching {
            recycler.tag = filter
            recycler.adapter = filter
            MoodLog.i(MomentsTimelineSelection.attachmentLog(source.javaClass.name, source.itemCount, filter.observerRegistered))
            if (!filter.observerRegistered) MoodLog.w("MOMENTS_FILTER_RECYCLER_OBSERVER_UNAVAILABLE adapter=${source.javaClass.name}")
            logInstallState(recycler, "recycler:wrapped:${source.javaClass.name}", "MOMENTS_FILTER_RECYCLER_STATE adapterNull=false status=wrapped source=${source.javaClass.name}")
            true
        }.onFailure { error ->
            recyclerAdapters.remove(recycler)
            filter.close()
            MoodLog.e("MOMENTS_FILTER_RECYCLER_FAILED", error)
            false
        }.getOrDefault(false)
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
        val criteria = MomentsFilterState.criteria(activity)
        val loadedPosts = when (list) {
            is ListView -> adapters[list]?.loadedPosts.orEmpty()
            is RecyclerView -> recyclerAdapters[list]?.loadedPosts.orEmpty()
            else -> emptyList()
        }.map(MomentsFeedItem::toSavedMoment)
        val panel = MomentsFilterPanel.showAuthorFilter(activity, authors, unresolved, loadedPosts, criteria) { next ->
            MomentsFilterState.saveCriteria(activity, next)
            adapters.values.toList().forEach(MomentsFilterAdapter::refresh)
            recyclerAdapters.values.toList().forEach(MomentsFilterRecyclerAdapter::refresh)
            updateButtonState(activity, buttons[activity])
            MoodLog.i("MOMENTS_FILTER_APPLY selected=${next.authors.size} interceptedOnly=${next.interceptedOnly} dateFrom=${next.dateFrom} dateTo=${next.dateTo} types=${next.types.map { it.name }.sorted()} tags=${next.tags.sorted()} search=${next.query.isNotBlank()}")
        }
        panels[activity] = WeakReference(panel)
        MoodLog.i("MOMENTS_FILTER_OPEN authors=${authors.size} unresolved=$unresolved selected=${criteria.authors.size} interceptedOnly=${criteria.interceptedOnly} dateFrom=${criteria.dateFrom} dateTo=${criteria.dateTo} types=${criteria.types.map { it.name }.sorted()} tags=${criteria.tags.sorted()}")
    }

    private fun openArchive(activity: Activity) {
        val criteria = MomentsFilterState.criteria(activity, archive = true)
        MoodLog.i("WEKIT_MOMENTS_OPEN selected=${criteria.authors.size}")
        Thread {
            val page = runCatching { MomentsDatabaseHistory.load() }.onFailure {
                MoodLog.e("WEKIT_MOMENTS_LOAD_FAILED", it)
            }.getOrDefault(MomentsDatabaseHistory.Page(0, emptyList(), 0, emptyList()))
            main.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val panel = MomentsFilterPanel.showArchive(activity, page, criteria) { next ->
                    MomentsFilterState.saveCriteria(activity, next, archive = true)
                    updateButtonState(activity, buttons[activity])
                    MoodLog.i("WEKIT_MOMENTS_FILTER_APPLY selected=${next.authors.size} interceptedOnly=${next.interceptedOnly} dateFrom=${next.dateFrom} dateTo=${next.dateTo} types=${next.types.map { it.name }.sorted()} tags=${next.tags.sorted()}")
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
        val criteria = MomentsFilterState.criteria(activity)
        val timeline = findTimelineList(activity.window?.decorView)
        val feedItems = when (timeline) {
            is ListView -> adapters[timeline]?.filteredPosts.orEmpty()
            is RecyclerView -> recyclerAdapters[timeline]?.filteredPosts.orEmpty()
            else -> emptyList()
        }
        val current = MomentsFilterLogic.filterMoments(feedItems.map(MomentsFeedItem::toSavedMoment), criteria)
            .distinctBy { it.snsId.ifBlank { "${it.author.id}:${it.createdAt}:${it.body}" } }
        MomentsExportPanel.show(activity, current)
        MoodLog.i("MOMENTS_EXPORT_OPEN source=current count=${current.size} selectedAuthors=${criteria.authors.size} interceptedOnly=${criteria.interceptedOnly} dateFrom=${criteria.dateFrom} dateTo=${criteria.dateTo} types=${criteria.types.map { it.name }.sorted()} tags=${criteria.tags.sorted()}")
    }

    private fun updateButtonState(activity: Activity, state: TopButtons?) {
        state ?: return
        val criteria = MomentsFilterState.criteria(activity)
        val count = criteria.authors.size
        val filterDescription = buildString {
            append("朋友圈筛选")
            if (count > 0) append("，已筛选 $count 位作者")
            if (criteria.interceptedOnly) append("，只看拦截删除")
            if (criteria.dateFrom != null || criteria.dateTo != null) append("，已按日期筛选")
            if (criteria.types.isNotEmpty()) append("，类型 ${criteria.types.size} 项")
            if (criteria.tags.isNotEmpty()) append("，标签 ${criteria.tags.size} 项")
            if (criteria.query.isNotBlank()) append("，已搜索")
        }
        state.filter.setActive(criteria.isActive, count, filterDescription)
        state.archive.setActive(false, description = "保存朋友圈")
    }

    private fun clearFilter(activity: Activity): Boolean {
        MomentsFilterState.saveCriteria(activity, MomentsFilterCriteria())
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

    private fun findTimelineList(root: View?, attempt: Int? = null, state: EnsureState? = null): View? {
        if (root == null) return null
        var fallback: ListView? = null
        var preferredList: ListView? = null
        val recyclers = ArrayList<RecyclerView>()
        val lists = ArrayList<ListView>()
        fun visit(view: View) {
            if (view is RecyclerView) {
                val className = view.javaClass.name
                val resource = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
                if ((resource == "hbs" || className.contains("ImproveRecyclerView")) && view !in recyclers) recyclers += view
            }
            if (view is ListView) {
                val className = view.javaClass.name
                val resource = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
                if (className == "com.tencent.mm.ui.widget.listview.PullDownListView") {
                    preferredList = view
                    if (view !in lists) lists += view
                } else if (resource == "list" || view.id == android.R.id.list) {
                    fallback = view
                    if (view !in lists) lists += view
                }
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(root)
        val candidates = recyclers.map { candidate ->
            val adapter = candidate.adapter
            MomentsTimelineCandidate(adapter != null, runCatching { adapter?.itemCount ?: 0 }.getOrDefault(0))
        }
        val recyclerIndex = MomentsTimelineSelection.choose(candidates, hasLegacyList = false)
        val chosen = recyclerIndex?.let(recyclers::getOrNull) ?: preferredList ?: fallback
        if (attempt != null && state != null) {
            val recyclerStatus = recyclers.joinToString(";") { timelineDescriptor(it) }
            val listStatus = lists.joinToString(";") { timelineDescriptor(it) }
            val chosenStatus = chosen?.let(::timelineDescriptor) ?: "none"
            val adapterNull = when (chosen) {
                is RecyclerView -> chosen.adapter == null
                is ListView -> chosen.adapter == null
                else -> true
            }
            val signature = "$recyclerStatus|$listStatus|$chosenStatus|$adapterNull"
            if (signature != state.lastTimelineSignature) {
                state.lastTimelineSignature = signature
                MoodLog.i("MOMENTS_FILTER_TIMELINE attempt=$attempt recyclers=[$recyclerStatus] lists=[$listStatus] chosen=$chosenStatus adapterNull=$adapterNull")
            }
        }
        return chosen
    }

    private fun timelineDescriptor(view: View): String {
        val resource = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
        val adapter = when (view) {
            is RecyclerView -> view.adapter?.let { "${it.javaClass.name}:${runCatching { it.itemCount }.getOrDefault(-1)}" }
            is ListView -> view.adapter?.let { "${it.javaClass.name}:${runCatching { it.count }.getOrDefault(-1)}" }
            else -> null
        }
        return "${view.javaClass.name}/id=${view.id}:${resource.ifBlank { "-" }}/count=${adapter?.substringAfterLast(':') ?: 0}/adapter=${adapter?.substringBeforeLast(':') ?: "null"}"
    }

    private fun logInstallState(view: View, signature: String, message: String) {
        if (installStates[view] == signature) return
        installStates[view] = signature
        MoodLog.i(message)
    }

    private fun activityFrom(context: Context): Activity? {
        var current = context
        while (current is ContextWrapper && current !is Activity) {
            val next = current.baseContext
            if (next === current) break
            current = next
        }
        return current as? Activity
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
