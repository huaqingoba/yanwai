package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RelativeLayout
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.R
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.Executors

internal object MomentsFilterHook {
    private const val ACTIVITY_NAME = "com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI"
    private const val RECYCLER_VIEW_NAME = "androidx.recyclerview.widget.RecyclerView"
    private const val OVERLAY_TAG = "dev.jev.wechatmood.moments.filter.buttons"
    private const val BUTTON_COUNT = 2
    private val main = Handler(Looper.getMainLooper())
    private val contactLabelLoader = Executors.newSingleThreadExecutor { task ->
        Thread(task, "yanwai-moments-labels").apply { isDaemon = true }
    }
    private val contactLabelCallbacks = mutableListOf<(MomentsContactLabelSnapshot) -> Unit>()
    private var contactLabelLoadInFlight = false
    private var lastContactLabelWarmupAt = 0L
    private val adapters = Collections.synchronizedMap(WeakHashMap<ListView, MomentsFilterAdapter>())
    private val recyclerBindings = Collections.synchronizedMap(WeakHashMap<Any, FilterBinding>())
    private val buttons = Collections.synchronizedMap(WeakHashMap<Activity, TopButtons>())
    private val iconLogStates = Collections.synchronizedMap(WeakHashMap<Activity, MutableMap<Int, Boolean>>())
    private val buttonLayoutLogStates = Collections.synchronizedMap(WeakHashMap<View, String>())
    private val panels = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<MomentsFilterPanel>>())
    private val ensureStates = Collections.synchronizedMap(WeakHashMap<Activity, EnsureState>())
    private val installStates = Collections.synchronizedMap(WeakHashMap<View, String>())
    private val hookedMethods = Collections.synchronizedSet(mutableSetOf<Method>())
    private val bindPositionContexts = ThreadLocal<IdentityHashMap<Any, MutableSet<Any>>>()
    private val activeBindDepth = ThreadLocal<Int>()
    private val notificationRefresh = ThreadLocal<MutableSet<Any>>()
    private const val BIND_TRANSLATED_EXTRA = "dev.jev.wechatmood.moments.bind-position-translated"
    @Volatile private var applicationContext: Context? = null
    @Volatile private var appAdapterClass: Class<*>? = null
    @Volatile private var appViewHolderClass: Class<*>? = null
    private var installed = false

    private data class TopButtons(val filter: TopButton, val archive: TopButton)
    private data class ButtonHost(val parent: ViewGroup, val slotGroup: ViewGroup?, val reservedWidth: Int)
    private data class GroupPosition(val top: Int, val translationY: Float)

    private class EnsureState(activity: Activity) : Runnable {
        val activity = WeakReference(activity)
        val startedAt = SystemClock.uptimeMillis()
        var attempts = 0
        var lastTimelineSignature: String? = null
        var lastButtonPendingSignature: String? = null

        override fun run() {
            val host = activity.get() ?: return
            ensure(host, this)
        }
    }

    private class TopButton(val root: ImageView, private val baseDescription: String) {
        fun setActive(active: Boolean, description: String = baseDescription) {
            val dark = root.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
            val color = if (active) MomentsGlassPalette.accent(dark) else MomentsGlassPalette.ink(dark)
            root.imageTintList = ColorStateList.valueOf(color)
            root.alpha = if (active) 1f else .82f
            root.contentDescription = description
        }
    }

    fun install(context: Context) {
        applicationContext = context.applicationContext
        installContactLabelQueryHooks(context)
        MomentsUserAlbumHook.install(context)
        MomentsAntiDeleteHook.install(context)
        if (installed) return
        val activityClass = runCatching { Class.forName(ACTIVITY_NAME, false, context.classLoader) }.getOrNull()
        if (activityClass == null) {
            MoodLog.w("MOMENTS_FILTER_LOCATE_FAILED class=$ACTIVITY_NAME")
            return
        }
        val moduleLoader = MomentsFilterHook::class.java.classLoader
        val moduleRecyclerClass = runCatching {
            Class.forName(RECYCLER_VIEW_NAME, false, moduleLoader)
        }.getOrNull()
        val appRecyclerClass = runCatching {
            Class.forName(RECYCLER_VIEW_NAME, false, context.classLoader)
        }.getOrNull()
        if (appRecyclerClass == null) {
            MoodLog.w("MOMENTS_FILTER_LOCATE_FAILED class=$RECYCLER_VIEW_NAME loader=${context.classLoader}")
            return
        }
        appAdapterClass = runCatching {
            Class.forName("$RECYCLER_VIEW_NAME\$Adapter", false, context.classLoader)
        }.getOrNull()
        appViewHolderClass = runCatching {
            Class.forName("$RECYCLER_VIEW_NAME\$ViewHolder", false, context.classLoader)
        }.getOrNull()
        MoodLog.i(
            "MOMENTS_FILTER_RV_CLASS same=${moduleRecyclerClass === appRecyclerClass} " +
                "module=${moduleLoader ?: "bootstrap"} app=${appRecyclerClass.classLoader ?: "bootstrap"}",
        )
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
                XposedBridge.hookAllMethods(appRecyclerClass, methodName, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val recycler = param.thisObject as? View ?: return
                        if (!isRecyclerLike(recycler)) return
                        val activity = activityFrom(recycler.context) ?: return
                        if (activity.javaClass.name == ACTIVITY_NAME) attach(activity)
                    }
                })
                hooks++
            }.onFailure { MoodLog.e("MOMENTS_FILTER_HOOK_FAILED $methodName", it) }
        }
        appAdapterClass?.let { adapterType ->
            hooks += hookAdapterNotifications(adapterType)
        }
        installed = hooks > 0
        MoodLog.i("MOMENTS_FILTER_HOOKS class=$ACTIVITY_NAME count=$hooks installed=$installed")
    }

    private fun installContactLabelQueryHooks(context: Context) {
        MomentsFilterSqlHook.install(context)
    }

    fun attach(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        main.post {
            if (activity.isFinishing || activity.isDestroyed || ensureStates.containsKey(activity)) return@post
            warmContactLabelsIfNeeded(activity)
            val state = EnsureState(activity)
            ensureStates[activity] = state
            main.post(state)
        }
    }

    fun refreshActiveLabelQueries() {
        main.post {
            val context = applicationContext ?: return@post
            val snapshot = MomentsContactLabelCache.snapshot()
            val selectedLabels = MomentsFilterState.criteria(context).labels
            if (!snapshot.loaded || selectedLabels.isEmpty()) return@post
            val activities = synchronized(buttons) { buttons.keys.toList() }
            activities.filterNot { it.isFinishing || it.isDestroyed }.forEach { activity ->
                val refreshed = refreshTimelineQuery(activity)
                MoodLog.i("MOMENTS_LABEL_FILTER_WARM selected=${selectedLabels.size} " +
                    "wxids=${MomentsContactLabelResolver.wxidsForLabels(snapshot, selectedLabels).size} refresh=$refreshed")
            }
        }
    }

    fun refreshActiveCriteriaQueries(index: MomentsDbIndex? = MomentsDbIndexCache.current()) {
        main.post {
            val context = applicationContext ?: return@post
            if (index != null && MomentsDbIndexCache.current() === index) {
                panels.values.mapNotNull { it.get() }.forEach { it.updateDbIndex(index) }
            }
            if (!MomentsFilterState.criteria(context).isActive) return@post
            val activities = synchronized(buttons) { buttons.keys.toList() }
            activities.filterNot { it.isFinishing || it.isDestroyed }.forEach { activity ->
                val refreshed = refreshTimelineQuery(activity)
                MoodLog.i("MOMENTS_FILTER_REFRESH method=activeCriteria ok=$refreshed")
            }
        }
    }

    private fun warmContactLabelsIfNeeded(activity: Activity) {
        val needsLabels = runCatching { MomentsFilterState.criteria(activity).labels.isNotEmpty() }.getOrDefault(false)
        if (!needsLabels || MomentsContactLabelCache.snapshot().loaded) return
        val now = SystemClock.uptimeMillis()
        val shouldLoad = synchronized(contactLabelCallbacks) {
            if (contactLabelLoadInFlight || now - lastContactLabelWarmupAt < 2_000L) false else {
                lastContactLabelWarmupAt = now
                true
            }
        }
        if (shouldLoad) refreshContactLabels { snapshot ->
            if (!snapshot.loaded || activity.isFinishing || activity.isDestroyed) return@refreshContactLabels
            val selectedLabels = MomentsFilterState.criteria(activity).labels
            if (selectedLabels.isNotEmpty()) {
                val refreshed = refreshTimelineQuery(activity)
                val wxids = MomentsContactLabelResolver.wxidsForLabels(snapshot, selectedLabels)
                MoodLog.i("MOMENTS_LABEL_FILTER_WARM selected=${selectedLabels.size} wxids=${wxids.size} refresh=$refreshed")
            }
        }
    }

    private fun refreshContactLabels(onLoaded: (MomentsContactLabelSnapshot) -> Unit = {}) {
        val shouldStart = synchronized(contactLabelCallbacks) {
            contactLabelCallbacks += onLoaded
            if (contactLabelLoadInFlight) false else {
                contactLabelLoadInFlight = true
                true
            }
        }
        if (!shouldStart) return
        contactLabelLoader.execute {
            val loaded = ReplyDatabaseHistory.momentsContactLabels()
            if (loaded != null) MomentsContactLabelCache.update(loaded)
            val snapshot = MomentsContactLabelCache.snapshot()
            main.post {
                val callbacks = synchronized(contactLabelCallbacks) {
                    contactLabelLoadInFlight = false
                    contactLabelCallbacks.toList().also { contactLabelCallbacks.clear() }
                }
                if (loaded != null) {
                    adapters.values.toList().forEach(MomentsFilterAdapter::refresh)
                    refreshRecyclerBindings()
                    panels.values.mapNotNull { it.get() }.forEach { it.updateContactLabels(snapshot) }
                }
                callbacks.forEach { callback ->
                    runCatching { callback(snapshot) }.onFailure { MoodLog.e("MOMENTS_FILTER_LABELS_CALLBACK_FAILED", it) }
                }
            }
        }
    }

    private fun ensure(activity: Activity, state: EnsureState) {
        if (activity.isFinishing || activity.isDestroyed) {
            ensureStates.remove(activity)
            return
        }
        warmContactLabelsIfNeeded(activity)
        val list = findTimelineList(activity.window?.decorView, ++state.attempts, state)
        val adapterAttached = when (list) {
            is ListView -> installAdapter(activity, list)
            else -> if (list != null && isRecyclerLike(list)) installRecyclerAdapter(activity, list) else false
        }
        val buttonsAttached = installButtons(activity, state)
        if (!MomentsFilterInstallPolicy.shouldContinue(adapterAttached, buttonsAttached)) {
            ensureStates.remove(activity)
            return
        }
        val interval = if (SystemClock.uptimeMillis() - state.startedAt < 10_000L) 350L else 1_000L
        main.postDelayed(state, interval)
    }

    private fun installAdapter(activity: Activity, list: ListView): Boolean {
        val source = list.adapter ?: return false
        val existing = adapters[list]
        if (existing != null && (existing.source === source || source === existing)) {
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
                state?.updateData(authors, unresolved, posts.map(MomentsFeedItem::toSavedMoment), MomentsContactLabelCache.snapshot())
            },
            indexProvider = MomentsDbIndexCache::current,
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

    private fun installRecyclerAdapter(activity: Activity, recycler: View): Boolean {
        val source = recyclerAdapter(recycler)
        if (source == null) {
            detachRecyclerBindings(recycler)
            logInstallState(recycler, "recycler:null", "MOMENTS_FILTER_RECYCLER_STATE adapterNull=true action=wait")
            return false
        }
        detachRecyclerBindings(recycler, source)
        val activityReference = WeakReference(activity)
        val criteriaProvider: () -> MomentsFilterCriteria = {
            activityReference.get()?.let(MomentsFilterState::criteria) ?: MomentsFilterCriteria()
        }
        val mappingChanged: (MomentsFilterSnapshot) -> Unit = { snapshot ->
            activityReference.get()?.let { owner ->
                main.post {
                    panels[owner]?.get()?.updateData(
                        snapshot.authors,
                        snapshot.unresolvedCount,
                        snapshot.loadedPosts.map(MomentsFeedItem::toSavedMoment),
                        MomentsContactLabelCache.snapshot(),
                    )
                }
            }
        }
        val binding = synchronized(recyclerBindings) {
            recyclerBindings[source]?.also { it.updateCallbacks(criteriaProvider, mappingChanged) }
                ?: FilterBinding(source, criteriaProvider, mappingChanged, MomentsDbIndexCache::current)
                    .also { recyclerBindings[source] = it }
        }
        binding.addRecycler(recycler)
        if (!hookAdapterInstance(source)) return false
        val reflectedCount = invokeIntMethod(source, "getItemCount") ?: 0
        val count = binding.sourceCount.takeIf { it >= 0 } ?: reflectedCount
        binding.filteredCount(count)
        MoodLog.i(MomentsTimelineSelection.attachmentLog(source.javaClass.name, count))
        logInstallState(
            recycler,
            "recycler:hooked:${source.javaClass.name}",
            "MOMENTS_FILTER_RECYCLER_STATE adapterNull=false status=hooked source=${source.javaClass.name}",
        )
        return true
    }

    private fun hookAdapterInstance(adapter: Any): Boolean {
        val type = adapter.javaClass
        var countHooked = false
        val countMethod = findAdapterMethod(type, "getItemCount", 0)
        if (countMethod != null) {
            countHooked = hookOnce(countMethod, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val binding = bindingFor(param.thisObject) ?: return
                    val rawCount = param.result as? Int ?: return
                    param.result = binding.filteredCount(rawCount)
                }
            })
        }
        listOf("getItemViewType", "getItemId").forEach { name ->
            findAdapterMethod(type, name, 1)?.let { method ->
                hookOnce(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if ((activeBindDepth.get() ?: 0) > 0) return
                        val binding = bindingFor(param.thisObject) ?: return
                        val position = param.args.firstOrNull() as? Int ?: return
                        param.args[0] = binding.sourcePosition(position)
                    }
                })
            }
        }
        hookBindMethods(type)
        appAdapterClass?.let(::hookAdapterNotifications)
        return countHooked
    }

    private fun bindingFor(adapter: Any?): FilterBinding? = adapter?.let { recyclerBindings[it] }

    private fun findAdapterMethod(type: Class<*>, name: String, parameterCount: Int): Method? =
        generateSequence(type as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == name && it.parameterCount == parameterCount }
            ?.also { runCatching { it.isAccessible = true } }

    private fun hookOnce(method: Method, hook: XC_MethodHook): Boolean {
        synchronized(hookedMethods) {
            if (!hookedMethods.add(method)) return true
        }
        return runCatching {
            XposedBridge.hookMethod(method, hook)
            true
        }.onFailure {
            hookedMethods.remove(method)
            MoodLog.e("MOMENTS_FILTER_HOOK_FAILED method=${method.declaringClass.name}.${method.name}", it)
        }.getOrDefault(false)
    }

    private fun hookBindMethods(type: Class<*>) {
        val bindTwo = findBindMethod(type, 2)
        bindTwo?.let { method ->
            hookOnce(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val binding = bindingFor(param.thisObject) ?: return
                    val holder = param.args.firstOrNull() ?: return
                    beginBindPositionTranslation(param, binding, holder)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    finishBindPositionTranslation(param)
                }
            })
        }
        val bindThree = findBindMethod(type, 3)
        bindThree?.let { method ->
            hookOnce(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val binding = bindingFor(param.thisObject) ?: return
                    val holder = param.args.firstOrNull() ?: return
                    beginBindPositionTranslation(param, binding, holder)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    finishBindPositionTranslation(param)
                }
            })
        }
    }

    private fun beginBindPositionTranslation(
        param: XC_MethodHook.MethodHookParam,
        binding: FilterBinding,
        holder: Any,
    ) {
        val adapter = param.thisObject ?: return
        if (nestedBindContexts(adapter, holder, add = null)) return
        val position = param.args.getOrNull(1) as? Int ?: return
        nestedBindContexts(adapter, holder, add = true)
        param.args[1] = binding.sourcePosition(position)
        param.setObjectExtra(BIND_TRANSLATED_EXTRA, true)
        activeBindDepth.set((activeBindDepth.get() ?: 0) + 1)
    }

    private fun finishBindPositionTranslation(param: XC_MethodHook.MethodHookParam) {
        if (param.getObjectExtra(BIND_TRANSLATED_EXTRA) != true) return
        val depth = (activeBindDepth.get() ?: 0) - 1
        if (depth <= 0) activeBindDepth.remove() else activeBindDepth.set(depth)
        val adapter = param.thisObject ?: return
        val holder = param.args.firstOrNull() ?: return
        nestedBindContexts(adapter, holder, add = false)
        val binding = bindingFor(adapter) ?: return
        val sourcePosition = param.args.getOrNull(1) as? Int ?: return
        if (binding.captureBoundHolder(sourcePosition, holder)) refreshBinding(binding, scrollToTop = false)
    }

    private fun findBindMethod(type: Class<*>, parameterCount: Int): Method? =
        generateSequence(type as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { method ->
                method.name == "onBindViewHolder" && method.parameterCount == parameterCount &&
                    method.parameterTypes.getOrNull(1) == Int::class.javaPrimitiveType &&
                    method.parameterTypes.firstOrNull() === appViewHolderClass
            }
            ?.also { runCatching { it.isAccessible = true } }

    private fun nestedBindContexts(adapter: Any, holder: Any, add: Boolean?): Boolean {
        var contexts = bindPositionContexts.get()
        if (add == true && contexts == null) {
            contexts = IdentityHashMap()
            bindPositionContexts.set(contexts)
        }
        val active = contexts ?: return false
        if (add == true) {
            val holders = active.getOrPut(adapter) { Collections.newSetFromMap(IdentityHashMap()) }
            return holders.add(holder)
        }
        val holders = active[adapter] ?: return false
        if (add == false) {
            holders.remove(holder)
            if (holders.isEmpty()) active.remove(adapter)
            if (active.isEmpty()) bindPositionContexts.remove()
        }
        return holders.contains(holder)
    }

    private fun hookAdapterNotifications(adapterType: Class<*>): Int {
        val names = setOf(
            "notifyDataSetChanged", "notifyItemChanged", "notifyItemRangeChanged", "notifyItemInserted",
            "notifyItemRangeInserted", "notifyItemRemoved", "notifyItemRangeRemoved", "notifyItemMoved",
            "notifyItemRangeMoved",
        )
        return adapterType.declaredMethods.filter { it.name in names }.count { method ->
            hookOnce(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val binding = bindingFor(param.thisObject) ?: return
                    if (binding.isInternalRefresh()) return
                    if (param.method.name == "notifyDataSetChanged") {
                        binding.markSourceChanged()
                        return
                    }
                    val adapter = param.thisObject ?: return
                    val activeRefreshes = notificationRefresh.get()
                    if (activeRefreshes?.contains(adapter) == true) {
                        binding.markSourceChanged()
                        param.result = null
                        return
                    }
                    binding.markSourceChanged()
                    val refreshSet = activeRefreshes
                        ?: Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()).also { notificationRefresh.set(it) }
                    refreshSet.add(adapter)
                    val refreshed = try {
                        invokeAdapterDataSetChanged(adapter)
                    } finally {
                        refreshSet.remove(adapter)
                        if (refreshSet.isEmpty()) notificationRefresh.remove()
                    }
                    if (refreshed) {
                        param.result = null
                    } else {
                        MoodLog.w("MOMENTS_FILTER_NOTIFY_REFRESH_FAILED method=${param.method.name}")
                    }
                }
            })
        }
    }

    private fun invokeAdapterDataSetChanged(adapter: Any?): Boolean {
        adapter ?: return false
        val method = findAdapterMethod(adapter.javaClass, "notifyDataSetChanged", 0) ?: return false
        return runCatching {
            method.invoke(adapter)
            true
        }.onFailure { MoodLog.e("MOMENTS_FILTER_NOTIFY_REFRESH_FAILED", it) }
            .getOrDefault(false)
    }

    private fun detachRecyclerBindings(recycler: View, keepAdapter: Any? = null) {
        synchronized(recyclerBindings) {
            recyclerBindings.entries.toList().forEach { entry ->
                if (entry.key === keepAdapter) return@forEach
                if (entry.value.removeRecycler(recycler)) recyclerBindings.remove(entry.key)
            }
        }
    }

    private fun refreshRecyclerBindings() {
        synchronized(recyclerBindings) { recyclerBindings.values.toList() }.forEach {
            it.markCriteriaChanged()
            refreshBinding(it, scrollToTop = true)
        }
    }

    private fun refreshBinding(binding: FilterBinding, scrollToTop: Boolean) {
        binding.markCriteriaChanged()
        main.post {
            val adapter = binding.adapter ?: return@post
            binding.beginInternalRefresh()
            try {
                invokeInstanceMethod(adapter, "notifyDataSetChanged")
            } finally {
                binding.endInternalRefresh()
            }
            if (scrollToTop) binding.recyclers().forEach { recycler ->
                invokeInstanceMethod(recycler, "scrollToPosition", 0)
            }
        }
    }

    private fun recyclerAdapter(recycler: View): Any? = invokeInstanceMethod(recycler, "getAdapter")

    private fun invokeIntMethod(receiver: Any, name: String): Int? = invokeInstanceMethod(receiver, name) as? Int

    private fun invokeInstanceMethod(receiver: Any, name: String, vararg args: Any?): Any? {
        val method = generateSequence(receiver.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { candidate ->
                candidate.name == name && candidate.parameterCount == args.size &&
                    candidate.parameterTypes.indices.all { index ->
                        val argument = args[index] ?: return@all !candidate.parameterTypes[index].isPrimitive
                        val parameterType = candidate.parameterTypes[index]
                        parameterType.isInstance(argument) ||
                            parameterType == Int::class.javaPrimitiveType && argument is Int
                    }
            } ?: return null
        return runCatching {
            method.isAccessible = true
            method.invoke(receiver, *args)
        }.getOrNull()
    }

    private fun installButtons(activity: Activity, ensureState: EnsureState): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        val host = findButtonParent(activity.window?.decorView)
        if (host == null) {
            logButtonsPending(ensureState, hasParent = false, groupWidth = 0, hasOverlay = false)
            return false
        }
        val parent = host.parent
        val group = host.slotGroup
        if (parent.findViewWithTag<View>(OVERLAY_TAG) != null) {
            buttons[activity]?.let { updateButtonState(activity, it) }
            (parent.findViewWithTag<View>(OVERLAY_TAG) as? ViewGroup)?.let { updateButtonLayout(host, it) }
            ensureState.lastButtonPendingSignature = null
            return true
        }
        val fallbackSlotSize = dp(activity, 56)
        val slotWidth = buttonSlotWidth(group, fallbackSlotSize)
        val slotHeight = buttonSlotHeight(group, fallbackSlotSize)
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
        val params = buttonLayoutParams(parent, host, slotWidth, slotHeight)
        var attached = false
        runCatching {
            parent.addView(overlay, params)
            attached = parent.findViewWithTag<View>(OVERLAY_TAG) != null
            if (attached) {
                val state = TopButtons(filter, archive)
                buttons[activity] = state
                updateButtonState(activity, state)
                watchButtonLayout(activity, host, overlay)
                MoodLog.i("MOMENTS_FILTER_BUTTONS_ATTACHED parent=" + parent.javaClass.name +
                    " width=" + slotWidth + " height=" + slotHeight)
            }
        }.onFailure { MoodLog.e("MOMENTS_FILTER_BUTTONS_FAILED", it) }
        if (!attached) {
            logButtonsPending(ensureState, true, group?.width ?: 0,
                parent.findViewWithTag<View>(OVERLAY_TAG) != null)
        } else {
            ensureState.lastButtonPendingSignature = null
        }
        return attached
    }

    private fun makeButton(
        activity: Activity,
        iconRes: Int,
        description: String,
        onLongClick: (() -> Boolean)? = null,
        onClick: () -> Unit,
    ): TopButton {
        val drawable = loadModuleDrawable(activity, iconRes)
        val dark = activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val root = ImageView(activity).apply {
            setImageDrawable(drawable)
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

    private fun loadModuleDrawable(activity: Activity, resId: Int): Drawable? {
        val result = runCatching {
            val module = activity.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
            MomentsFilterInstallPolicy.resolveModuleResource(resId, module.resources) { resources, id ->
                resources.getDrawable(id, activity.theme)
            }
        }
        val success = result.isSuccess
        val shouldLog = synchronized(iconLogStates) {
            val logged = iconLogStates.getOrPut(activity) { mutableMapOf() }
            if (logged[resId] == success) false else {
                logged[resId] = success
                true
            }
        }
        if (shouldLog) {
            if (success) MoodLog.i("MOMENTS_FILTER_ICON res=0x${resId.toString(16)} ok=true")
            else MoodLog.e("MOMENTS_FILTER_ICON_FAILED res=0x${resId.toString(16)}", result.exceptionOrNull())
        }
        return result.getOrNull()
    }

    private fun buttonSlotWidth(group: ViewGroup?, fallback: Int): Int {
        val childWidth = group?.children()?.mapNotNull { child ->
            child.width.takeIf { it > 0 } ?: child.layoutParams?.width?.takeIf { it > 0 }
        }?.maxOrNull()
        val groupWidth = group?.width?.takeIf { it > 0 }?.div(BUTTON_COUNT)
            ?: group?.layoutParams?.width?.takeIf { it > 0 }?.div(BUTTON_COUNT)
        return MomentsFilterInstallPolicy.slotSize(childWidth ?: 0, groupWidth, fallback)
    }

    private fun buttonSlotHeight(group: ViewGroup?, fallback: Int): Int {
        val childHeight = group?.children()?.mapNotNull { child ->
            child.height.takeIf { it > 0 } ?: child.layoutParams?.height?.takeIf { it > 0 }
        }?.maxOrNull()
        val groupHeight = group?.height?.takeIf { it > 0 } ?: group?.layoutParams?.height?.takeIf { it > 0 }
        return MomentsFilterInstallPolicy.slotSize(childHeight ?: 0, groupHeight, fallback)
    }

    private fun buttonLayoutParams(
        parent: ViewGroup,
        host: ButtonHost,
        slotWidth: Int,
        slotHeight: Int,
    ): ViewGroup.LayoutParams {
        val endMargin = buttonEndMargin(host, slotWidth)
        return if (parent is RelativeLayout) RelativeLayout.LayoutParams(slotWidth * BUTTON_COUNT, slotHeight).apply {
            addRule(RelativeLayout.ALIGN_PARENT_END, RelativeLayout.TRUE)
            marginEnd = endMargin
        } else FrameLayout.LayoutParams(slotWidth * BUTTON_COUNT, slotHeight, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = endMargin
        }
    }

    private fun buttonEndMargin(host: ButtonHost, slotWidth: Int): Int {
        val slotParent = host.slotGroup?.parent as? View
        return host.reservedWidth.takeIf { it > 0 }
            ?: slotParent?.width?.takeIf { it > 0 }
            ?: slotParent?.layoutParams?.width?.takeIf { it > 0 }
            ?: slotWidth * BUTTON_COUNT
    }

    private fun watchButtonLayout(activity: Activity, host: ButtonHost, overlay: ViewGroup) {
        val group = host.slotGroup ?: return
        val slotParent = group.parent as? View
        val observedViews = listOf<View?>(group, slotParent, host.parent).filterNotNull().distinct()
        var layoutListener: View.OnLayoutChangeListener? = null
        var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        var attachListener: View.OnAttachStateChangeListener? = null
        var removed = false

        fun removeListeners() {
            if (removed) return
            removed = true
            layoutListener?.let { listener -> observedViews.forEach { it.removeOnLayoutChangeListener(listener) } }
            preDrawListener?.let { listener ->
                overlay.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
            }
            attachListener?.let(overlay::removeOnAttachStateChangeListener)
            buttonLayoutLogStates.remove(overlay)
        }

        layoutListener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                view: View,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int,
            ) {
                if (activity.isFinishing || activity.isDestroyed || overlay.parent !== host.parent) {
                    removeListeners()
                    return
                }
                updateButtonLayout(host, overlay)
            }
        }
        layoutListener?.let { listener -> observedViews.forEach { it.addOnLayoutChangeListener(listener) } }

        preDrawListener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (activity.isFinishing || activity.isDestroyed || overlay.parent !== host.parent) {
                    removeListeners()
                    return true
                }
                if (overlay.isAttachedToWindow && overlay.visibility == View.VISIBLE) {
                    updateButtonLayout(host, overlay)
                }
                return true
            }
        }
        preDrawListener?.let { listener ->
            overlay.viewTreeObserver.takeIf { it.isAlive }?.addOnPreDrawListener(listener)
        }

        attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (!activity.isFinishing && !activity.isDestroyed && overlay.parent === host.parent) {
                    updateButtonLayout(host, overlay)
                }
            }

            override fun onViewDetachedFromWindow(view: View) {
                if (activity.isFinishing || activity.isDestroyed || overlay.parent !== host.parent) {
                    removeListeners()
                }
            }
        }
        attachListener?.let(overlay::addOnAttachStateChangeListener)
        updateButtonLayout(host, overlay)
    }

    private fun updateButtonLayout(host: ButtonHost, overlay: ViewGroup) {
        val fallback = (56 * overlay.resources.displayMetrics.density + .5f).toInt()
        val slotWidth = buttonSlotWidth(host.slotGroup, fallback)
        val slotHeight = buttonSlotHeight(host.slotGroup, fallback)
        overlay.children().forEach { child ->
            val params = child.layoutParams ?: return@forEach
            if (params.width != slotWidth || params.height != slotHeight) {
                params.width = slotWidth
                params.height = slotHeight
                child.layoutParams = params
            }
        }
        val params = overlay.layoutParams ?: return
        val endMargin = buttonEndMargin(host, slotWidth)
        val marginChanged = when (params) {
            is RelativeLayout.LayoutParams -> params.marginEnd != endMargin
            is FrameLayout.LayoutParams -> params.rightMargin != endMargin
            else -> false
        }
        val layoutChanged = params.width != slotWidth * BUTTON_COUNT || params.height != slotHeight || marginChanged
        params.width = slotWidth * BUTTON_COUNT
        params.height = slotHeight
        when (params) {
            is RelativeLayout.LayoutParams -> params.marginEnd = endMargin
            is FrameLayout.LayoutParams -> params.rightMargin = endMargin
        }
        if (layoutChanged) overlay.layoutParams = params

        val group = host.slotGroup
        val overlayHeight = overlay.height.takeIf { it > 0 } ?: params.height.takeIf { it > 0 } ?: 0
        val groupPosition = groupPositionInHost(host)
        if (
            host.parent.height <= 0 || overlayHeight <= 0 || group == null || group.visibility != View.VISIBLE ||
            !group.isShown || group.width <= 0 || group.height <= 0 || groupPosition == null
        ) {
            if (overlay.translationY != 0f) overlay.translationY = 0f
            buttonLayoutLogStates.remove(overlay)
            return
        }

        val targetTop = momentsButtonTopForGroup(
            hostHeight = host.parent.height,
            groupTop = groupPosition.top,
            groupHeight = group.height,
            overlayHeight = overlayHeight,
            groupTranslationY = groupPosition.translationY,
        )
        if (overlay.y != targetTop.toFloat()) overlay.y = targetTop.toFloat()
        logButtonLayout(host, overlay, groupPosition, targetTop, overlayHeight)
    }

    private fun groupPositionInHost(host: ButtonHost): GroupPosition? {
        val group = host.slotGroup ?: return null
        val container = host.parent
        var current: View = group
        var top = 0
        var translationY = 0f
        while (current !== container) {
            val parent = current.parent as? View ?: return null
            top += current.top - parent.scrollY
            translationY += current.translationY
            current = parent
        }
        if (group.isAttachedToWindow && container.isAttachedToWindow) {
            val groupLocation = IntArray(2)
            val containerLocation = IntArray(2)
            group.getLocationInWindow(groupLocation)
            container.getLocationInWindow(containerLocation)
            val visualTop = groupLocation[1] - containerLocation[1]
            translationY += visualTop - (top + translationY)
        }
        return GroupPosition(top, translationY)
    }

    private fun logButtonLayout(
        host: ButtonHost,
        overlay: View,
        groupPosition: GroupPosition,
        overlayTop: Int,
        overlayHeight: Int,
    ) {
        val groupHeight = host.slotGroup?.height ?: 0
        val groupTranslation = groupPosition.translationY.toString()
        val signature = listOf(
            host.parent.height,
            host.parent.width,
            groupPosition.top,
            groupHeight,
            groupTranslation,
            overlayTop,
            overlayHeight,
        ).joinToString()
        if (buttonLayoutLogStates[overlay] == signature) return
        buttonLayoutLogStates[overlay] = signature
        MoodLog.i(
            "MOMENTS_FILTER_BUTTONS_LAYOUT hostH=${host.parent.height} hostW=${host.parent.width} " +
                "groupTop=${groupPosition.top} groupH=$groupHeight groupTransY=$groupTranslation " +
                "overlayTop=$overlayTop overlayH=$overlayHeight",
        )
    }

    private fun logButtonsPending(state: EnsureState, hasParent: Boolean, groupWidth: Int, hasOverlay: Boolean) {
        val signature = "$hasParent:$groupWidth:$hasOverlay"
        if (state.lastButtonPendingSignature == signature) return
        state.lastButtonPendingSignature = signature
        MoodLog.i("MOMENTS_FILTER_BUTTONS_PENDING attempt=" + state.attempts +
            " hasParent=" + hasParent + " groupW=" + groupWidth + " hasOverlay=" + hasOverlay)
    }

    private fun openFilter(activity: Activity) {
        refreshContactLabels { contactLabels ->
            if (!activity.isFinishing && !activity.isDestroyed) showFilterPanel(activity, contactLabels)
        }
    }

    private fun showFilterPanel(activity: Activity, contactLabels: MomentsContactLabelSnapshot) {
        val list = findTimelineList(activity.window?.decorView)
        if (list != null && isRecyclerLike(list)) installRecyclerAdapter(activity, list)
        val recyclerBinding = list?.takeIf(::isRecyclerLike)?.let(::bindingForRecycler)
        val recyclerSnapshot = recyclerBinding?.snapshot()
        val loadedAuthors = filterAuthors(list)
        val loadedUnresolved = if (list is ListView) adapters[list]?.unresolvedCount ?: 0
            else recyclerSnapshot?.unresolvedCount ?: 0
        val criteria = MomentsFilterState.criteria(activity)
        val loadedPosts = (if (list is ListView) adapters[list]?.loadedPosts.orEmpty()
            else recyclerSnapshot?.loadedPosts.orEmpty()).map(MomentsFeedItem::toSavedMoment)
        val indexFresh = MomentsDbIndexCache.isFresh()
        val databaseIndex = MomentsDbIndexCache.current().takeIf { indexFresh }
        val authors = databaseIndex?.authors ?: loadedAuthors
        val unresolved = databaseIndex?.unresolvedCount ?: loadedUnresolved
        // The panel needs authors and aggregate counts; never materialize 36k SavedMoment objects here.
        val panelPosts = if (databaseIndex == null) loadedPosts else emptyList()
        val panel = MomentsFilterPanel.showAuthorFilter(
            activity, authors, unresolved, panelPosts, criteria, contactLabels, databaseIndex, !indexFresh,
        ) { next ->
            val labelsChanged = criteria.labels != next.labels
            MomentsFilterState.saveCriteria(activity, next)
            val queryRefreshRequested = refreshTimelineQuery(activity)
            adapters.values.toList().forEach(MomentsFilterAdapter::refresh)
            refreshRecyclerBindings()
            updateButtonState(activity, buttons[activity])
            MoodLog.i("MOMENTS_FILTER_APPLY selected=${next.authors.size} interceptedOnly=${next.interceptedOnly} dateFrom=${next.dateFrom} dateTo=${next.dateTo} types=${next.types.map { it.name }.sorted()} tags=${next.tags.sorted()} labels=${next.labels.sorted()} search=${next.query.isNotBlank()}")
            if (labelsChanged) {
                val wxids = MomentsContactLabelResolver.wxidsForLabels(contactLabels, next.labels)
                MoodLog.i("MOMENTS_LABEL_FILTER_APPLY selected=${next.labels.size} wxids=${wxids.size} refresh=$queryRefreshRequested")
            }
        }
        panels[activity] = WeakReference(panel)
        MoodLog.i("MOMENTS_FILTER_OPEN authors=${authors.size} unresolved=$unresolved selected=${criteria.authors.size} interceptedOnly=${criteria.interceptedOnly} dateFrom=${criteria.dateFrom} dateTo=${criteria.dateTo} types=${criteria.types.map { it.name }.sorted()} tags=${criteria.tags.sorted()} labels=${criteria.labels.sorted()}")
        if (!indexFresh) {
            MomentsDbIndexCache.loadAsync { loadedIndex ->
                main.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (loadedIndex == null) {
                        panel.markDbIndexFailed()
                    }
                }
            }
        }
    }

    private fun refreshTimelineQuery(activity: Activity): Boolean {
        val timeline = findTimelineList(activity.window?.decorView) ?: return false
        val adapter = timeline.takeIf(::isRecyclerLike)?.let(::recyclerAdapter) ?: return false
        return MomentsMvvmListRefresh.refresh(adapter, timeline, scrollToTop = false)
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
        val contactLabels = MomentsContactLabelCache.snapshot()
        val timeline = findTimelineList(activity.window?.decorView)
        if (timeline != null && isRecyclerLike(timeline)) installRecyclerAdapter(activity, timeline)
        val feedItems = when (timeline) {
            is ListView -> adapters[timeline]?.loadedPosts.orEmpty()
            else -> timeline?.takeIf(::isRecyclerLike)?.let(::bindingForRecycler)?.snapshot()?.loadedPosts.orEmpty()
        }
        val loaded = feedItems.map(MomentsFeedItem::toSavedMoment)
        val currentIndex = MomentsDbIndexCache.current().takeIf { MomentsDbIndexCache.isFresh() }
        if (criteria.query.isNotBlank()) {
            val initial = MomentsExportMomentCollection.mergeAndFilter(
                emptyList(), loaded, criteria, contactLabels,
            )
            val panel = MomentsExportPanel.show(activity, initial, "正在对朋友圈数据库执行关键词直查…")
            Thread {
                runCatching {
                    val labels = if (criteria.labels.isNotEmpty() && !contactLabels.loaded) {
                        ReplyDatabaseHistory.momentsContactLabels()?.also(MomentsContactLabelCache::update)
                            ?: contactLabels
                    } else contactLabels
                    val contactWxids = ReplyDatabaseHistory.loadMomentsContactWxidsMatching(criteria.query)
                    val fullDbMatches = MomentsDatabaseHistory.loadFullDbFilterMatches(criteria, labels, contactWxids)
                    MomentsExportMomentCollection.mergeAndFilter(fullDbMatches, loaded, criteria, labels)
                }.onSuccess { all ->
                    main.post {
                        if (activity.isFinishing || activity.isDestroyed || !panel.isShowing) return@post
                        panel.updateMoments(all, "关键词直查全库并精确复核：${all.size} 条匹配")
                        MoodLog.i("MOMENTS_EXPORT_FULL_SEARCH_LOADED queryLength=${criteria.query.length} shown=${all.size}")
                    }
                }.onFailure { error ->
                    MoodLog.e("MOMENTS_EXPORT_FULL_SEARCH_FAILED", error)
                    main.post {
                        if (!activity.isFinishing && !activity.isDestroyed && panel.isShowing) {
                            panel.updateMoments(initial, "全库关键词搜索失败，当前仅显示已载入候选")
                        }
                    }
                }
            }.apply {
                name = "yanwai-moments-export-search"
                isDaemon = true
                start()
            }
            return
        }
        if (currentIndex != null && loaded.isNotEmpty()) {
            val panel = MomentsExportPanel.show(activity, loaded, "正在准备全库候选…")
            MomentsDbIndexCache.execute {
                val all = MomentsExportMomentCollection.mergeAndFilter(
                    currentIndex.toSavedMoments(), loaded, criteria, contactLabels,
                )
                main.post {
                    if (activity.isFinishing || activity.isDestroyed || !panel.isShowing) return@post
                    panel.updateMoments(all, exportIndexNote(currentIndex))
                    MoodLog.i(
                        "MOMENTS_EXPORT_OPEN source=index count=${all.size} indexCount=${currentIndex.posts.size} " +
                            "selectedAuthors=${criteria.authors.size} interceptedOnly=${criteria.interceptedOnly} " +
                            "dateFrom=${criteria.dateFrom} dateTo=${criteria.dateTo} " +
                            "types=${criteria.types.map { it.name }.sorted()} tags=${criteria.tags.sorted()}",
                    )
                }
            }
            return
        }

        val initial = MomentsExportMomentCollection.mergeAndFilter(emptyList(), loaded, criteria, contactLabels)
        val panel = MomentsExportPanel.show(activity, initial, "正在载入全库…")
        MoodLog.i(
            "MOMENTS_EXPORT_OPEN source=loaded count=${initial.size} selectedAuthors=${criteria.authors.size} " +
                "interceptedOnly=${criteria.interceptedOnly} dateFrom=${criteria.dateFrom} dateTo=${criteria.dateTo} " +
                "types=${criteria.types.map { it.name }.sorted()} tags=${criteria.tags.sorted()}",
        )
        MomentsDbIndexCache.loadAsync { loadedIndex ->
            if (loadedIndex == null) {
                main.post {
                    if (!activity.isFinishing && !activity.isDestroyed && panel.isShowing) {
                        panel.updateMoments(initial, "全库索引读取失败，当前仅显示已加载内容")
                        MoodLog.w("MOMENTS_EXPORT_INDEX_FAILED keepLoaded=${initial.size}")
                    }
                }
                return@loadAsync
            }
            val all = MomentsExportMomentCollection.mergeAndFilter(
                loadedIndex.toSavedMoments(), loaded, criteria, contactLabels,
            )
            main.post {
                if (activity.isFinishing || activity.isDestroyed || !panel.isShowing) return@post
                panel.updateMoments(all, exportIndexNote(loadedIndex))
                MoodLog.i(
                    "MOMENTS_EXPORT_INDEX_LOADED count=${loadedIndex.posts.size} truncated=${loadedIndex.truncated} " +
                        "shown=${all.size}",
                )
            }
        }
    }

    private fun exportIndexNote(index: MomentsDbIndex): String = if (index.truncated) {
        "导出候选：索引 ${index.posts.size} / 全库 ${index.totalRowCount} 条，加当前时间线已载入项（索引已截断）"
    } else {
        "导出候选：全库 ${index.totalRowCount} 条，加当前时间线已载入项"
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
        state.filter.setActive(criteria.isActive, filterDescription)
        state.archive.setActive(false, description = "保存朋友圈")
    }

    private fun clearFilter(activity: Activity): Boolean {
        MomentsFilterState.saveCriteria(activity, MomentsFilterCriteria())
        val queryRefreshRequested = refreshTimelineQuery(activity)
        adapters.values.toList().forEach(MomentsFilterAdapter::refresh)
        refreshRecyclerBindings()
        updateButtonState(activity, buttons[activity])
        MoodLog.i("MOMENTS_FILTER_APPLY cleared=true refresh=$queryRefreshRequested")
        Toast.makeText(activity, "已清空筛选", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun filterAuthors(list: View?): List<MomentsAuthor> {
        val authors = when (list) {
            is ListView -> adapters[list]?.authors.orEmpty()
            else -> list?.takeIf(::isRecyclerLike)?.let(::bindingForRecycler)?.snapshot()?.authors.orEmpty()
        }
        return MomentsFilterLogic.filterAuthors(authors, "")
    }

    private fun findTimelineList(root: View?, attempt: Int? = null, state: EnsureState? = null): View? {
        if (root == null) return null
        var fallback: ListView? = null
        var preferredList: ListView? = null
        val recyclers = ArrayList<View>()
        val lists = ArrayList<ListView>()
        fun visit(view: View) {
            if (isRecyclerLike(view)) {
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
            val adapter = recyclerAdapter(candidate)
            val count = adapter?.let { bindingFor(it)?.sourceCount?.takeIf { raw -> raw >= 0 } ?: invokeIntMethod(it, "getItemCount") } ?: 0
            MomentsTimelineCandidate(adapter != null, count)
        }
        val recyclerIndex = MomentsTimelineSelection.choose(candidates, hasLegacyList = false)
        val chosen = recyclerIndex?.let(recyclers::getOrNull) ?: preferredList ?: fallback
        if (attempt != null && state != null) {
            val recyclerStatus = recyclers.joinToString(";") { timelineDescriptor(it) }
            val listStatus = lists.joinToString(";") { timelineDescriptor(it) }
            val chosenStatus = chosen?.let(::timelineDescriptor) ?: "none"
            val adapterNull = if (chosen != null && isRecyclerLike(chosen)) recyclerAdapter(chosen) == null
                else (chosen as? ListView)?.adapter == null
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
        val adapter = if (isRecyclerLike(view)) recyclerAdapter(view) else (view as? ListView)?.adapter
        val count = when {
            adapter == null -> 0
            isRecyclerLike(view) -> bindingFor(adapter)?.sourceCount?.takeIf { it >= 0 } ?: invokeIntMethod(adapter, "getItemCount") ?: -1
            else -> (adapter as? android.widget.ListAdapter)?.count ?: -1
        }
        return "${view.javaClass.simpleName}/id=${resource.ifBlank { "-" }}/count=$count/adapter=${adapter?.javaClass?.name ?: "null"}"
    }

    private fun isRecyclerLike(view: View): Boolean {
        var type: Class<*>? = view.javaClass
        while (type != null && View::class.java.isAssignableFrom(type)) {
            if (type.name == RECYCLER_VIEW_NAME || type.simpleName.endsWith("RecyclerView")) return true
            type = type.superclass
        }
        return false
    }

    private fun bindingForRecycler(recycler: View): FilterBinding? = recyclerAdapter(recycler)?.let(::bindingFor)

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
