package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ListView
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.analysis.SignalAnalyzer
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.AnalysisMedia
import dev.jev.wechatmood.core.ManualAnalysis
import dev.jev.wechatmood.core.HookHealth
import dev.jev.wechatmood.memory.VisibleChatCapture
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHistory
import dev.jev.wechatmood.search.SearchHit
import dev.jev.wechatmood.reply.ReplyHistoryAnchor
import dev.jev.wechatmood.reply.ReplyImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.luckypray.dexkit.DexKitBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** Automatic analysis uses loaded rows. Manual replies capture live identity here, then read history separately. */
object MessageSniffer {
    private val main = Handler(Looper.getMainLooper())
    private data class BoundMessage(val talker: String, val input: AnalysisInput?,
        val adapter: WeakReference<Any>? = null, val position: Int = -1, val metadata: MessageMetadata? = null)
    internal data class AntiRecallBinding(val row: View, val talker: String, val serverId: Long, val isSelf: Boolean)
    private val bindings = Collections.synchronizedMap(WeakHashMap<View, BoundMessage>())
    private var active = WeakReference<Activity>(null)
    private var installed = false
    @Volatile private var adapterStatus = "正在连接新版聊天列表"
    private var lastReport = ""
    @Volatile private var visibleKeys = emptySet<String>()
    private var ui: HostUi? = null
    private var displayedTalker: String? = null
    private val scanGate = VisibleScanGate()
    private val bindingRevision = AtomicLong()
    private var layoutRevision = 0L
    private data class NodeLayout(val identity: Int, val left: Int, val top: Int, val right: Int, val bottom: Int,
        val scrollX: Int, val scrollY: Int, val shown: Boolean)
    private var nodeLayouts = emptyList<NodeLayout>()
    private var topologyDirty = true
    private var cachedRoot = WeakReference<View>(null)
    private var cachedNodes = emptyList<WeakReference<View>>()
    private var cachedLists = emptyList<WeakReference<ListView>>()
    private var cachedRows = emptyList<WeakReference<View>>()
    private var cachedBindingRevision = -1L
    private var cachedFooter = WeakReference<View>(null)
    private var lastTreeValidation = 0L
    private var observedTree: ViewTreeObserver? = null
    private var lastInputKeys = emptyList<String>()
    private var needsContextRetry = false
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { treeChanged() }
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener { treeChanged() }

    private fun treeChanged() { topologyDirty = true }

    private fun clearScanCache() {
        observedTree?.takeIf { it.isAlive }?.let {
            it.removeOnGlobalLayoutListener(layoutListener)
            it.removeOnScrollChangedListener(scrollListener)
        }
        observedTree = null
        cachedRoot.clear()
        cachedFooter.clear()
        cachedNodes = emptyList()
        cachedLists = emptyList()
        cachedRows = emptyList()
        cachedBindingRevision = -1L
        lastInputKeys = emptyList()
        needsContextRetry = false
        nodeLayouts = emptyList()
        topologyDirty = true
        scanGate.invalidate()
    }
    private data class PendingCard(val observer: ViewTreeObserver, val listener: ViewTreeObserver.OnPreDrawListener)
    private val pendingCards = mutableMapOf<View, PendingCard>()
    private val tick = object : Runnable {
        override fun run() {
            val activity = active.get() ?: return
            if (activity.isFinishing || activity.isDestroyed) return
            runCatching { scan(activity) }.onFailure {
                visibleKeys = emptySet()
                SignalAnalyzer.cancelAll()
                clearPendingCards()
                BubbleDecorator.clearAll()
                scanGate.invalidate()
                report("读取当前页面失败：${it.javaClass.simpleName}")
                ui?.showStatus("言外 · 页面读取失败，点击查看", emptyList())
            }
            main.postDelayed(this, 700)
        }
    }

    fun install(context: Context) {
        if (installed) return
        val loader = context.classLoader
        val paths = listOf(context.applicationInfo.sourceDir) + context.applicationInfo.splitSourceDirs.orEmpty()
        fun reportNativeLayout(key: String, ids: MomentsNativeMenuIds) {
            val values = listOf(ids.root, ids.likeCell, ids.likeIcon, ids.likeLabel,
                ids.commentCell, ids.commentIcon, ids.commentLabel, ids.divider)
            val ok = values.all { it != View.NO_ID && it != 0 } && values.distinct().size == values.size
            HookHealth.record(
                key,
                ok,
                if (ok) "静态 ID 已核对：${ids.name}" else "静态 ID 核对失败：${ids.name}",
                "${ids.name} root=${ids.root.toString(16)} like=${ids.likeLabel.toString(16)} " +
                    "comment=${ids.commentLabel.toString(16)} divider=${ids.divider.toString(16)}",
            )
        }
        reportNativeLayout(HookHealth.KEY_MOMENTS_TIMELINE_IDS, MomentsNativeMenuLayouts.timeline)
        reportNativeLayout(HookHealth.KEY_MOMENTS_DETAIL_IDS, MomentsNativeMenuLayouts.detail)
        runCatching { MomentsDatabaseHistory.install(loader) }
            .onFailure { MoodLog.e("WEKIT_MOMENTS_INSTALL_FAILED", it) }
        runCatching { MomentsFilterHook.install(context) }
            .onFailure { MoodLog.e("MOMENTS_FILTER_INSTALL_FAILED", it) }
        runCatching { ChatAntiRecall.install(context) }
            .onFailure { MoodLog.e("CHAT_ANTI_RECALL_PREFS_FAILED", it) }
        Thread({
            runCatching {
                System.loadLibrary("dexkit")
                val menuPoints = mutableListOf<MessageMenu.HookPoints>()
                val momentsPoints = mutableListOf<MomentsMenu.HookPoint>()
                val settingsPoints = mutableListOf<HostSettingsEntry.Points>()
                val refreshMethods = mutableListOf<Method>()
                val methods = paths.flatMap { path ->
                    DexKitBridge.create(path).use { bridge ->
                        NativeVoiceBridge.install(bridge, loader)
                        ChatAntiRecall.install(context, bridge, loader)
                        ChatInputGlassHooks.install(bridge, loader)
                        HostSettingsEntry.locate(bridge, loader)?.let(settingsPoints::add)
                        menuPoints += MessageMenu.locate(bridge, loader)
                        momentsPoints += MomentsMenu.locate(bridge, loader)
                        MomentsMvvmListRefresh.locate(bridge, loader)?.let(refreshMethods::add)
                        runCatching {
                            bridge.findMethod {
                                matcher { usingStrings("MicroMsg.MvvmChattingItem", "[onBindView]") }
                            }.mapNotNull { data ->
                                runCatching { data.getMethodInstance(loader) }.getOrNull()
                            }
                        }.onFailure { MoodLog.e("CHAT_BIND_LOCATE_FAILED 新版聊天绑定定位失败", it) }
                            .getOrDefault(emptyList())
                    }
                }.filter { it.parameterCount >= 3 && it.parameterTypes[2] == Int::class.javaPrimitiveType }
                    .distinct()
                MessageMenu.install(menuPoints)
                MomentsMenu.install(momentsPoints)
                HostSettingsEntry.install(settingsPoints)
                MomentsMvvmListRefresh.install(refreshMethods)
                MomentsFilterHook.refreshActiveLabelQueries()
                check(methods.isNotEmpty()) { "未找到新版聊天绑定点" }
                for (method in methods) {
                    val adapterFields = fields(method.declaringClass).filter { field ->
                        field.type.methods.any { it.name == "getItem" &&
                            it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType)) }
                    }
                    if (ModulePrefs.exploreMode) {
                        MoodLog.d("聊天绑定适配：${method.declaringClass.name}.${method.name}，数据字段 ${adapterFields.size} 个")
                    }
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val holder = param.args.firstOrNull() ?: return
                            runCatching {
                                val row = fields(holder.javaClass).firstOrNull { it.type == View::class.java }?.get(holder) as? View
                                if (row != null) {
                                    cancelPendingCard(row); BubbleDecorator.prepareForBind(row); ChatAntiRecall.onRowRecycled(row); bindings.remove(row)
                                    bindingRevision.incrementAndGet()
                                }
                            }
                        }
                        override fun afterHookedMethod(param: MethodHookParam) {
                            NativeVoiceBridge.observeBinding(param.thisObject)
                            val holder = param.args.firstOrNull() ?: return
                            val row = runCatching {
                                fields(holder.javaClass).firstOrNull { it.type == View::class.java }?.get(holder) as? View
                            }.getOrNull() ?: return
                            // Clear first, even on a non-text rebind or a host reflection failure.
                            ChatAntiRecall.onRowRecycled(row)
                            bindings.remove(row)
                            bindingRevision.incrementAndGet()
                            runCatching {
                                val position = param.args[2] as Int
                                val message = adapterFields.firstNotNullOfOrNull { field ->
                                    val adapter = field.get(param.thisObject) ?: return@firstNotNullOfOrNull null
                                    runCatching {
                                        val getItem = adapter.javaClass.getMethod("getItem", Int::class.javaPrimitiveType)
                                        val current = MessageMetadata.read(getItem.invoke(adapter, position))
                                            ?: return@runCatching null
                                        BoundMessage(current.talker, collectAnalysisContext(current, position, { index ->
                                            MessageMetadata.read(getItem.invoke(adapter, index))
                                        }, adapterItemCount(adapter)), WeakReference(adapter), position, current)
                                    }.getOrNull()
                                }
                                if (message != null) {
                                    bindings[row] = message
                                    message.metadata?.let { ChatAntiRecall.onRowBound(row, it.talker, it.serverId, it.isSend == 1) }
                                    restoreBoundCard(row)
                                } else {
                                    BubbleDecorator.clear(row)
                                    if (ModulePrefs.exploreMode) MoodLog.w("消息对象未识别：${param.thisObject.javaClass.name}")
                                }
                            }.onFailure { BubbleDecorator.clear(row); MoodLog.w("消息类型读取失败：${it.javaClass.simpleName}") }
                        }
                    })
                }
                adapterStatus = "新版聊天监听已连接"
                HookHealth.record(
                    HookHealth.KEY_MESSAGE_BIND,
                    true,
                    "LOCATE_MATCH；hook 已安装 methods=${methods.size}",
                    methods.joinToString("\n") { it.toGenericString() }.ifBlank { "xl5.g.h / MvvmChattingItem.onBindView" },
                )
                MoodLog.i("新版消息绑定点已连接：${methods.size} 个")
                main.post { active.get()?.let { refreshVisibleAdapters(it) } }
            }.onFailure {
                adapterStatus = "新版聊天未适配（${it.javaClass.simpleName}），可重新进入聊天后查看"
                HookHealth.record(
                    HookHealth.KEY_MESSAGE_BIND,
                    false,
                    "未命中或 hook 安装失败：${it.javaClass.simpleName}",
                    "xl5.g.h / MvvmChattingItem.onBindView",
                )
                MoodLog.e("CHAT_BIND_FAILED 新版聊天连接失败", it)
            }
        }, "yanwai-chat-hook").start()
        // A failed context lookup or Thread.start must remain retryable by HookEntry.
        installed = true
    }

    private val fieldCache = java.util.concurrent.ConcurrentHashMap<Class<*>, List<Field>>()

    private fun cancelPendingCard(row: View) {
        pendingCards.remove(row)?.let {
            if (it.observer.isAlive) it.observer.removeOnPreDrawListener(it.listener)
            // Attachment can merge a detached row's observer into its window's observer.
            if (row.viewTreeObserver.isAlive) row.viewTreeObserver.removeOnPreDrawListener(it.listener)
        }
    }

    private fun clearPendingCards() {
        pendingCards.keys.toList().forEach(::cancelPendingCard)
        displayedTalker = null
    }

    /** Restore during binding/attachment, before a short row can be painted by the host. */
    fun restoreBoundCard(row: View) {
        runCatching { restoreCard(row) }.onFailure {
            cancelPendingCard(row)
            BubbleDecorator.clear(row)
            MoodLog.w("气泡恢复失败：${it.javaClass.simpleName}")
        }
    }

    fun hasBoundMessage(row: View) = bindings.containsKey(row)

    internal fun antiRecallBindings(): List<AntiRecallBinding> = synchronized(bindings) {
        bindings.mapNotNull { (row, bound) ->
            bound.metadata?.let { AntiRecallBinding(row, it.talker, it.serverId, it.isSend == 1) }
        }
    }

    private fun restoreCard(row: View) {
        val bound = bindings[row] ?: return
        cancelPendingCard(row)
        fun input() = bound.input?.takeIf {
            active.get() != null && it.talker == displayedTalker
        }?.let(ModulePrefs::analysisInput)?.takeIf(ModulePrefs::shouldDisplay)
        val message = input()
        if (BubbleDecorator.show(row, message) || message == null) return
        val observer = row.viewTreeObserver
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                cancelPendingCard(row)
                if (bindings[row] !== bound) return true
                val current = input() ?: return true
                // A newly created row has no width until layout; relayout once before drawing.
                return !runCatching { BubbleDecorator.show(row, current) }.getOrDefault(false)
            }
        }
        pendingCards[row] = PendingCard(observer, listener)
        observer.addOnPreDrawListener(listener)
        // Detached prefetched rows may never draw. Retain at most a small recycler-sized set.
        pendingCards.keys.filter { !it.isAttachedToWindow }.drop(32).toList().forEach(::cancelPendingCard)
    }
    private fun fields(type: Class<*>): List<Field> = fieldCache.getOrPut(type) {
        generateSequence(type) { it.superclass }.takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }.toList()
    }

    fun resume(activity: Activity) {
        clearScanCache()
        ReplyDatabaseHistory.resetAccountScope()
        main.removeCallbacks(tick)
        SignalAnalyzer.cancelAll()
        SignalAnalyzer.refreshAmbient()
        clearPendingCards()
        BubbleDecorator.clearAll()
        ui?.dispose()
        ui = null
        visibleKeys = emptySet()
        active = WeakReference(activity)
        observedTree = activity.window.decorView.viewTreeObserver.also {
            it.addOnGlobalLayoutListener(layoutListener)
            it.addOnScrollChangedListener(scrollListener)
        }
        main.post(tick)
    }

    fun pause(activity: Activity) {
        if (active.get() !== activity) return
        ChatPreviewBackdrop.onActivityPaused(activity)
        clearScanCache()
        ReplyDatabaseHistory.resetAccountScope()
        main.removeCallbacks(tick)
        SignalAnalyzer.cancelAll()
        clearPendingCards()
        BubbleDecorator.clearAll()
        ui?.dispose()
        ui = null
        visibleKeys = emptySet()
        active.clear()
        NativeVoiceBridge.clearActiveChat()
    }

    fun refresh() {
        scanGate.invalidate()
        topologyDirty = true
        main.removeCallbacks(tick)
        if (active.get() != null) main.post(tick)
    }

    /** Resolve the pressed bubble back to its live row; never infer a message from screen text. */
    private fun rowForView(view: View): Pair<View, BoundMessage>? {
        val activity = active.get() ?: return null
        if (!isVisible(view)) return null
        val scope = chatNodes(activity.window.decorView)
        if (view !in scope) return null
        val current = records(scope)
        val talker = conversation(activity, scope, current) ?: return null
        val ancestors = generateSequence(view) { it.parent as? View }.toSet()
        return current.filter { (row, bound) -> row in ancestors && bound.talker == talker }
            .distinctBy { it.second.metadata }.singleOrNull()
    }

    fun inputForView(view: View): AnalysisInput? = rowForView(view)?.second?.input?.let(ModulePrefs::analysisInput)

    fun analyzeMessage(view: View, expected: AnalysisInput, force: Boolean = false): Boolean {
        val (row, bound) = rowForView(view) ?: return false
        val input = bound.input?.let(ModulePrefs::analysisInput) ?: return false
        if (!ManualAnalysis.sameTarget(input, expected, ReplyDatabaseHistory.pendingAccountScope())) return false
        if (AnalysisMedia.blocked(input, ModulePrefs.analysisImageEnabled, ModulePrefs.analysisEmojiEnabled)) {
            Toast.makeText(view.context, AnalysisMedia.disabledMessage(input), Toast.LENGTH_SHORT).show()
            return true
        }
        if (!ModulePrefs.selectMessage(input)) return false
        input.imageKey?.let { BubbleDecorator.mediaBubble(row, it, view) }
        if (force) {
            BubbleDecorator.refreshBackdrop(input.key)
            SignalAnalyzer.reanalyze(ModulePrefs.analysisInput(input))
        }
        refresh()
        return true
    }

    fun closeCard(view: View, expected: AnalysisInput): Boolean {
        val input = inputForView(view) ?: return false
        if (!ManualAnalysis.sameTarget(input, expected, ReplyDatabaseHistory.pendingAccountScope())) return false
        val row = BubbleDecorator.cardRow(view, input.key) ?: BubbleDecorator.cardRow(view, expected.key) ?: return false
        if (!ModulePrefs.hideMessage(input)) return false
        cancelPendingCard(row)
        BubbleDecorator.clear(row)
        SignalAnalyzer.cancelMessage(input.key)
        refresh()
        return true
    }

    fun replyTargetForView(view: View): MessageMetadata? =
        rowForView(view)?.second?.metadata?.takeIf { it.isReplyTarget(ModulePrefs.analysisLocationEnabled) }

    fun suggestReply(view: View, expected: MessageMetadata): Boolean {
        val (row, bound) = rowForView(view) ?: return false
        val target = bound.metadata ?: return false
        if (target != expected || !target.isReplyTarget(ModulePrefs.analysisLocationEnabled)) return false
        val focusAnchor = ReplyHistoryAnchor.from(target)
        val key = target.imageKey ?: return ui?.suggestReply(target.messageId, focusAnchor) == true
        return ui?.suggestReply(target.messageId, focusAnchor) {
            val bubble = BubbleDecorator.mediaBubble(row, key, view) ?: error("尚未找到这条消息的图片气泡")
            ReplyImage(target.messageId, target.speaker(), target.createdAt, MediaImage.capture(bubble))
        } == true
    }

    fun suggestMomentsReply(context: dev.jev.wechatmood.reply.ReplyContext,
        identity: dev.jev.wechatmood.reply.ReplyIdentitySetting, historyLimit: Int): Boolean {
        val activity = active.get() ?: return false
        val host = ui ?: HostUi(activity).also { ui = it }
        return host.suggestMomentsReply(context, identity, historyLimit)
    }

    /** Read pixels only on an explicit visual analysis and only after a cache miss. */
    internal suspend fun analysisImage(input: AnalysisInput): String? = AnalysisMedia.capture(input,
        { ModulePrefs.analysisImageEnabled }, { ModulePrefs.analysisEmojiEnabled }) {
        withContext(Dispatchers.Main.immediate) { captureAnalysisImage(input) }
    }

    private suspend fun captureAnalysisImage(input: AnalysisInput): String? {
        if (!AnalysisMedia.visualEnabled(input, ModulePrefs.analysisImageEnabled, ModulePrefs.analysisEmojiEnabled)) return null
        val activity = active.get() ?: throw CancellationException("聊天已关闭")
        val scope = chatNodes(activity.window.decorView)
        val rows = records(scope)
        if (conversation(activity, scope, rows) != input.talker || !ModulePrefs.shouldDisplay(input))
            throw CancellationException("分析目标已改变")
        val row = rows.firstOrNull { (_, bound) ->
            bound.talker == input.talker && bound.metadata?.imageKey == input.imageKey &&
                bound.metadata?.messageId == input.messageId
        }?.first ?: throw CancellationException("图片已离开页面")
        val bubble = BubbleDecorator.mediaBubble(row, requireNotNull(input.imageKey)) ?: error("尚未找到这条消息的图片气泡")
        return MediaImage.capture(bubble)
    }

    fun currentReplyTalker(): String? {
        val activity = active.get() ?: return null
        val scope = chatNodes(activity.window.decorView)
        return if (scope.isEmpty()) null else conversation(activity, scope, records(scope))
    }

    /** Delayed screenshot work must still belong to the live chat Activity and current talker. */
    internal fun isCurrentChat(activity: Activity, talker: String): Boolean {
        if (active.get() !== activity || activity.isFinishing || activity.isDestroyed) return false
        val scope = chatNodes(activity.window.decorView)
        return scope.isNotEmpty() && conversation(activity, scope, records(scope)) == talker
    }

    fun replyContext(requireBottom: Boolean = true, targetImage: ReplyImage? = null): ReplyContext =
        replyPage(requireBottom, targetImage).context

    /** Best-effort jump within the current WeChat adapter; scan incrementally to keep its UI responsive. */
    internal fun jumpToSearchHit(hit: SearchHit, onResult: (Boolean) -> Unit) {
        val activity = active.get() ?: run { onResult(false); return }
        val rows = runCatching { loadedRows() }.getOrNull()
            ?.takeIf { it.talker == hit.scope.talker && currentReplyTalker() == hit.scope.talker }
            ?: run { onResult(false); return }
        var index = rows.count - 1
        var scanned = 0
        val work = object : Runnable {
            override fun run() {
                if (active.get() !== activity || currentReplyTalker() != hit.scope.talker) { onResult(false); return }
                val deadline = android.os.SystemClock.uptimeMillis() + 8
                var count = 0
                while (index >= 0 && scanned < 50_000 && count < 400 && android.os.SystemClock.uptimeMillis() < deadline) {
                    val position = index--
                    scanned++; count++
                    val row = rows.read(position) ?: continue
                    if (row.talker != hit.scope.talker || row.messageId != hit.message.id || row.createdAt != hit.message.time) continue
                    if (!hit.anchor.matches(row)) { onResult(false); return }
                    val scrolled = runCatching {
                        when (val view = rows.scrollingView) {
                            is ListView -> { view.setSelection(position); true }
                            else -> {
                                val manager = view.javaClass.getMethod("getLayoutManager").invoke(view) ?: return@runCatching false
                                manager.javaClass.methods.firstOrNull { it.name == "scrollToPosition" &&
                                    it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType }
                                    ?.let { it.invoke(manager, position); true } ?: false
                            }
                        }
                    }.getOrDefault(false)
                    onResult(scrolled)
                    return
                }
                if (index >= 0 && scanned < 50_000) rows.scrollingView.postDelayed(this, 16)
                else onResult(false)
            }
        }
        rows.scrollingView.post(work)
    }

    internal data class ReplyPage(val context: ReplyContext, val records: List<MessageMetadata>)

    private data class LoadedRows(val talker: String, val count: Int, val scrollingView: View,
        val read: (Int) -> MessageMetadata?)

    private fun isRecycler(view: View) = generateSequence(view.javaClass as Class<*>) { it.superclass }
        .any { it.name.endsWith(".RecyclerView") }

    private fun loadedRows(): LoadedRows {
        val activity = active.get() ?: error("请先打开聊天")
        val scope = chatNodes(activity.window.decorView)
        val rows = records(scope)
        val talker = conversation(activity, scope, rows) ?: error("暂未识别当前聊天，请重新进入后重试")
        val list = scope.filterIsInstance<ListView>().firstOrNull { view ->
            (0 until view.childCount).any { MessageMetadata.read(runCatching { view.getItemAtPosition(view.firstVisiblePosition + it) }.getOrNull())?.talker == talker }
        }
        if (list != null) return LoadedRows(talker, list.count, list) { index ->
            MessageMetadata.read(runCatching { list.getItemAtPosition(index) }.getOrNull())
        }
        val bound = rows.map { it.second }.filter { it.talker == talker && it.adapter?.get() != null }.maxByOrNull { it.position }
        val adapter = bound?.adapter?.get()
            ?: error("当前聊天列表暂不支持回复上下文，请重新进入聊天后重试")
        val counter = adapter.javaClass.methods.firstOrNull {
            it.parameterCount == 0 && it.name in setOf("getItemCount", "getCount") && it.returnType == Int::class.javaPrimitiveType
        } ?: error("无法确认聊天记录范围，请重新进入聊天后重试")
        val count = counter.invoke(adapter) as Int
        val scrollingView = rows.firstOrNull { it.second.adapter?.get() === adapter }?.first?.let { row ->
            generateSequence(row.parent as? View) { it.parent as? View }.firstOrNull(::isRecycler)
        } ?: error("未识别聊天滚动区域")
        val getItem = adapter.javaClass.getMethod("getItem", Int::class.javaPrimitiveType)
        return LoadedRows(talker, count, scrollingView) { index ->
            MessageMetadata.read(runCatching { getItem.invoke(adapter, index) }.getOrNull())
        }
    }

    /** Keep raw send confirmation and speaker metadata for a verified loaded-page fallback. */
    internal fun replyPage(requireBottom: Boolean, targetImage: ReplyImage? = null): ReplyPage {
        val (talker, count, scrollingView, read) = loadedRows()
        if (requireBottom && scrollingView.canScrollVertically(1)) error("请先回到聊天底部，再生成这次的回复")
        val messages = mutableListOf<MessageMetadata>()
        var textCount = 0
        for (index in (count - 1) downTo (count - 400).coerceAtLeast(0)) {
            val record = read(index) ?: continue
            if (record.talker != talker) continue
            messages += record
            if (ReplyHistory.isReadable(record, ModulePrefs.analysisLocationEnabled) &&
                ++textCount >= ReplyContext.MAX_MESSAGES) break
        }
        val includeLocation = ModulePrefs.analysisLocationEnabled
        val result = ReplyContext.collect(talker, messages.asReversed(), targetImage = targetImage,
            includeLocation = includeLocation)
        check(result.historyAnchor != null || result.messages.isNotEmpty()) { "暂时无法核对当前聊天，请重新进入后重试" }
        return ReplyPage(result.copy(trimmed = result.trimmed || messages.size < count), messages)
    }

    /** Freeze one bound message on the main thread before navigation can change the account. */
    internal fun reportAnchor(talker: String): ReplyContext {
        val activity = active.get() ?: error("请先打开聊天")
        val views = chatNodes(activity.window.decorView)
        val rows = records(views)
        check(conversation(activity, views, rows) == talker) { "当前聊天已变化，请重新选择范围" }
        val row = rows.mapNotNull { it.second.metadata }.lastOrNull {
            it.talker == talker && it.messageId > 0 && it.createdAt > 0 && it.isSend in 0..1
        }
        return ReplyContext(talker, emptyList(), historyAnchor = row?.let(ReplyHistoryAnchor::from))
    }

    /** Cheap live boundary check, without re-reading 100 messages on every scan. */
    fun replyBoundary(): Long? {
        val activity = active.get() ?: return null
        val scope = chatNodes(activity.window.decorView)
        val rows = records(scope)
        val talker = conversation(activity, scope, rows) ?: return null
        for (list in scope.filterIsInstance<ListView>()) {
            for (index in list.count - 1 downTo (list.count - 20).coerceAtLeast(0)) {
                val record = MessageMetadata.read(runCatching { list.getItemAtPosition(index) }.getOrNull())
                if (record?.talker == talker && record.messageId > 0) return record.messageId
            }
        }
        val adapter = rows.map { it.second }.firstNotNullOfOrNull {
            it.adapter?.get()?.takeIf { _ -> it.talker == talker }
        } ?: return null
        return runCatching {
            val counter = adapter.javaClass.methods.firstOrNull {
                it.parameterCount == 0 && it.name in setOf("getItemCount", "getCount") && it.returnType == Int::class.javaPrimitiveType
            } ?: return@runCatching null
            val count = counter.invoke(adapter) as Int
            val getter = adapter.javaClass.getMethod("getItem", Int::class.javaPrimitiveType)
            (count - 1 downTo (count - 20).coerceAtLeast(0)).firstNotNullOfOrNull { index ->
                MessageMetadata.read(runCatching { getter.invoke(adapter, index) }.getOrNull())
                    ?.takeIf { it.talker == talker && it.messageId > 0 }?.messageId
            }
        }.getOrNull()
    }

    // Re-read the visible conversation at tap time, including during rapid chat navigation.
    fun setChatEnabled(talker: String?, enabled: Boolean): Boolean = runCatching {
        if (talker == null) return@runCatching false
        val activity = active.get() ?: return@runCatching false
        val scope = chatNodes(activity.window.decorView)
        if (scope.isEmpty() || conversation(activity, scope, records(scope)) != talker) return@runCatching false
        val saved = ModulePrefs.setChatEnabled(talker, enabled)
        if (saved && !enabled) SignalAnalyzer.cancelConversation(talker)
        saved
    }.onFailure { MoodLog.e("CHAT_SWITCH_FAILED 无法确认当前会话", it) }.getOrDefault(false)

    private fun chatNodes(root: View): List<View> {
        val footer = nodes(root).filter {
            it.javaClass.name == "com.tencent.mm.pluginsdk.ui.chat.ChatFooter" && isVisible(it)
        }.singleOrNull() ?: return emptyList()
        val chatRoot = generateSequence(footer.parent as? View) { it.parent as? View }
            .firstOrNull { it.javaClass.name.endsWith(".ChattingUILayout") } ?: root
        return nodes(chatRoot)
    }

    /** Periodic scans reuse weak node references. Manual tap-time identity checks stay live. */
    private fun updateScanNodes(root: View) {
        val now = SystemClock.elapsedRealtime()
        val validationDue = now - lastTreeValidation >= 10_000L
        if (validationDue && needsContextRetry) scanGate.invalidate()
        if (cachedRoot.get() !== root || topologyDirty || cachedBindingRevision != bindingRevision.get() ||
            cachedFooter.get()?.let { !isVisible(it) } == true || validationDue) {
            val fresh = chatNodes(root)
            val layouts = fresh.map {
                NodeLayout(System.identityHashCode(it), it.left, it.top, it.right, it.bottom, it.scrollX, it.scrollY, it.isShown)
            }
            // A global-layout notification from our own status/card update need not change geometry.
            if (layouts != nodeLayouts) { layoutRevision++; nodeLayouts = layouts }
            cachedRoot = WeakReference(root)
            cachedNodes = fresh.map(::WeakReference)
            cachedLists = fresh.filterIsInstance<ListView>().map(::WeakReference)
            cachedRows = fresh.filter(bindings::containsKey).map(::WeakReference)
            cachedBindingRevision = bindingRevision.get()
            cachedFooter = WeakReference(fresh.firstOrNull {
                it.javaClass.name == "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"
            })
            topologyDirty = false
            lastTreeValidation = now
        }
    }

    /** Reads only visible row identities and adapter boundaries, never MessageContext or DFS. */
    private fun scanStamp(activity: Activity): VisibleScanGate.Stamp {
        val visible = mutableListOf<MessageMetadata>()
        val adapters = mutableListOf<String>()
        cachedLists.mapNotNull { it.get()?.takeIf(::isVisible) }.forEach { list ->
            adapters += "${System.identityHashCode(list)}:${list.firstVisiblePosition}:${list.count}:${list.childCount}"
            for (index in 0 until list.childCount) {
                if (isVisible(list.getChildAt(index))) MessageMetadata.read(runCatching {
                    list.getItemAtPosition(list.firstVisiblePosition + index)
                }.getOrNull())?.let(visible::add)
            }
            MessageMetadata.read(runCatching { list.getItemAtPosition(list.count - 1) }.getOrNull())?.let {
                adapters += "${it.talker}:${it.messageId}:${it.createdAt}"
            }
        }
        val bound = cachedRows.mapNotNull { reference ->
            val row = reference.get()?.takeIf(::isVisible) ?: return@mapNotNull null
            bindings[row]?.let { row to it }
        }
        bound.forEach { (row, message) ->
            message.metadata?.let(visible::add)
            adapters += "${System.identityHashCode(row)}:${message.position}"
        }
        bound.mapNotNull { it.second.adapter?.get() }.distinctBy(System::identityHashCode).forEach { adapter ->
            runCatching {
                val count = adapter.javaClass.methods.firstOrNull {
                    it.parameterCount == 0 && it.name in setOf("getItemCount", "getCount") && it.returnType == Int::class.javaPrimitiveType
                }?.invoke(adapter) as? Int ?: return@runCatching
                val tail = MessageMetadata.read(adapter.javaClass.getMethod("getItem", Int::class.javaPrimitiveType).invoke(adapter, count - 1))
                adapters += "${System.identityHashCode(adapter)}:$count:${tail?.messageId}:${tail?.createdAt}"
            }
        }
        val settings = ModulePrefs.analysisSettings()
        val analysisState = lastInputKeys.map { key ->
            listOf(dev.jev.wechatmood.core.MoodStore.get(key), SignalAnalyzer.progress(key),
                SignalAnalyzer.partialMood(key), SignalAnalyzer.failure(key))
        }.hashCode()
        val footerTalker = cachedFooter.get()?.let {
            runCatching { it.javaClass.getMethod("getTalkerUserName").invoke(it) as? String }.getOrNull()
        }
        val dedicated = if (activity.javaClass.name.endsWith(".ChattingUI")) activity.intent?.getStringExtra("Chat_User") else null
        return VisibleScanGate.Stamp(VisibleScanGate.fingerprint(visible), layoutRevision, bindingRevision.get(),
            "${settings?.generation}:${settings?.revision}:${settings?.rolesRevision}",
            "${ReplyDatabaseHistory.pendingAccountScope()}:${ReplyDatabaseHistory.analysisAccountRevision()}", footerTalker ?: dedicated,
            adapterStatus + adapters.sorted().joinToString("|"), analysisState)
    }

    /** Re-read a live visible anchor for switch reads/writes; never reuse another screen's account. */
    fun analysisAccount(talker: String?): String? {
        if (talker == null) return null
        val activity = active.get() ?: return null
        val scope = chatNodes(activity.window.decorView)
        val rows = records(scope)
        if (scope.isEmpty() || conversation(activity, scope, rows) != talker) return null
        val anchor = rows.mapNotNull { it.second.input }.filter { it.talker == talker }.maxByOrNull { it.createdAt }
            ?: latestIncoming(scope, rows, talker) ?: return null
        return ReplyDatabaseHistory.accountScope(anchor).takeIf {
            dev.jev.wechatmood.core.ConversationSwitches.storageKey(it, talker) != null
        }
    }

    private fun conversation(activity: Activity, scope: List<View>, records: List<Pair<View, BoundMessage>>): String? {
        val footer = scope.firstOrNull { it.javaClass.name == "com.tencent.mm.pluginsdk.ui.chat.ChatFooter" }
        val footerTalker = footer?.let {
            runCatching { it.javaClass.getMethod("getTalkerUserName").invoke(it) as? String }.getOrNull()
        }
        // LauncherUI can retain the intent of an older embedded chat; never use that intent.
        val dedicated = if (activity.javaClass.name.endsWith(".ChattingUI"))
            activity.intent?.getStringExtra("Chat_User") else null
        return ConversationIdentity.resolve(records.map { it.second.talker }, footerTalker, dedicated)
    }

    private fun records(scope: List<View>): List<Pair<View, BoundMessage>> {
        val records = mutableListOf<Pair<View, BoundMessage>>()
        for (list in scope.filterIsInstance<ListView>()) {
            for (index in 0 until list.childCount) {
                val row = list.getChildAt(index)
                if (!isVisible(row)) continue
                val position = list.firstVisiblePosition + index
                val item = runCatching { list.getItemAtPosition(position) }.getOrNull()
                MessageMetadata.read(item)?.let { current ->
                    records += row to BoundMessage(current.talker, collectAnalysisContext(current, position, { previous ->
                        MessageMetadata.read(list.getItemAtPosition(previous))
                    }, list.count), position = position, metadata = current)
                }
            }
        }
        val views = scope.toSet()
        synchronized(bindings) {
            bindings.entries.filter { it.key in views && isVisible(it.key) }
                .forEach { records += it.key to it.value }
        }
        return records
    }

    private fun collectAnalysisContext(message: MessageMetadata, position: Int,
        itemAt: (Int) -> MessageMetadata?, itemCount: Int? = null): AnalysisInput? = MessageContext.collect(message, position,
        contextEnabled = ModulePrefs.analysisContextEnabled, before = ModulePrefs.analysisContextBefore,
        after = ModulePrefs.analysisContextAfter, itemCount = itemCount,
        includeLocation = ModulePrefs.analysisLocationEnabled, itemAt = itemAt)

    private fun adapterItemCount(adapter: Any): Int? = runCatching {
        adapter.javaClass.methods.firstOrNull {
            it.parameterCount == 0 && it.name in setOf("getItemCount", "getCount") && it.returnType == Int::class.javaPrimitiveType
        }?.invoke(adapter) as? Int
    }.getOrNull()

    /** Include the adapter tail even if the user entered while scrolled above the last message. */
    private fun latestIncoming(scope: List<View>, rows: List<Pair<View, BoundMessage>>, talker: String): AnalysisInput? {
        fun tail(count: Int, itemAt: (Int) -> MessageMetadata?): AnalysisInput? {
            for (position in count - 1 downTo (count - dev.jev.wechatmood.core.MessagePolicy.MAX_CONTEXT_SCAN).coerceAtLeast(0)) {
                val message = itemAt(position) ?: continue
                if (message.talker == talker && message.isSend == 0) {
                    // Never prefetch a newer descriptive card or fall back behind it to older text.
                    if (!message.isAutomaticAnalysisTarget()) return null
                    return collectAnalysisContext(message, position, itemAt, count)
                }
            }
            return null
        }
        scope.filterIsInstance<ListView>().firstOrNull()?.let { list ->
            return runCatching { tail(list.count) { MessageMetadata.read(list.getItemAtPosition(it)) } }.getOrNull()
        }
        val adapter = rows.firstNotNullOfOrNull { (_, bound) ->
            bound.adapter?.get()?.takeIf { bound.talker == talker }
        }
        if (adapter != null) return runCatching {
            val count = adapter.javaClass.methods.firstOrNull {
                it.parameterCount == 0 && it.name in setOf("getItemCount", "getCount") && it.returnType == Int::class.javaPrimitiveType
            }?.invoke(adapter) as? Int ?: return@runCatching null
            val getter = adapter.javaClass.getMethod("getItem", Int::class.javaPrimitiveType)
            tail(count) { MessageMetadata.read(getter.invoke(adapter, it)) }
        }.getOrNull()
        return rows.mapNotNull { it.second.input }.filter { it.talker == talker }.maxByOrNull { it.createdAt }
    }

    private fun scan(activity: Activity) {
        // Embedded ChattingUILayout is a sibling of LauncherUI's content frame.
        val root = activity.window.decorView as? ViewGroup ?: return
        updateScanNodes(root)
        scanGate.scan(scanStamp(activity)) { scanChangedPage(activity, cachedNodes.mapNotNull { it.get() }) }
    }

    private fun scanChangedPage(activity: Activity, chatScope: List<View>) {
        val settings = activity.javaClass.name.let {
            it.endsWith(".SettingsUI") || it.endsWith(".MainSettingsUI")
        }
        val chat = chatScope.isNotEmpty()
        if (!settings && !chat) {
            ChatPreviewBackdrop.onNoVisibleChat(activity)
            SignalAnalyzer.cancelAll()
            clearPendingCards()
            BubbleDecorator.clearAll()
            if (settings || ui?.hasExternalReply != true) ui?.hide()
            visibleKeys = emptySet()
            lastInputKeys = emptyList()
            return
        }
        val panel = ui ?: HostUi(activity).also { ui = it }
        if (settings) {
            ChatPreviewBackdrop.onNoVisibleChat(activity)
            SignalAnalyzer.cancelAll()
            clearPendingCards()
            BubbleDecorator.clearAll()
            visibleKeys = emptySet()
            lastInputKeys = emptyList()
            panel.showSettings()
            report(HostSettingsEntry.status(activity))
            return
        }
        val records = records(chatScope).distinctBy { it.first }
        val talker = conversation(activity, chatScope, records)
        ChatPreviewBackdrop.observe(activity, talker)
        if (displayedTalker != talker) {
            ReplyDatabaseHistory.resetAccountScope()
            clearPendingCards()
            BubbleDecorator.clearAll()
            displayedTalker = talker
        }
        val enabled = ModulePrefs.isChatEnabled(talker)
        // 口吻/档案采集：只加这一处调用。开关关闭时这里是一次布尔读取，连 lambda 都不创建，
        // 不碰 records、分析队列与卡片状态。
        if (talker != null && ModulePrefs.conversationLearning) {
            VisibleChatCapture.observe(activity, talker) {
                records.mapNotNull { (_, bound) -> bound.metadata?.let { meta -> VisibleChatCapture.Row(bound.position, meta) } }
            }
        }
        val prepared = records.associate { (row, message) ->
            val input = message.input?.takeIf { it.talker == talker }
            val eligible = message.metadata?.isAutomaticAnalysisTarget() == true ||
                input?.let(ModulePrefs::isManuallySelected) == true
            row to input?.takeIf { eligible }?.let(ModulePrefs::analysisInput)
        }
        val location = IntArray(2)
        val messages = prepared.mapNotNull { (row, input) ->
            input?.let { row.getLocationOnScreen(location); location[1] to it }
        }.sortedBy { it.first }.map { it.second }.distinctBy { it.key }
        lastInputKeys = messages.map { it.key }
        needsContextRetry = messages.any { !it.backgroundReady }
        if (talker != null) {
            latestIncoming(chatScope, records, talker)?.let { latest ->
                messages.firstOrNull { it.messageId == latest.messageId && it.createdAt == latest.createdAt && it.talker == latest.talker }
                    ?: ModulePrefs.analysisInput(latest)
            }?.let(SignalAnalyzer::prefetch)
        }
        val selected = messages.filter(ModulePrefs::shouldDisplay)
        visibleKeys = selected.map { it.key }.toSet()
        SignalAnalyzer.reconcile(visibleKeys, talker)
        for (message in selected) {
            val key = message.key
            SignalAnalyzer.submit(message) { key in visibleKeys }
        }
        BubbleDecorator.prune()
        var unsupported = 0
        records.forEach { (row, _) ->
            runCatching {
                val input = prepared[row]?.takeIf(ModulePrefs::shouldDisplay)
                if (!BubbleDecorator.show(row, input) && input != null) unsupported++
            }
                .onFailure { BubbleDecorator.clear(row); MoodLog.w("气泡绘制失败：${it.javaClass.simpleName}") }
        }
        val status = when {
            talker == null -> "暂未识别当前聊天，收到消息后重试"
            !enabled -> if (selected.isEmpty()) "自动分析已关闭，可长按消息翻译意图"
                else "自动分析已关闭 · 本屏 ${selected.size} 条手动分析"
            !ModulePrefs.bridgeAvailable -> "设置连接失败，点此打开助手后重试"
            ModulePrefs.analysisSettings()?.canAnalyze != true -> "请打开言外配置所选分析模型"
            records.isEmpty() -> "未识别到消息 · $adapterStatus"
            selected.isEmpty() -> "本屏无自动分析目标，可长按消息翻译意图"
            else -> {
                val done = selected.count { dev.jev.wechatmood.core.MoodStore.get(it.key) != null }
                val failed = selected.count { SignalAnalyzer.failure(it.key) != null }
                when {
                    failed > 0 -> "本屏 ${selected.size} 条 · $failed 条失败，点击查看"
                    done == selected.size -> "本屏 $done 条已分析 · 点击查看"
                    else -> "正在准备语音及分析 $done/${selected.size} · 点击查看"
                }
            }
        }
        val displayStatus = if (unsupported > 0) "$status；$unsupported 条气泡布局暂不支持绘制" else status
        report(displayStatus)
        panel.showStatus("言外 · $displayStatus", messages, talker)
    }

    private fun report(status: String) {
        if (status == lastReport) return
        lastReport = status
        ModulePrefs.report(status)
    }

    private fun nodes(root: View): List<View> {
        val result = mutableListOf<View>()
        fun visit(view: View, depth: Int) {
            if (depth > 40 || result.size >= 4000 || view.visibility != View.VISIBLE) return
            result += view
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
        }
        visit(root, 0)
        return result
    }

    private fun isVisible(view: View) = view.isShown && view.isAttachedToWindow &&
        view.windowVisibility == View.VISIBLE && view.getGlobalVisibleRect(Rect())

    private fun refreshVisibleAdapters(activity: Activity) {
        val root = activity.window.decorView
        val views = nodes(root)
        if (views.none { it.javaClass.name == "com.tencent.mm.pluginsdk.ui.chat.ChatFooter" }) return
        for (view in views) {
            if (!isRecycler(view)) continue
            runCatching {
                val adapter = view.javaClass.getMethod("getAdapter").invoke(view) ?: return@runCatching
                adapter.javaClass.getMethod("notifyDataSetChanged").invoke(adapter)
            }
        }
    }
}
