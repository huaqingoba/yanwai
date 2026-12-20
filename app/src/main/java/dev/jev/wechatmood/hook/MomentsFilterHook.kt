package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RelativeLayout
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.glass.GlassMaterial
import dev.jev.wechatmood.glass.LiquidGlass
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

internal object MomentsFilterHook {
    private const val ACTIVITY_NAME = "com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI"
    private const val OVERLAY_TAG = "dev.jev.wechatmood.moments.filter.buttons"
    private val main = Handler(Looper.getMainLooper())
    private val adapters = Collections.synchronizedMap(WeakHashMap<ListView, MomentsFilterAdapter>())
    private val buttons = Collections.synchronizedMap(WeakHashMap<Activity, TopButtons>())
    private val panels = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<MomentsFilterPanel>>())
    private var installed = false

    private data class TopButtons(val filter: TopButton, val archive: TopButton)
    private data class ButtonHost(val parent: ViewGroup, val slotGroup: ViewGroup?, val reservedWidth: Int)

    private class TopButton(
        val root: LinearLayout,
        private val icon: TextView,
        private val label: TextView,
        private val surface: dev.jev.wechatmood.glass.LiquidGlassDrawable,
        private val baseLabel: String,
    ) {
        fun setActive(active: Boolean, count: Int = 0) {
            val color = if (active) MomentsGlassPalette.accent(root.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES)
            else MomentsGlassPalette.ink(root.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES)
            icon.setTextColor(color)
            label.setTextColor(color)
            surface.setBorderColor(if (active) color else MomentsGlassPalette.border(
                root.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES))
            label.text = if (count > 0) "$baseLabel $count" else baseLabel
            root.alpha = if (active) 1f else .82f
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
        if (list != null) installAdapter(activity, list)
        installButtons(activity)
        if ((list == null || !buttons.containsKey(activity)) && attempt < 30) {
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
            selectedAuthors = { MomentsFilterState.selectedAuthors(activity) },
            onAuthorsChanged = { authors ->
                val state = panels[activity]?.get()
                state?.updateAuthors(authors)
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
        val filter = makeButton(activity, "☷", "筛选", "朋友圈筛选") {
            openFilter(activity)
        }
        val archive = makeButton(activity, "▣", "保存", "查看 WeKit 保存的朋友圈") {
            openArchive(activity)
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

    private fun makeButton(activity: Activity, glyph: String, text: String, description: String, onClick: () -> Unit): TopButton {
        val dark = activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = description
            setPadding(dp(activity, 4), dp(activity, 3), dp(activity, 4), dp(activity, 3))
        }
        val surface = LiquidGlass.surface(root, radiusDp = 18f, fill = MomentsGlassPalette.fill(dark),
            tintAlpha = GlassMaterial.SURFACE_TINT_ALPHA, border = MomentsGlassPalette.border(dark))
        root.background = surface
        LiquidGlass.bindActivityBackdrop(root, surface)
        root.foreground = RippleDrawable(ColorStateList.valueOf((MomentsGlassPalette.accent(dark) and 0x00FFFFFF) or 0x33000000), null, null)
        val icon = TextView(activity).apply {
            this.text = glyph
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(MomentsGlassPalette.ink(dark))
        }
        val label = TextView(activity).apply {
            this.text = text
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(MomentsGlassPalette.ink(dark))
            maxLines = 1
        }
        root.addView(icon, LinearLayout.LayoutParams(-1, dp(activity, 27)))
        root.addView(label, LinearLayout.LayoutParams(-1, dp(activity, 20)))
        root.setOnClickListener { onClick() }
        return TopButton(root, icon, label, surface, text)
    }

    private fun openFilter(activity: Activity) {
        val list = findTimelineList(activity.window?.decorView)
        val filter = list?.let { adapters[it] }
        filter?.refresh()
        val authors = filterAuthors(list)
        val selected = MomentsFilterState.selectedAuthors(activity)
        val panel = MomentsFilterPanel.showAuthorFilter(activity, authors, selected) { next ->
            MomentsFilterState.saveSelectedAuthors(activity, next)
            adapters.values.toList().forEach(MomentsFilterAdapter::refresh)
            updateButtonState(activity, buttons[activity])
            MoodLog.i("MOMENTS_FILTER_APPLY selected=${next.size}")
        }
        panels[activity] = WeakReference(panel)
        MoodLog.i("MOMENTS_FILTER_OPEN authors=${authors.size} selected=${selected.size}")
    }

    private fun openArchive(activity: Activity) {
        val selected = MomentsFilterState.selectedAuthors(activity, archive = true)
        MoodLog.i("WEKIT_MOMENTS_OPEN selected=${selected.size}")
        Thread {
            val page = runCatching { MomentsDatabaseHistory.load() }.onFailure {
                MoodLog.e("WEKIT_MOMENTS_LOAD_FAILED", it)
            }.getOrDefault(MomentsDatabaseHistory.Page(0, emptyList(), 0, emptyList()))
            main.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val panel = MomentsFilterPanel.showArchive(activity, page, selected) { next ->
                    MomentsFilterState.saveSelectedAuthors(activity, next, archive = true)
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

    private fun updateButtonState(activity: Activity, state: TopButtons?) {
        state ?: return
        val count = MomentsFilterState.selectedAuthors(activity).size
        val archiveCount = MomentsFilterState.selectedAuthors(activity, archive = true).size
        state.filter.setActive(count > 0, count)
        state.archive.setActive(archiveCount > 0, archiveCount)
    }

    private fun filterAuthors(list: ListView?): List<MomentsAuthor> {
        val adapter = list?.let { adapters[it] } ?: return emptyList()
        val authors = ArrayList<MomentsAuthor>()
        val count = runCatching { adapter.source.count }.getOrDefault(0)
        for (position in 0 until count) {
            MomentsSnsReflection.extract(runCatching { adapter.source.getItem(position) }.getOrNull())?.author?.let(authors::add)
        }
        return MomentsFilterLogic.filterAuthors(authors, "")
    }

    private fun findTimelineList(root: View?): ListView? {
        if (root == null) return null
        var fallback: ListView? = null
        fun visit(view: View): ListView? {
            if (view is ListView) {
                val className = view.javaClass.name
                val resource = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
                if (className == "com.tencent.mm.ui.widget.listview.PullDownListView") return view
                if (resource == "list" || view.id == android.R.id.list) fallback = view
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))?.let { return it }
            return null
        }
        return visit(root) ?: fallback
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
