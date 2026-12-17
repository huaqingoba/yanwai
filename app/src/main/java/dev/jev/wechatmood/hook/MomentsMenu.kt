package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.core.view.WindowCompat
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.analysis.AnalysisRouter
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.*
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
        val image: View?, val post: MomentsContext)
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
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        menu.measure(unspecified, unspecified)
        val density = menu.resources.displayMetrics.density
        val popupHeight = menu.measuredHeight
        val anchorHeight = anchor.height
        val xOffset = -menu.measuredWidth - (4 * density).toInt()
        val yOffset = -(popupHeight + anchorHeight) / 2
        val popup = panel.popup
        menu.requestLayout()
        panel.root.requestLayout()
        if (popup != null) {
            popup.update(anchor, xOffset, yOffset, ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            MoodLog.i(
                "MOMENTS_POPUP_RESIZED source=${panel.source.logName} width=${menu.measuredWidth} " +
                    "height=$popupHeight anchorHeight=$anchorHeight popup=true",
            )
        } else {
            panel.root.invalidate()
            MoodLog.i(
                "MOMENTS_POPUP_RESIZED source=${panel.source.logName} width=${menu.measuredWidth} " +
                    "height=$popupHeight anchorHeight=$anchorHeight popup=false requestLayout=true",
            )
        }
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
        val image = MediaImage.imageViewIn(row, wholeRow = true)
            ?: anchor.takeIf { it is android.widget.ImageView }
        val type = (invokeNoArg(snsInfo, "getTypeFlag") as? Number)?.toInt()
        val hasPhoto = image != null || type == 2
        val time = ((invokeNoArg(snsInfo, "getCreateTime") as? Number)?.toLong() ?: 0L) * 1000L
        val comments = visibleComments(row, author, body)
        val post = MomentsContext(snsId, author, body, comments, time, hasPhoto)
        return BoundTarget(activity, anchor, row, image, post)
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

internal class MomentsActionCard(
    private val activity: Activity,
    private val target: MomentsMenu.BoundTarget,
    private val menuRoot: LinearLayout,
) {
    private val density = activity.resources.displayMetrics.density
    private val dark = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val analysisDialog = Dialog(activity)
    private val text = TextView(activity)
    private val extensionViews = mutableListOf<View>()
    private var resultDialogBuilt = false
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
        val commentCell = menuRoot.findViewById<View>(0x7f0a02f8)
        val commentLabel = menuRoot.findViewById<TextView>(0x7f0a02f9)
        val dividerTemplate = menuRoot.findViewById<View>(0x7f0a1a47)
        val height = commentCell?.layoutParams?.height?.takeIf { it > 0 } ?: dp(42)
        val dividerWidth = dividerTemplate?.layoutParams?.width?.takeIf { it > 0 } ?: dp(1)
        val dividerHeight = dividerTemplate?.layoutParams?.height?.takeIf { it > 0 } ?: dp(18)
        val textColor = commentLabel?.currentTextColor ?: if (dark) Color.WHITE else 0xFF343A40.toInt()

        MOMENTS_ACTION_OPTIONS.forEach { option ->
            val divider = View(activity).apply {
                background = cloneBackground(dividerTemplate) ?: ColorDrawable(if (dark) 0x557A8588 else 0x44384044)
                isClickable = false
                isFocusable = false
            }
            menuRoot.addView(divider, LinearLayout.LayoutParams(dividerWidth, dividerHeight).apply {
                gravity = Gravity.CENTER_VERTICAL
            })
            extensionViews += divider

            val button = TextView(activity).apply {
                text = option.label
                textSize = 8.5f
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                setTextColor(textColor)
                minWidth = dp(28)
                background = cloneBackground(commentCell)
                isClickable = true
                isFocusable = true
                setOnClickListener { dispatch(option.action) }
            }
            menuRoot.addView(button, LinearLayout.LayoutParams(-2, height))
            extensionViews += button
        }
        menuRoot.addOnAttachStateChangeListener(detachListener)
    }

    fun dismiss() {
        if (dismissed) return
        dismissed = true
        menuRoot.removeOnAttachStateChangeListener(detachListener)
        extensionViews.forEach { view -> (view.parent as? ViewGroup)?.removeView(view) }
        extensionViews.clear()
        if (analysisDialog.isShowing) analysisDialog.dismiss()
        scope.cancel()
        MomentsMenu.onDismiss(menuRoot, this)
    }

    private fun dispatch(action: MomentsAction) {
        when (action) {
            MomentsAction.ANALYZE -> analyze()
            MomentsAction.REPLY -> launchReply()
            MomentsAction.PARAMETERS -> showParameters()
            MomentsAction.CLOSE -> dismiss()
        }
    }

    private fun cloneBackground(source: View?): android.graphics.drawable.Drawable? = runCatching {
        source?.background?.constantState?.newDrawable(activity.resources)?.mutate()
    }.getOrNull()

    private fun showAnalysisDialog() {
        if (!resultDialogBuilt) {
            val theme = ReplyTheme(activity)
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(16), dp(18), dp(14))
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(if (dark) 0xE824292D.toInt() else 0xEAF8F9FA.toInt())
                    setStroke(dp(1), if (dark) 0x557A8588 else 0x44FFFFFF)
                }
                elevation = dp(18).toFloat()
            }
            content.addView(theme.label("朋友圈 · ${target.post.author}", 16f, theme.ink, bold = true),
                LinearLayout.LayoutParams(-1, -2))
            text.textSize = 13f
            text.setTextColor(theme.ink)
            text.setLineSpacing(dp(3).toFloat(), 1f)
            text.setPadding(dp(4), dp(10), dp(4), dp(2))
            text.setTextIsSelectable(true)
            content.addView(ScrollView(activity).apply { addView(text) },
                LinearLayout.LayoutParams(-1, -2))
            content.addView(theme.label("完成", 14f, theme.ink, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setOnClickListener { analysisDialog.dismiss() }
            }, LinearLayout.LayoutParams(-1, -2))
            analysisDialog.setContentView(content)
            resultDialogBuilt = true
        }
        analysisDialog.show()
        analysisDialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.12f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            if (Build.VERSION.SDK_INT >= 31) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                setBackgroundBlurRadius(dp(28))
            }
            val width = minOf(dp(340), (activity.resources.displayMetrics.widthPixels * .88f).toInt())
            attributes = attributes.apply { gravity = Gravity.CENTER; this.width = width; height = -2 }
            WindowCompat.setDecorFitsSystemWindows(this, true)
            setLayout(width, -2)
        }
    }

    private fun analyze() {
        if (dismissed) return
        showAnalysisDialog()
        text.text = "正在读取朋友圈文字与配图…"
        scope.launch {
            try {
                val settings = withContext(Dispatchers.IO) {
                    if (ModulePrefs.analysisSettings() == null) ModulePrefs.reload(force = true)
                    ModulePrefs.analysisSettings()
                } ?: error("言外设置尚未连接")
                val mediaEnabled = settings.analysisMediaEnabled && ModulePrefs.analysisMediaEnabled
                val capture = if (target.post.hasPhoto && mediaEnabled) runCatching {
                    target.image?.let { MediaImage.capture(it) }
                } else Result.success(null)
                val uri = capture.getOrNull()
                val unavailable = target.post.hasPhoto && mediaEnabled && (uri == null || capture.isFailure)
                val input = target.post.analysisInput(uri, unavailable)
                val result = withContext(Dispatchers.IO) {
                    AnalysisRouter.analyze(input, settings,
                        exchangeLlm = { config, payload -> ReplyHttpClient().request(config, payload) { it } },
                        mediaEnabled = { ModulePrefs.analysisMediaEnabled })
                }
                if (analysisDialog.isShowing) text.text = render(result)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                MoodLog.w("MOMENTS_ANALYSIS_FAILED ${error.javaClass.simpleName}")
                if (analysisDialog.isShowing) text.text = "朋友圈分析失败：${error.message ?: "请检查分析模型设置后重试"}"
            }
        }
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
            val uri = if (target.post.hasPhoto) target.image?.let { runCatching { MediaImage.capture(it) }.getOrNull() } else null
            val context = target.post.replyContext(historyLimit, uri)
            val host = withContext(Dispatchers.Main.immediate) { MessageSniffer.suggestMomentsReply(context, identity, historyLimit) }
            if (host) dismiss()
            else if (!dismissed) {
                showAnalysisDialog()
                text.text = "帮我回面板暂不可用，请在微信中重试。"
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
