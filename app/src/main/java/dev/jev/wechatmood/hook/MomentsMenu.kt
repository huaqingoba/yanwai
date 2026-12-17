package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.graphics.Rect
import android.widget.*
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.analysis.AnalysisRouter
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.memory.HostMemory
import dev.jev.wechatmood.memory.HostVoiceStyle
import kotlinx.coroutines.*
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/** Add target-bound Yanwai actions to WeChat's native Moments Like/Comment pop-up. */
internal object MomentsMenu {
    internal enum class HookKind { LEGACY, IMPROVE }
    internal data class HookPoint(val method: Method, val kind: HookKind)
    internal data class BoundTarget(val activity: Activity, val anchor: View, val row: View,
        val image: View?, val images: List<View>, val post: MomentsContext)
    private val attached = Collections.synchronizedMap(WeakHashMap<ViewGroup, MomentsActionCard>())

    private const val TARGET_EXTRA = "dev.jev.wechatmood.moments.target"
    private const val CLOSE_EXTRA = "dev.jev.wechatmood.moments.close"
    private const val MENU_ROOT_ID = 0x7f0a02e9
    private const val LIKE_LABEL_ID = 0x7f0a031f
    private const val COMMENT_LABEL_ID = 0x7f0a02f9
    private const val IMPROVE_UTIL_CLASS = "com.tencent.mm.plugin.sns.ui.improve.util.ImproveInteractionUtil"
    private const val IMPROVE_OBFUSCATED_UTIL_CLASS = "mk4.w"
    internal const val IMPROVE_POPUP_FIELD_NAME = "d"
    internal const val WINDOW_MANAGER_GLOBAL_CLASS = "android.view.WindowManagerGlobal"
    internal const val WINDOW_MANAGER_GLOBAL_VIEWS_FIELD = "mViews"
    internal val IMPROVE_POPUP_CLASS_CANDIDATES = listOf(IMPROVE_UTIL_CLASS, IMPROVE_OBFUSCATED_UTIL_CLASS)
    internal val IMPROVE_PANEL_RESOLUTION_SOURCES = listOf("utilityField", "windowManagerGlobal")
    internal val IMPROVE_PANEL_MARKER_IDS = listOf(MENU_ROOT_ID, LIKE_LABEL_ID, COMMENT_LABEL_ID)

    private enum class ImprovePanelSource(val logName: String) {
        UTILITY_FIELD("utilityField"),
        WINDOW_MANAGER_GLOBAL("windowManagerGlobal"),
    }

    private data class ImprovePanel(
        val popup: PopupWindow?,
        val root: ViewGroup,
        val source: ImprovePanelSource,
    )

    private data class ImprovePanelLookup(
        val panel: ImprovePanel?,
        val failure: String,
    )

    private data class WindowManagerPanelLookup(
        val root: ViewGroup?,
        val failure: String,
    )

    @Volatile private var improvePopupField: Field? = null

    /** All entries are strings in WeChat 8.0.78's legacy and ImproveInteractionClick paths. */
    internal val LEGACY_LOCATE_STRING_CANDIDATES = listOf(
        listOf("com.tencent.mm.plugin.sns.ui.TimeLineCommentHelper", "addCommentView",
            "snsCommentFix addView(commentView, apar)."),
        listOf("com.tencent.mm.plugin.sns.ui.TimeLineCommentHelper", "addCommentView"),
    )
    internal val IMPROVE_LOCATE_STRING_CANDIDATES = listOf(
        listOf("com.tencent.mm.plugin.sns.ui.improve.item.click.ImproveInteractionClick",
            "MicroMsg.Improve.CommentClick", "start popLikeCommentMenuWindow view:"),
        listOf("com.tencent.mm.plugin.sns.ui.improve.item.click.ImproveInteractionClick",
            "MicroMsg.Improve.CommentClick"),
    )
    internal val IMPROVE_POPUP_UTILITY_LOCATE_STRINGS = listOf(IMPROVE_UTIL_CLASS, "doWhileSendLiked")

    fun locate(bridge: DexKitBridge, loader: ClassLoader): List<HookPoint> = runCatching {
        val points = buildList {
            fun find(candidates: List<List<String>>, kind: HookKind) {
                candidates.forEachIndexed { index, strings ->
                    val methods = runCatching {
                        bridge.findMethod { matcher { usingStrings(*strings.toTypedArray()) } }
                    }.onFailure {
                        MoodLog.w("MOMENTS_LOCATE_CANDIDATE_FAILED kind=$kind index=$index ${it.javaClass.simpleName}")
                    }.getOrElse { emptyList() }
                    methods.mapNotNull { data ->
                        runCatching { data.getMethodInstance(loader) }.onFailure {
                            MoodLog.w("MOMENTS_LOCATE_METHOD_RESOLVE_FAILED kind=$kind ${it.javaClass.simpleName}")
                        }.getOrNull()
                    }.filter { isTargetMethod(it, kind) }.forEach { method ->
                        MoodLog.i("MOMENTS_LOCATE_MATCH kind=$kind ${method.toGenericString()}")
                        add(HookPoint(method, kind))
                    }
                }
            }
            find(LEGACY_LOCATE_STRING_CANDIDATES, HookKind.LEGACY)
            find(IMPROVE_LOCATE_STRING_CANDIDATES, HookKind.IMPROVE)
        }.distinctBy { it.method }
        if (points.none { it.kind == HookKind.IMPROVE }) {
            MoodLog.w("MOMENTS_LOCATE_IMPROVE_UNAVAILABLE ImproveInteractionClick.click(View) 未定位")
        }
        resolveImprovePopupField(bridge, loader)
        if (points.isEmpty()) MoodLog.w("MOMENTS_LOCATE_NO_MATCH 微信朋友圈赞/评论浮条入口无匹配")
        points
    }.onFailure { MoodLog.w("MOMENTS_LOCATE_FAILED ${it.javaClass.simpleName}") }
        .getOrDefault(emptyList())

    internal fun isTargetMethod(method: Method, kind: HookKind): Boolean {
        if (method.name != "a" || !method.parameterTypes.contentEquals(arrayOf(View::class.java))) return false
        return when (kind) {
            HookKind.LEGACY -> method.returnType == Boolean::class.javaPrimitiveType &&
                method.declaringClass.name.startsWith("com.tencent.mm.plugin.sns.ui.")
            // The Improve method is found with all three identifying DexKit strings above.
            HookKind.IMPROVE -> method.returnType == Void.TYPE
        }
    }

    internal fun improvePopupClosesCurrent(isShowing: Boolean): Boolean = isShowing

    private fun resolveImprovePopupField(bridge: DexKitBridge, loader: ClassLoader) {
        if (improvePopupField != null) return
        val classes = buildList {
            runCatching {
                bridge.findClass {
                    matcher { usingStrings(*IMPROVE_POPUP_UTILITY_LOCATE_STRINGS.toTypedArray()) }
                }.mapNotNull { data -> runCatching { data.getInstance(loader) }.getOrNull() }
            }.onFailure {
                MoodLog.w("MOMENTS_POPUP_DEXKIT_LOOKUP_FAILED ${it.javaClass.simpleName}")
            }.getOrDefault(emptyList()).forEach { add(it) }
            IMPROVE_POPUP_CLASS_CANDIDATES.forEach { name ->
                runCatching { Class.forName(name, false, loader) }
                    .onSuccess { add(it) }
            }
        }.distinctBy { it.name }
        val utilityAndField = classes.asSequence()
            .filter { it.name in IMPROVE_POPUP_CLASS_CANDIDATES }
            .mapNotNull { type ->
                val declaredFields = generateSequence(type) { it.superclass }
                    .flatMap { it.declaredFields.asSequence() }.toList()
                val field = declaredFields.firstOrNull {
                    it.name == IMPROVE_POPUP_FIELD_NAME &&
                        Modifier.isStatic(it.modifiers) && PopupWindow::class.java.isAssignableFrom(it.type)
                } ?: declaredFields.firstOrNull {
                    Modifier.isStatic(it.modifiers) && PopupWindow::class.java.isAssignableFrom(it.type)
                }
                field?.let { type to it }
            }
            .firstOrNull()
        if (utilityAndField == null) {
            val classNames = classes.filter { it.name in IMPROVE_POPUP_CLASS_CANDIDATES }
                .joinToString(",") { it.name }
            MoodLog.w(
                if (classNames.isBlank()) {
                    "MOMENTS_POPUP_CLASS_UNRESOLVED candidates=${IMPROVE_POPUP_CLASS_CANDIDATES.joinToString(",")} " +
                        "fallback=WindowManagerGlobal"
                } else {
                    "MOMENTS_POPUP_FIELD_UNRESOLVED class=$classNames type=PopupWindow " +
                        "fallback=WindowManagerGlobal"
                },
            )
            return
        }
        val (utilityClass, field) = utilityAndField
        runCatching {
            field.isAccessible = true
            improvePopupField = field
            MoodLog.i("MOMENTS_POPUP_FIELD_READY source=classLoader class=${utilityClass.name} field=${field.name}")
        }.onFailure {
            MoodLog.w("MOMENTS_POPUP_FIELD_LOCATE_FAILED class=${utilityClass.name} ${it.javaClass.simpleName}")
        }
    }

    fun install(points: List<HookPoint>) {
        if (points.isEmpty()) {
            MoodLog.w("MOMENTS_HOOK_UNAVAILABLE 微信朋友圈赞/评论浮条入口未定位，保留原生行为")
            return
        }
        var installed = 0
        points.distinctBy { it.method }.forEach { point ->
            val method = point.method
            runCatching {
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            MoodLog.i("MOMENTS_CLICK_ENTER kind=${point.kind} owner=${method.declaringClass.name}")
                            val anchor = param.args.firstOrNull() as? View
                            if (anchor == null) {
                                MoodLog.w("MOMENTS_ANCHOR_UNRESOLVED kind=${point.kind} expected=View")
                                return
                            }
                            val currentPopup = popupWindow(param.thisObject, point.kind)
                            val currentPanel = if (point.kind == HookKind.IMPROVE) {
                                lookupImprovePanel(anchor).panel
                            } else null
                            val isShowing = runCatching {
                                currentPopup?.isShowing == true || currentPanel?.root?.isShown == true
                            }.getOrDefault(false)
                            if (point.kind == HookKind.IMPROVE && improvePopupClosesCurrent(isShowing)) {
                                param.setObjectExtra(CLOSE_EXTRA, true)
                                MoodLog.i("MOMENTS_IMPROVE_DISMISS_REQUEST popupShowing=true anchor=${anchor.javaClass.name}")
                                return
                            }
                            val activity = runCatching { anchor.context.activityOrNull() }.getOrNull()
                            if (activity == null) {
                                MoodLog.w("MOMENTS_ACTIVITY_UNRESOLVED kind=${point.kind} context=${anchor.context.javaClass.name}")
                                return
                            }
                            val snsActivity = activity.javaClass.name.contains("plugin.sns.ui")
                            MoodLog.i("MOMENTS_ACTIVITY kind=${point.kind} class=${activity.javaClass.name} pluginSnsUi=$snsActivity")
                            val preferredInfo = if (point.kind == HookKind.IMPROVE) improveSnsInfo(param.thisObject) else null
                            if (point.kind == HookKind.IMPROVE && preferredInfo == null) {
                                MoodLog.w("MOMENTS_IMPROVE_SNSINFO_UNRESOLVED click=${param.thisObject.javaClass.name} tryingAnchorTags=true")
                            }
                            val bound = runCatching { bindTarget(activity, param.thisObject, anchor, preferredInfo) }
                                .onFailure { MoodLog.w("MOMENTS_BIND_FAILED kind=${point.kind} ${it.javaClass.simpleName}") }
                                .getOrNull()
                            if (bound == null) {
                                MoodLog.w("MOMENTS_TARGET_UNRESOLVED kind=${point.kind} 朋友圈浮条没有绑定到SnsInfo，保留微信原生赞/评论")
                                return
                            }
                            if (point.kind == HookKind.LEGACY) {
                                val popup = commentPopup(param.thisObject)
                                val activeId = popup?.tag?.let { readString(it, "a") }
                                val holderId = anchor.tag?.let { readString(it, "f") }
                                val closesCurrentPopup = !activeId.isNullOrBlank() &&
                                    !holderId.isNullOrBlank() && activeId == holderId
                                param.setObjectExtra(CLOSE_EXTRA, closesCurrentPopup)
                            }
                            param.setObjectExtra(TARGET_EXTRA, bound)
                            MoodLog.i("MOMENTS_TARGET_BOUND kind=${point.kind} snsId=${bound.post.snsId} anchor=${anchor.javaClass.name}")
                        } catch (error: Throwable) {
                            runCatching { MoodLog.e("MOMENTS_HOOK_CALLBACK_FAILED kind=${point.kind} 已保留微信原生赞/评论", error) }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            if (param.throwable != null) {
                                MoodLog.w("MOMENTS_AFTER_THROWABLE kind=${point.kind} ${param.throwable.javaClass.simpleName}")
                                return
                            }
                            if (param.getObjectExtra(CLOSE_EXTRA) == true) {
                                clearCurrentCard(param.thisObject, point.kind)
                                return
                            }
                            if (point.kind == HookKind.LEGACY && param.result != true) {
                                MoodLog.i("MOMENTS_LEGACY_NOT_OPENED result=${param.result}")
                                return
                            }
                            val bound = param.getObjectExtra(TARGET_EXTRA) as? BoundTarget
                            if (bound == null) {
                                MoodLog.w("MOMENTS_AFTER_TARGET_MISSING kind=${point.kind} 原生赞/评论保持不变")
                                return
                            }
                            val panelLookup = if (point.kind == HookKind.IMPROVE) {
                                lookupImprovePanel(bound.anchor)
                            } else null
                            val panel = panelLookup?.panel
                            if (point.kind == HookKind.IMPROVE && panel == null) {
                                MoodLog.w(
                                    "MOMENTS_PANEL_UNRESOLVED kind=${point.kind} " +
                                        "sources=${IMPROVE_PANEL_RESOLUTION_SOURCES.joinToString(",")} " +
                                        "reason=${panelLookup?.failure ?: "notRequested"}，保留微信原生行为",
                                )
                                return
                            }
                            if (point.kind == HookKind.IMPROVE) {
                                MoodLog.i(
                                    "MOMENTS_PANEL_RESOLVED kind=${point.kind} " +
                                        "source=${panel?.source?.logName} popup=${panel?.popup != null}",
                                )
                            }
                            val content = if (point.kind == HookKind.IMPROVE) {
                                panel?.root
                            } else commentPopup(param.thisObject)
                            if (content == null) {
                                MoodLog.w("MOMENTS_POPUP_CONTENT_UNRESOLVED kind=${point.kind} nativePopupOrContent=null")
                                return
                            }
                            val menu = nativeMenuRoot(content)
                            if (menu == null) {
                                MoodLog.w("MOMENTS_ACTION_ROOT_UNRESOLVED kind=${point.kind} 原生赞/评论条目未识别，保留微信原生行为")
                                return
                            }
                            attached[menu]?.let { existing ->
                                if (existing.postId == bound.post.snsId) {
                                    MoodLog.i("MOMENTS_CARD_ALREADY_ATTACHED snsId=${bound.post.snsId}")
                                    return
                                }
                                existing.dismiss()
                            }
                            val card = MomentsActionCard(bound.activity, bound, menu)
                            attached[menu] = card
                            runCatching { card.show() }.onFailure {
                                card.dismiss()
                                MoodLog.e("MOMENTS_CARD_FAILED kind=${point.kind} 原生赞/评论背板扩展失败，原生选项未拦截", it)
                                return
                            }
                            if (point.kind == HookKind.IMPROVE) {
                                runCatching {
                                    resizeImprovePanel(requireNotNull(panel), bound.anchor, menu)
                                }.onFailure {
                                    MoodLog.w("MOMENTS_POPUP_RESIZE_FAILED source=${panel?.source?.logName} ${it.javaClass.simpleName}")
                                }
                            }
                            MoodLog.i("MOMENTS_ACTIONS_ATTACHED kind=${point.kind} snsId=${bound.post.snsId} nativeActions=2 extensionActions=${MOMENTS_ACTION_OPTIONS.size}")
                        } catch (error: Throwable) {
                            runCatching { MoodLog.e("MOMENTS_HOOK_CALLBACK_FAILED_AFTER kind=${point.kind} 已保留微信原生赞/评论", error) }
                        }
                    }
                })
                installed++
            }.onFailure { MoodLog.w("MOMENTS_HOOK_SKIPPED kind=${point.kind} ${it.javaClass.simpleName}") }
        }
        if (installed > 0) MoodLog.i("MOMENTS_HOOK_READY 朋友圈原生赞/评论浮条已连接 methods=$installed")
    }

    private fun clearCurrentCard(listener: Any, kind: HookKind) {
        val panelLookup = if (kind == HookKind.IMPROVE) lookupImprovePanel() else null
        val panel = panelLookup?.panel
        val popup = panel?.popup ?: popupWindow(listener, kind)
        val content = if (kind == HookKind.IMPROVE) panel?.root else commentPopup(listener)
        val menu = content?.let(::nativeMenuRoot)
        val card = menu?.let { attached[it] }
        if (menu == null || card == null) {
            MoodLog.i(
                "MOMENTS_DISMISS_CLEANUP_EMPTY kind=$kind popupResolved=${popup != null} " +
                    "rootResolved=${menu != null} source=${panel?.source?.logName ?: "none"} " +
                    "reason=${panelLookup?.failure ?: "notRequested"}",
            )
            return
        }
        card.dismiss()
        MoodLog.i("MOMENTS_DISMISS_CLEANUP_DONE kind=$kind snsId=${card.postId} nativeActionsPreserved=true")
    }

    private fun resizeImprovePanel(panel: ImprovePanel, anchor: View, menu: ViewGroup) {
        fun resize() {
            if (!anchor.isAttachedToWindow || !menu.isAttachedToWindow ||
                (panel.popup != null && !runCatching { panel.popup.isShowing }.getOrDefault(false))) return
            val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            menu.measure(unspecified, unspecified)
            val density = menu.resources.displayMetrics.density
            val popupHeight = menu.measuredHeight
            val anchorHeight = anchor.height
            val xOffset = -menu.measuredWidth - (4 * density).toInt()
            val location = IntArray(2)
            anchor.getLocationOnScreen(location)
            val visibleFrame = Rect()
            anchor.getWindowVisibleDisplayFrame(visibleFrame)
            val desiredTop = location[1] + (anchorHeight - popupHeight) / 2
            val latestTop = (visibleFrame.bottom - popupHeight).coerceAtLeast(visibleFrame.top)
            val popupTop = desiredTop.coerceIn(visibleFrame.top, latestTop)
            // PopupWindow.update(anchor, …) measures y from the anchor's bottom edge.
            val yOffset = popupTop - location[1] - anchorHeight
            menu.requestLayout()
            panel.root.requestLayout()
            val popup = panel.popup
            if (popup != null) {
                popup.update(anchor, xOffset, yOffset, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
                MoodLog.i(
                    "MOMENTS_POPUP_RESIZED source=${panel.source.logName} width=${menu.measuredWidth} " +
                        "height=$popupHeight anchorHeight=$anchorHeight yOffset=$yOffset " +
                        "visibleTop=${visibleFrame.top} visibleBottom=${visibleFrame.bottom} popup=true",
                )
            } else {
                panel.root.invalidate()
                MoodLog.i(
                    "MOMENTS_POPUP_RESIZED source=${panel.source.logName} width=${menu.measuredWidth} " +
                        "height=$popupHeight anchorHeight=$anchorHeight yOffset=$yOffset popup=false requestLayout=true",
                )
            }
        }
        menu.requestLayout()
        panel.root.requestLayout()
        resize()
        // The first measurement can precede the second row's layout pass.
        menu.post { runCatching { resize() }.onFailure {
            MoodLog.w("MOMENTS_POPUP_RESIZE_POST_FAILED source=${panel.source.logName} ${it.javaClass.simpleName}")
        } }
    }

    fun onDismiss(menu: ViewGroup, card: MomentsActionCard) {
        if (attached[menu] === card) attached.remove(menu)
    }

    private fun lookupImprovePanel(anchor: View? = null): ImprovePanelLookup {
        val failures = mutableListOf<String>()
        val popup = readImprovePopupWindow()
        if (popup == null) {
            failures += "utilityField=empty"
        } else {
            val showing = runCatching { popup.isShowing }.getOrDefault(false)
            val content = runCatching { popup.contentView as? ViewGroup }.getOrNull()
            if (showing && content != null) {
                if (nativeMenuRoot(content) != null) {
                    return ImprovePanelLookup(ImprovePanel(popup, content, ImprovePanelSource.UTILITY_FIELD), "")
                }
                failures += "utilityField=nativeMarkersMissing"
            } else {
                failures += when {
                    !showing -> "utilityField=popupNotShowing"
                    content == null -> "utilityField=contentNotViewGroup"
                    else -> "utilityField=unresolved"
                }
            }
        }

        val windowLookup = findWindowManagerPanel(anchor)
        windowLookup.root?.let {
            return ImprovePanelLookup(
                ImprovePanel(popup?.takeIf { candidate -> runCatching { candidate.isShowing }.getOrDefault(false) },
                    it, ImprovePanelSource.WINDOW_MANAGER_GLOBAL),
                "",
            )
        }
        failures += "windowManagerGlobal=${windowLookup.failure}"
        return ImprovePanelLookup(null, failures.joinToString(";"))
    }

    private fun findWindowManagerPanel(anchor: View?): WindowManagerPanelLookup {
        val roots = runCatching {
            val type = Class.forName(WINDOW_MANAGER_GLOBAL_CLASS)
            val instance = type.getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
            val viewsField = generateSequence(type) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .firstOrNull { it.name == WINDOW_MANAGER_GLOBAL_VIEWS_FIELD }
                ?: throw NoSuchFieldException(WINDOW_MANAGER_GLOBAL_VIEWS_FIELD)
            viewsField.isAccessible = true
            val values = viewsField.get(instance) as? Iterable<*>
                ?: throw IllegalStateException("$WINDOW_MANAGER_GLOBAL_VIEWS_FIELD is not Iterable")
            values.mapNotNull { it as? View }
        }.getOrElse {
            return WindowManagerPanelLookup(null, "reflection=${it.javaClass.simpleName}")
        }
        if (roots.isEmpty()) return WindowManagerPanelLookup(null, "mViewsEmpty")

        val candidates = roots.asReversed().mapNotNull { value ->
            val root = value as? ViewGroup ?: return@mapNotNull null
            if (!runCatching { root.isShown }.getOrDefault(false)) return@mapNotNull null
            runCatching { nativeMenuRoot(root) }.getOrNull()?.let { root }
        }
        if (candidates.isEmpty()) return WindowManagerPanelLookup(null, "noVisibleNativeMenuRoot")

        val anchorActivity = runCatching { anchor?.context?.activityOrNull() }.getOrNull()
        val selected = anchorActivity?.let { expected ->
            candidates.firstOrNull { candidate ->
                runCatching { candidate.context.activityOrNull() === expected }.getOrDefault(false)
            }
        } ?: candidates.first()
        return WindowManagerPanelLookup(selected, "")
    }

    private fun readImprovePopupWindow(): PopupWindow? = runCatching {
        improvePopupField?.get(null) as? PopupWindow
    }.getOrNull()

    private fun commentPopup(listener: Any): ViewGroup? = runCatching {
        fields(listener.javaClass).firstOrNull {
            it.type.name == "com.tencent.mm.plugin.sns.ui.SnsCommentShowAbLayout"
        }?.get(listener) as? ViewGroup
    }.getOrNull()

    private fun popupWindow(listener: Any, kind: HookKind): PopupWindow? = when (kind) {
        HookKind.LEGACY -> null
        HookKind.IMPROVE -> readImprovePopupWindow()
    }

    private fun improveSnsInfo(click: Any): Any? {
        val model = invokeNoArg(click, "c") ?: return null
        return invokeNoArg(model, "Z0")?.takeIf {
            it.javaClass.name == "com.tencent.mm.plugin.sns.storage.SnsInfo"
        }
    }

    private fun nativeMenuRoot(popup: ViewGroup): LinearLayout? {
        val byId = runCatching { popup.findViewById<View>(MENU_ROOT_ID) as? LinearLayout }.getOrNull()
        if (byId != null && hasNativeActions(byId)) return byId
        fun visit(view: View): LinearLayout? {
            if (view is LinearLayout && hasNativeActions(view)) return view
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))?.let { return it }
            return null
        }
        return visit(popup)
    }

    private fun hasNativeActions(root: ViewGroup): Boolean {
        val like = runCatching { (root.findViewById<View>(LIKE_LABEL_ID) as? TextView)?.text?.toString() }.getOrNull()
        val comment = runCatching { (root.findViewById<View>(COMMENT_LABEL_ID) as? TextView)?.text?.toString() }.getOrNull()
        return isNativeActionLabels(like, comment)
    }

    internal fun isNativeActionLabels(like: String?, comment: String?): Boolean =
        like in setOf("赞", "取消", "Like", "Unlike") && comment in setOf("评论", "Comment")

    internal fun findOrAttachInlineCard(activity: Activity, target: BoundTarget): MomentsInlineAnalysisCard? {
        findInlineCards(target.row).firstOrNull { it.postId == target.post.snsId }?.let { existing ->
            if (existing.isCurrent()) {
                MoodLog.i("MOMENTS_INLINE_REUSED snsId=${target.post.snsId}")
                return existing
            }
            existing.remove("recycled")
        }

        val bodyView = if (target.post.text.isBlank()) null else bodyTextView(target.row, target.post.text)
        val placement = bodyView?.let { body -> verticalPlacement(target.row, body) }
        val fallback = placement == null
        val parent = placement?.first ?: target.row as? ViewGroup
        if (parent == null) {
            MoodLog.w("MOMENTS_INLINE_ATTACH_FAILED snsId=${target.post.snsId} row=${target.row.javaClass.name}")
            return null
        }
        val index = placement?.second ?: parent.childCount
        val state = MomentsInlineAnalysisCard(activity, target, bodyView)
        val params = inlineLayoutParams(parent, bodyView, fallback, activity)
        return runCatching {
            parent.addView(state.root, index.coerceIn(0, parent.childCount), params)
            MoodLog.i(
                "MOMENTS_INLINE_ATTACHED snsId=${target.post.snsId} placement=${if (fallback) "rowBottom" else "afterBody"} " +
                    "bodyFound=${bodyView != null} parent=${parent.javaClass.name} index=$index",
            )
            state
        }.onFailure {
            MoodLog.e("MOMENTS_INLINE_ATTACH_FAILED snsId=${target.post.snsId} parent=${parent.javaClass.name}", it)
            null
        }.getOrNull()
    }

    internal fun removeInlineAnalysisCard(target: BoundTarget) {
        findInlineCards(target.row).firstOrNull { it.postId == target.post.snsId }?.remove("closeAction")
            ?: MoodLog.i("MOMENTS_INLINE_REMOVE_EMPTY snsId=${target.post.snsId}")
    }

    private fun findInlineCards(row: View): List<MomentsInlineAnalysisCard> = buildList {
        fun visit(view: View, depth: Int) {
            if (depth > 24 || size > 1000) return
            (view.tag as? MomentsInlineAnalysisCard)?.let(::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(row, 0)
    }

    private fun bodyTextView(row: View, body: String): TextView? {
        val candidates = mutableListOf<TextView>()
        fun visit(view: View, depth: Int) {
            if (depth > 24 || candidates.size > 1000) return
            val text = (view as? TextView)?.text?.toString()?.trim().orEmpty()
            if (text == body || text.contains(body)) (view as? TextView)?.let(candidates::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(row, 0)
        return candidates.minByOrNull { it.text?.toString()?.trim()?.length ?: Int.MAX_VALUE }
    }

    private fun verticalPlacement(row: View, body: TextView): Pair<ViewGroup, Int>? {
        var child: View = body
        var parent = child.parent as? ViewGroup ?: return null
        while (true) {
            if (parent is LinearLayout && parent.orientation == LinearLayout.VERTICAL) {
                val index = parent.indexOfChild(child)
                if (index >= 0) return parent to (index + 1)
            }
            if (parent === row) return null
            child = parent
            parent = child.parent as? ViewGroup ?: return null
        }
    }

    private fun inlineLayoutParams(parent: ViewGroup, body: TextView?, fallback: Boolean, activity: Activity): ViewGroup.LayoutParams {
        val density = activity.resources.displayMetrics.density
        val top = (8 * density).toInt()
        val bottom = (2 * density).toInt()
        val sourceMargins = body?.layoutParams as? ViewGroup.MarginLayoutParams
        val left = sourceMargins?.leftMargin ?: 0
        val right = sourceMargins?.rightMargin ?: 0
        return when (parent) {
            is LinearLayout -> LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (sourceMargins != null) setMargins(left, top, right, bottom) else setMargins(0, top, 0, bottom)
                weight = 0f
            }
            is FrameLayout -> FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = if (fallback) Gravity.BOTTOM else Gravity.TOP
                setMargins(left, top, right, bottom)
            }
            else -> ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(left, top, right, bottom)
            }
        }
    }

    private fun bindTarget(activity: Activity, listener: Any, anchor: View, preferredSnsInfo: Any? = null): BoundTarget? {
        val snsInfo = preferredSnsInfo ?: findSnsInfo(listener, anchor) ?: return null
        val timeline = invokeNoArg(snsInfo, "getTimeLine") ?: return null
        val snsId = invokeNoArg(snsInfo, "getSnsId")?.toString().orEmpty()
            .ifBlank { readString(timeline, "Id").orEmpty() }.takeIf(String::isNotBlank) ?: return null
        val authorId = invokeNoArg(snsInfo, "getUserName")?.toString().orEmpty()
            .ifBlank { readString(timeline, "UserName").orEmpty() }
        val name = readString(timeline, "publicPhotoAccountNickName").orEmpty()
        val body = readString(timeline, "ContentDesc").orEmpty().trim()
        val author = name.ifBlank { visibleAuthor(anchor, authorId, body) }.ifBlank { authorId.ifBlank { "朋友圈作者" } }
        val row = rowFor(anchor)
        val candidates = MediaImage.imageViewsIn(row, wholeRow = true)
        val anchorImage = anchor.takeIf { it is android.widget.ImageView || MediaImage.drawableOf(it) != null }
        val images = (candidates + listOfNotNull(anchorImage)).distinctBy { System.identityHashCode(it) }.take(9)
        val image = images.firstOrNull()
        val type = (invokeNoArg(snsInfo, "getTypeFlag") as? Number)?.toInt()
        val hasPhoto = images.isNotEmpty() || image != null || type == 2
        val time = ((invokeNoArg(snsInfo, "getCreateTime") as? Number)?.toLong() ?: 0L) * 1000L
        val comments = visibleComments(row, author, body)
        MoodLog.i("MOMENTS_IMAGE_DETECT snsId=$snsId hasPhoto=$hasPhoto candidates=${images.size} " +
            "classes=${images.joinToString(",") { view ->
                val resource = if (view.id == View.NO_ID) "" else runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
                "${view.javaClass.simpleName}[${view.width}x${view.height},id=$resource,desc=${view.contentDescription?.toString()?.take(32).orEmpty()},drawable=${MediaImage.drawableOf(view)?.javaClass?.simpleName}]"
            }}")
        if (hasPhoto && images.isEmpty()) MoodLog.w("MOMENTS_IMAGE_CAPTURE_FAILED snsId=$snsId index=all reason=no_visible_candidate")
        val post = MomentsContext(snsId, author, body, comments, time, hasPhoto, authorId,
            if (hasPhoto && images.isEmpty()) 1 else images.size)
        if (authorId.isBlank()) MoodLog.w("MOMENTS_PROFILE_BOUND snsId=$snsId author=empty talker=${post.talker} hasProfile=false hasVoiceStyle=false")
        return BoundTarget(activity, anchor, row, image, images, post)
    }

    private fun findSnsInfo(listener: Any, anchor: View): Any? {
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        fun visit(value: Any?, depth: Int): Any? {
            if (value == null || depth > 5 || !visited.add(value)) return null
            val name = value.javaClass.name
            if (name == "com.tencent.mm.plugin.sns.storage.SnsInfo") return value
            if (value is View) {
                visit(runCatching { value.tag }.getOrNull(), depth + 1)?.let { return it }
                visit(runCatching { value.getTag(0x7f0a6c41) }.getOrNull(), depth + 1)?.let { return it }
            }
            if (name.startsWith("com.tencent.mm.plugin.sns.ui.item.") ||
                name == "com.tencent.mm.plugin.sns.storage.AdSnsInfo" || name.endsWith("BaseViewHolder")) {
                for (field in fields(value.javaClass)) {
                    val type = field.type.name
                    if (type == "com.tencent.mm.plugin.sns.storage.SnsInfo" ||
                        type == "com.tencent.mm.plugin.sns.storage.AdSnsInfo" ||
                        type.endsWith("BaseViewHolder") || type.startsWith("com.tencent.mm.plugin.sns.ui.item.")) {
                        visit(runCatching { field.get(value) }.getOrNull(), depth + 1)?.let { return it }
                    }
                    if (View::class.java.isAssignableFrom(field.type))
                        visit(runCatching { field.get(value) }.getOrNull(), depth + 1)?.let { return it }
                }
            }
            return null
        }
        visit(listener, 0)?.let { return it }
        return generateSequence(anchor) { it.parent as? View }.mapNotNull { current ->
            visit(runCatching { current.tag }.getOrNull(), 0)
        }.firstOrNull()
    }

    private fun rowFor(anchor: View): View {
        var result = anchor
        var current: View = anchor
        while (true) {
            val parent = current.parent as? View ?: break
            if (parent is android.widget.ListView || parent.javaClass.name.endsWith("RecyclerView")) break
            result = parent
            current = parent
        }
        return result
    }

    private fun visibleAuthor(anchor: View, username: String, body: String): String = textViews(rowFor(anchor))
        .firstOrNull { it != username && it != body && it.length in 1..60 && !it.contains(':') &&
            !it.matches(Regex(".*(分钟前|小时前|昨天|刚刚|\u5206\u949f).*")) }.orEmpty()

    private fun visibleComments(row: View, author: String, body: String): List<String> = textViews(row)
        .asSequence().map(String::trim).filter { it.length in 2..180 && it != author && it != body }
        .filterNot { it in setOf("赞", "评论", "删除", "转发", "全文", "收起", "展开") }
        .filterNot { it.matches(Regex("(\u521a\u521a|\u6628\u5929|\\d{1,2}:\\d{2}|\\d+\u5206\u949f\u524d).*")) }
        .distinct().take(6).toList()

    private fun textViews(root: View): List<String> = buildList {
        fun visit(view: View, depth: Int) {
            if (depth > 24 || size > 1000 || !view.isShown) return
            (view as? TextView)?.text?.toString()?.trim()?.takeIf(String::isNotBlank)?.let(::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(root, 0)
    }

    private fun invokeNoArg(receiver: Any, name: String): Any? = runCatching {
        receiver.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }?.invoke(receiver)
    }.getOrNull()

    private fun readString(receiver: Any, name: String): String? = runCatching {
        generateSequence(receiver.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name == name }?.apply { isAccessible = true }?.get(receiver) as? String
    }.getOrNull()

    private fun fields(type: Class<*>): List<Field> = generateSequence(type) { it.superclass }
        .takeWhile { it != Any::class.java }.flatMap { it.declaredFields.asSequence() }
        .filterNot { Modifier.isStatic(it.modifiers) }.onEach { runCatching { it.isAccessible = true } }.toList()

    private fun Context.activityOrNull(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activityOrNull()
        else -> null
    }

}

internal class MomentsInlineAnalysisCard(
    activity: Activity,
    private val target: MomentsMenu.BoundTarget,
    private val sourceText: TextView?,
) {
    val postId: String get() = target.post.snsId
    private val theme = ReplyTheme(activity)
    val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, theme.dp(4), 0, theme.dp(2))
        tag = this@MomentsInlineAnalysisCard
    }
    private val result = FrostedAnalysisView(activity).apply {
        textSize = 13f
        setPadding(theme.dp(12), theme.dp(7), theme.dp(12), theme.dp(7))
        gravity = Gravity.TOP or Gravity.START
        setLineSpacing(theme.dp(1).toFloat(), 1f)
        setTextIsSelectable(true)
        setOnClickListener { requestAnalysis?.invoke() }
        setOnLongClickListener {
            remove("longPress")
            Toast.makeText(activity, "已收起朋友圈分析卡", Toast.LENGTH_SHORT).show()
            true
        }
    }
    private val scopePicker = theme.action("文字 + 全部图片", quiet = true, onClick = {}).apply {
        textSize = 12f; minHeight = theme.dp(34); gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }
    private val sourceParent = sourceText?.parent
    private var generation = 0L
    private var analysisJob: Job? = null
    private var removed = false
    private var lastMood: Mood? = null
    private var profileBound = false
    var scope: MomentsAnalysisScope = MomentsAnalysisScope.DEFAULT
        private set
    var requestAnalysis: (() -> Unit)? = null
    private val sourceWatcher = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: android.text.Editable?) {
            if (s?.toString()?.trim()?.contains(target.post.text) != true) root.post { if (!isCurrent()) remove("recycled") }
        }
    }

    init {
        sourceText?.addTextChangedListener(sourceWatcher)
        val heading = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(theme.label("朋友圈 · ${target.post.author}", 13f, theme.ink, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(scopePicker, LinearLayout.LayoutParams(-2, theme.dp(34)))
        }
        root.addView(heading, LinearLayout.LayoutParams(-1, -2))
        root.addView(result, LinearLayout.LayoutParams(-1, -2))
        if (!target.post.hasPhoto) scopePicker.visibility = View.GONE
        scopePicker.setOnClickListener { chooseScope(activity) }
    }

    fun begin(): Long {
        analysisJob?.cancel(); analysisJob = null; generation++
        lastMood = null
        result.render(AnalysisCardText.content(Mood("不明确", 0.0, 0, "", ""),
            ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings(), loading = true), AnalysisCardMotion.Change.ENTER)
        scopePicker.text = scopeLabel()
        return generation
    }
    fun track(token: Long, job: Job) { if (token != generation || !isCurrent()) job.cancel() else analysisJob = job }
    fun update(token: Long, value: String): Boolean {
        if (token != generation) { MoodLog.i("MOMENTS_INLINE_RESULT_IGNORED snsId=$postId reason=superseded"); return false }
        if (!isCurrent()) { MoodLog.i("MOMENTS_INLINE_RESULT_IGNORED snsId=$postId reason=removedOrRecycled"); remove("recycled"); return false }
        analysisJob = null; result.text = value; return true
    }
    fun updateMood(token: Long, mood: Mood): Boolean {
        if (token != generation || !isCurrent()) return false
        lastMood = mood
        result.updateOpacity(ModulePrefs.analysisSettings()?.cardOpacity ?: CardOpacity.DEFAULT,
            ModulePrefs.analysisSettings()?.cardPalette ?: CardPalette.DEFAULT)
        result.render(AnalysisCardText.content(mood, ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings()), AnalysisCardMotion.Change.CONTENT)
        scopePicker.text = scopeLabel()
        return true
    }
    fun setProfileBound(value: Boolean) { profileBound = value; scopePicker.text = scopeLabel() }
    private fun scopeLabel() = scope.label(target.post.imageCount) + if (profileBound) " · 已结合联系人档案" else ""
    private fun chooseScope(activity: Activity) {
        val items = mutableListOf<Pair<String, MomentsAnalysisScope>>()
        if (target.post.hasPhoto) {
            items += "仅文字" to MomentsAnalysisScope(text = true, allImages = false)
            items += "仅图片" to MomentsAnalysisScope(text = false)
            if (target.images.size > 1) target.images.indices.forEach { i ->
                items += "文字 + 图${i + 1}" to MomentsAnalysisScope(text = true, imageIndex = i, allImages = false)
                items += "仅图${i + 1}" to MomentsAnalysisScope(text = false, imageIndex = i, allImages = false)
            }
        }
        if (target.post.hasPhoto) items.add(0, scope.label(target.post.imageCount) to MomentsAnalysisScope.DEFAULT)
        AppDialog.builder(activity).setTitle("分析范围").setItems(items.map { it.first }.toTypedArray()) { _, index ->
            scope = items[index].second; requestAnalysis?.invoke()
        }.setNegativeButton("取消", null).show()
    }
    fun isCurrent(): Boolean = !removed && root.tag === this && root.parent != null &&
        (sourceText == null || (sourceText.parent === sourceParent && sourceText.text?.toString()?.trim()?.contains(target.post.text) == true))
    fun remove(reason: String) {
        if (removed) return
        removed = true; generation++; analysisJob?.cancel(); analysisJob = null
        sourceText?.removeTextChangedListener(sourceWatcher); root.tag = null
        (root.parent as? ViewGroup)?.removeView(root)
        MoodLog.i("MOMENTS_INLINE_REMOVED snsId=$postId reason=$reason")
    }
}

internal class MomentsActionCard(
    private val activity: Activity,
    private val target: MomentsMenu.BoundTarget,
    private val menuRoot: LinearLayout,
) {
    private val density = activity.resources.displayMetrics.density
    private val dark = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val extensionViews = mutableListOf<View>()
    private val originalOrientation = menuRoot.orientation
    private val originalMinimumWidth = menuRoot.minimumWidth
    private val originalMenuHeight = menuRoot.layoutParams?.height
    private var originalChildren = emptyList<Pair<View, ViewGroup.LayoutParams>>()
    private var nativeRow: LinearLayout? = null
    private var extensionRow: LinearLayout? = null
    private var analysisJob: Job? = null
    private var dismissed = false
    private var identity = ReplyIdentitySetting()
    private var historyLimit = ReplyHistoryLimit.DEFAULT
    private var knowledgeLabel = "知识库：读取中…"
    val postId: String get() = target.post.snsId

    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) = dismiss()
    }

    private val analysisEffort = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings,
        { ModulePrefs.saveEffort(ModulePrefs.EffortScope.ANALYSIS, it) },
        effortOf = { it?.intent?.llm?.effort ?: ThinkingEffort.MINIMAL }, labelPrefix = "分析思考")
    private val replyEffort = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings,
        ModulePrefs::saveThinkingEffort, labelPrefix = "思考")
    private val memoryEffort = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings,
        { ModulePrefs.saveEffort(ModulePrefs.EffortScope.MEMORY, it) },
        effortOf = { it?.memoryEffort ?: ThinkingEffort.MINIMAL }, labelPrefix = "整理思考")

    fun show() {
        originalChildren = (0 until menuRoot.childCount).map { child ->
            menuRoot.getChildAt(child) to menuRoot.getChildAt(child).layoutParams
        }
        val commentCell = menuRoot.findViewById<View>(0x7f0a02f8)
        val commentLabel = menuRoot.findViewById<TextView>(0x7f0a02f9)
        val dividerTemplate = menuRoot.findViewById<View>(0x7f0a1a47)
        val height = commentCell?.layoutParams?.height?.takeIf { it > 0 } ?: dp(42)
        val dividerWidth = dividerTemplate?.layoutParams?.width?.takeIf { it > 0 } ?: dp(1)
        val dividerHeight = dividerTemplate?.layoutParams?.height?.takeIf { it > 0 } ?: dp(18)
        val textColor = commentLabel?.currentTextColor ?: if (dark) Color.WHITE else 0xFF343A40.toInt()

        val nativeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        this.nativeRow = nativeRow
        menuRoot.removeAllViews()
        menuRoot.orientation = LinearLayout.VERTICAL
        menuRoot.minimumWidth = maxOf(menuRoot.minimumWidth, dp(220))
        originalChildren.forEach { (child, params) ->
            (child.parent as? ViewGroup)?.removeView(child)
            nativeRow.addView(child, params)
        }
        menuRoot.addView(nativeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val extensionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        this.extensionRow = extensionRow
        MOMENTS_ACTION_OPTIONS.forEachIndexed { index, option ->
            if (index > 0) {
                val divider = View(activity).apply {
                    background = cloneBackground(dividerTemplate) ?: ColorDrawable(if (dark) 0x557A8588 else 0x44384044)
                    isClickable = false
                    isFocusable = false
                }
                extensionRow.addView(divider, LinearLayout.LayoutParams(dividerWidth, dividerHeight).apply {
                    gravity = Gravity.CENTER_VERTICAL
                })
                extensionViews += divider
            }

            val button = TextView(activity).apply {
                text = option.label
                textSize = 13f
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                setTextColor(textColor)
                minWidth = dp(44)
                setPadding(dp(2), 0, dp(2), 0)
                background = cloneBackground(commentCell)
                isClickable = true
                isFocusable = true
                setOnClickListener { dispatch(option.action) }
            }
            extensionRow.addView(button, LinearLayout.LayoutParams(0, height, 1f))
            extensionViews += button
        }
        menuRoot.addView(extensionRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        menuRoot.layoutParams?.let { params ->
            if (params.height > 0) {
                params.height = ViewGroup.LayoutParams.WRAP_CONTENT
                menuRoot.layoutParams = params
            }
        }
        menuRoot.addOnAttachStateChangeListener(detachListener)
    }

    fun dismiss() {
        if (dismissed) return
        dismissed = true
        menuRoot.removeOnAttachStateChangeListener(detachListener)
        extensionViews.forEach { view -> (view.parent as? ViewGroup)?.removeView(view) }
        extensionViews.clear()
        extensionRow?.let { (it.parent as? ViewGroup)?.removeView(it) }
        nativeRow?.let { row ->
            if (row.parent === menuRoot) {
                originalChildren.forEach { (child, params) ->
                    (child.parent as? ViewGroup)?.removeView(child)
                    menuRoot.addView(child, params)
                }
                menuRoot.removeView(row)
                menuRoot.orientation = originalOrientation
                menuRoot.minimumWidth = originalMinimumWidth
                originalMenuHeight?.let { height ->
                    menuRoot.layoutParams?.let { params ->
                        params.height = height
                        menuRoot.layoutParams = params
                    }
                }
            }
        }
        nativeRow = null
        extensionRow = null
        if (analysisJob?.isActive != true) scope.cancel()
        MomentsMenu.onDismiss(menuRoot, this)
    }

    private fun dispatch(action: MomentsAction) {
        when (action) {
            MomentsAction.ANALYZE -> analyze()
            MomentsAction.REPLY -> launchReply()
        }
    }

    private fun cloneBackground(source: View?): android.graphics.drawable.Drawable? = runCatching {
        source?.background?.constantState?.newDrawable(activity.resources)?.mutate()
    }.getOrNull()

    private fun analyze() {
        if (dismissed) return
        val card = MomentsMenu.findOrAttachInlineCard(activity, target) ?: run {
            Toast.makeText(activity, "无法在朋友圈正文下方显示分析卡", Toast.LENGTH_LONG).show()
            return
        }
        card.requestAnalysis = { analyze() }
        val token = card.begin()
        val job = scope.launch {
            try {
                val settings = withContext(Dispatchers.IO) {
                    if (ModulePrefs.analysisSettings() == null) ModulePrefs.reload(force = true)
                    ModulePrefs.analysisSettings()
                } ?: error("言外设置尚未连接")
                val mediaEnabled = settings.analysisMediaEnabled && ModulePrefs.analysisMediaEnabled
                val captures = if (target.post.hasPhoto && mediaEnabled) target.images.take(9).mapIndexed { index, image ->
                    runCatching { MediaImage.capture(image) }.onSuccess { uri ->
                        MoodLog.i("MOMENTS_IMAGE_CAPTURED snsId=${target.post.snsId} index=$index bytes=${MediaImage.dataUriBytes(uri)}")
                    }.onFailure { error ->
                        MoodLog.w("MOMENTS_IMAGE_CAPTURE_FAILED snsId=${target.post.snsId} index=$index reason=${error.javaClass.simpleName}")
                    }.getOrNull()
                } else emptyList()
                val unavailable = target.post.hasPhoto && mediaEnabled && captures.count { it != null } < target.post.imageCount
                var input = target.post.analysisInput(captures.firstOrNull(), unavailable, captures, card.scope)
                val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.latestKnownAccount() }
                val key = ReplyContactKey.of(account, target.post.authorUsername)
                if (key != null) {
                    val profile = withContext(Dispatchers.IO) {
                        val background = runCatching { ReplyIdentityBridge.loadBackground(activity, key) }.getOrDefault(ContactBackground())
                        val page = target.post.replyContext(1)
                        val facts = HostMemory.reply(activity, account, page)?.turn?.forReply()?.contextPrefixJson(includeStyle = false)
                            ?.let { raw ->
                                val source = org.json.JSONObject(raw.toString()).optJSONArray("contact_memory") ?: return@let ""
                                val compact = org.json.JSONArray()
                                for (index in 0 until minOf(8, source.length())) {
                                    val fact = source.optJSONObject(index) ?: continue
                                    compact.put(org.json.JSONObject().put("topic", fact.optString("topic").take(80))
                                        .put("text", fact.optString("text").take(240)))
                                }
                                org.json.JSONObject().put("contact_memory", compact).toString()
                            }.orEmpty()
                        val voiceStyle = HostVoiceStyle.read(activity, account, target.post.authorUsername).isNotBlank()
                        Triple(background, facts, voiceStyle)
                    }
                    input = input.copy(background = profile.first, contactProfile = profile.second)
                    card.setProfileBound(profile.first.text.isNotBlank() || profile.second.isNotBlank())
                    MoodLog.i("MOMENTS_PROFILE_BOUND snsId=${target.post.snsId} author=${target.post.authorUsername} " +
                        "talker=${target.post.talker} hasProfile=${profile.first.text.isNotBlank() || profile.second.isNotBlank()} hasVoiceStyle=${profile.third}")
                } else card.setProfileBound(false)
                val result = withContext(Dispatchers.IO) {
                    AnalysisRouter.analyze(input, settings,
                        exchangeLlm = { config, payload -> ReplyHttpClient().request(config, payload) { it } },
                        mediaEnabled = { ModulePrefs.analysisMediaEnabled })
                }
                if (card.updateMood(token, result)) MoodLog.i("MOMENTS_INLINE_RESULT_READY snsId=${target.post.snsId}")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                MoodLog.w("MOMENTS_ANALYSIS_FAILED ${error.javaClass.simpleName}")
                if (card.update(token, "朋友圈分析失败：${error.message ?: "请检查分析模型设置后重试"}")) {
                    MoodLog.i("MOMENTS_INLINE_RESULT_FAILED snsId=${target.post.snsId}")
                }
            }
        }
        analysisJob = job
        card.track(token, job)
        job.invokeOnCompletion { if (dismissed) scope.cancel() }
    }

    private fun render(mood: Mood): String = buildString {
        when {
            target.post.hasPhoto && mood.detail.contains("图片未能读取") -> appendLine("图片未能读取，已改用纯文字分析。")
            target.post.hasPhoto && mood.detail.contains("模型不支持图片") -> appendLine("模型不支持图片，已改用纯文字分析。")
            target.post.hasPhoto && mood.detail.contains("图片分析已关闭") -> appendLine("图片分析已关闭，仅分析文字。")
        }
        appendLine("情绪：${mood.distribution.joinToString("、") { "${it.label} ${it.percent}%" }}")
        AnalysisCardContent.lines(mood, ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings())
            .filterNot { it.emotion || it.label == "智能分析" }
            .forEach { appendLine(it.text) }
    }.trim()

    private fun launchReply() {
        scope.launch {
            val captures = if (target.post.hasPhoto) target.images.take(9).mapIndexed { index, image ->
                runCatching { MediaImage.capture(image) }.onSuccess { uri ->
                    MoodLog.i("MOMENTS_IMAGE_CAPTURED snsId=${target.post.snsId} index=$index bytes=${MediaImage.dataUriBytes(uri)}")
                }.onFailure { error ->
                    MoodLog.w("MOMENTS_IMAGE_CAPTURE_FAILED snsId=${target.post.snsId} index=$index reason=${error.javaClass.simpleName}")
                }.getOrNull()
            } else emptyList()
            val available = captures.filterNotNull()
            val context = target.post.replyContext(historyLimit, available.firstOrNull(), available)
            val host = withContext(Dispatchers.Main.immediate) {
                MessageSniffer.suggestMomentsReply(context, identity, historyLimit)
            }
            if (host) dismiss()
            else if (!dismissed) {
                Toast.makeText(activity, "帮我回面板暂不可用，请在微信中重试。", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showParameters() {
        val theme = ReplyTheme(activity)
        val panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(4)) }
        panel.addView(theme.label("修改后立即用于本条朋友圈", 12f, theme.muted), LinearLayout.LayoutParams(-1, -2))
        fun action(label: String, onClick: () -> Unit) {
            val row = TextView(activity).apply {
                text = label; textSize = 14f; setTextColor(theme.ink); gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48); setPadding(dp(12), 0, dp(12), 0)
                background = theme.shape(if (dark) 0x332F3B40 else 0x55FFFFFF, 12)
                setOnClickListener { onClick() }
            }
            panel.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(3), 0, dp(3)) })
        }
        fun effortRow(control: dev.jev.wechatmood.core.ThinkingEffortControl) {
            lateinit var row: TextView
            row = TextView(activity).apply {
                text = control.label; textSize = 14f; setTextColor(theme.ink); gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48); setPadding(dp(12), 0, dp(12), 0); background = theme.shape(if (dark) 0x332F3B40 else 0x55FFFFFF, 12)
                setOnClickListener {
                    if (control.saving) return@setOnClickListener
                    PopupMenu(activity, this).apply {
                        ThinkingEffort.entries.forEach { menu.add(0, it.ordinal, it.ordinal, it.label) }
                        setOnMenuItemClickListener { item ->
                            val selected = ThinkingEffort.entries.getOrNull(item.itemId) ?: return@setOnMenuItemClickListener false
                            scope.launch { control.select(selected) { row.text = control.label }; row.text = control.label }
                            true
                        }
                        show()
                    }
                }
            }
            panel.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(3), 0, dp(3)) })
        }
        effortRow(analysisEffort); effortRow(replyEffort); effortRow(memoryEffort)
        action("回复条数：${variantCount()} 条") {
            PopupMenu(activity, panel.getChildAt(3)).apply {
                listOf(1, 2, 3, 5).forEach { menu.add(0, it, it, "$it 条") }
                setOnMenuItemClickListener { item ->
                    prefs.edit().putInt(ReplySettings.KEY_VARIANT_COUNT, ReplySettings.variantsOf(item.itemId)).apply()
                    ModulePrefs.reload(force = true); showParameters(); true
                }; show()
            }
        }
        action("身份角色：${identity.relationship.displayLabel(identity.customText)}") { chooseIdentity() }
        action("最近历史条数：$historyLimit") {
            val options = (ReplyHistorySelection.OPTIONS + ReplyHistoryLimit.DEFAULT).distinct().sorted()
            AppDialog.builder(activity).setTitle("最近历史条数").setItems(options.map(Int::toString).toTypedArray()) { _, index ->
                historyLimit = options[index]; showParameters()
            }.setNegativeButton("取消", null).show()
        }
        action(knowledgeLabel) { chooseKnowledge() }
        val scroll = ScrollView(activity).apply { addView(panel) }
        AppDialog.builder(activity).setTitle("朋友圈参数设置")
            .setView(scroll)
            .setNegativeButton("完成", null).show()
    }

    private fun chooseIdentity() {
        val choices = ReplyRelationship.entries.filter { it != ReplyRelationship.UNSPECIFIED }
        AppDialog.builder(activity).setTitle("选择身份角色")
            .setItems(choices.map { it.displayLabel() }.toTypedArray()) { _, index ->
                val picked = choices[index]
                if (picked == ReplyRelationship.OTHER) {
                    val input = EditText(activity).apply { hint = "例如：多年同事"; filters = arrayOf(android.text.InputFilter.LengthFilter(ReplyRelationship.MAX_CUSTOM_LENGTH)) }
                    AppDialog.builder(activity).setTitle("自定义身份").setView(input)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("保存") { _, _ -> identity = ReplyIdentitySetting(picked, input.text.toString()); showParameters() }
                        .show()
                } else { identity = ReplyIdentitySetting(picked); showParameters() }
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseKnowledge() {
        scope.launch {
            try {
                val current = withContext(Dispatchers.IO) { KnowledgeModeProvider.getGlobal(activity) }
                val options = ReplyKnowledgeMode.entries
                AppDialog.builder(activity).setTitle("知识库")
                    .setItems(options.map { it.label }.toTypedArray()) { _, index -> scope.launch {
                        try {
                            val selected = withContext(Dispatchers.IO) { KnowledgeModeProvider.putGlobal(activity, options[index]) }
                            knowledgeLabel = "知识库：${selected.label}"
                            showParameters()
                        } catch (error: Exception) { MoodLog.w("MOMENTS_KNOWLEDGE_SAVE_FAILED ${error.javaClass.simpleName}") }
                    } }.setNegativeButton("取消", null).show()
                knowledgeLabel = "知识库：${current.label}"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { MoodLog.w("MOMENTS_KNOWLEDGE_READ_FAILED ${error.javaClass.simpleName}") }
        }
    }

    private fun variantCount() = ReplySettings.variantsOf(prefs.getInt(ReplySettings.KEY_VARIANT_COUNT, ReplySettings.DEFAULT_VARIANTS))
    private fun dp(value: Int) = (value * density).toInt()
}
