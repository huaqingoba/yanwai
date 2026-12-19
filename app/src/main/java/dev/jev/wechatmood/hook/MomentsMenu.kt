package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.ScaleAnimation
import android.graphics.Rect
import android.widget.*
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.analysis.AnalysisRouter
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.memory.HostMemory
import dev.jev.wechatmood.memory.HostVoiceStyle
import dev.jev.wechatmood.glass.LiquidGlass
import dev.jev.wechatmood.glass.LiquidGlassDrawable
import kotlinx.coroutines.*
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/** Add target-bound Yanwai actions to WeChat's native Moments Like/Comment pop-up. */
internal object MomentsMenu {
    internal enum class HookKind { LEGACY, IMPROVE, DETAIL }
    internal data class HookPoint(val method: Method, val kind: HookKind)
    internal data class BoundTarget(val activity: Activity, val anchor: View, val row: View,
        val image: View?, val images: List<View>, val post: MomentsContext,
        val popupAnchor: MomentsPopupLayout.AnchorSnapshot? = null)
    private val attached = Collections.synchronizedMap(WeakHashMap<ViewGroup, MomentsActionCard>())
    private data class DetailOverlay(
        val parent: ViewGroup,
        val wrapper: DetailOverlayFrameLayout,
        val originalIndex: Int,
        val originalLayoutParams: ViewGroup.LayoutParams,
        val originalMenuId: Int,
        val originalClipping: List<Triple<ViewGroup, Boolean, Boolean>>,
        val openingAnimationCaptured: Boolean,
    )

    /** A host that can restore a ViewGroup child detached while its parent stays attached. */
    private class DetailOverlayFrameLayout(context: Context) : FrameLayout(context) {
        fun reattachNativeMenu(menu: View): Boolean {
            if (menu.parent !== this || visibility != View.VISIBLE || menu.visibility != View.VISIBLE ||
                !isAttachedToWindow) return false
            if (menu.isAttachedToWindow) return true

            val params = menu.layoutParams ?: FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            val index = indexOfChild(menu)
            if (index >= 0) {
                removeViewAt(index)
                addView(menu, index, params)
            } else {
                // detachViewFromParent keeps the parent pointer but removes the child from the
                // active child array. Reuse Android's matching attach path to avoid a duplicate.
                attachViewToParent(menu, 0, params)
            }
            requestLayout()
            invalidate()
            return menu.isAttachedToWindow
        }
    }

    private val detailOverlays = Collections.synchronizedMap(WeakHashMap<LinearLayout, DetailOverlay>())

    private const val TARGET_EXTRA = "dev.jev.wechatmood.moments.target"
    private const val CLOSE_EXTRA = "dev.jev.wechatmood.moments.close"
    private const val CLOSE_ANCHOR_EXTRA = "dev.jev.wechatmood.moments.close.anchor"
    internal const val DETAIL_CLICK_CLASS_NAME = "com.tencent.mm.plugin.sns.ui.SnsCommentDetailUI\$64"
    internal const val DETAIL_MENU_FIELD_NAME = "t"
    private const val DETAIL_ANCHOR_ID = 0x7f0a0348
    private const val DETAIL_OVERLAY_TAG = "dev.jev.wechatmood.moments.detail.overlay"
    private const val MENU_ROOT_ID = 0x7f0a02e9
    private const val LIKE_LABEL_ID = 0x7f0a031f
    private const val IMPROVE_UTIL_CLASS = "com.tencent.mm.plugin.sns.ui.improve.util.ImproveInteractionUtil"
    private const val IMPROVE_OBFUSCATED_UTIL_CLASS = "mk4.w"
    internal const val IMPROVE_POPUP_FIELD_NAME = "d"
    internal const val WINDOW_MANAGER_GLOBAL_CLASS = "android.view.WindowManagerGlobal"
    internal const val WINDOW_MANAGER_GLOBAL_VIEWS_FIELD = "mViews"
    internal val IMPROVE_POPUP_CLASS_CANDIDATES = listOf(IMPROVE_UTIL_CLASS, IMPROVE_OBFUSCATED_UTIL_CLASS)
    internal val IMPROVE_PANEL_RESOLUTION_SOURCES = listOf("utilityField", "windowManagerGlobal")
    internal val DETAIL_PANEL_RESOLUTION_SOURCES = listOf(
        "anchorViewTree", "anchorParentTree", "activityField", "activityViewTree", "windowManagerGlobal",
    )
    internal val IMPROVE_PANEL_MARKER_IDS = listOf(MENU_ROOT_ID, LIKE_LABEL_ID,
        MomentsNativeMenuLayouts.timeline.commentLabel, MomentsNativeMenuLayouts.detail.commentLabel)

    internal data class NativeMenuViews(
        val layout: MomentsNativeMenuIds,
        val likeCell: LinearLayout,
        val likeIcon: ImageView,
        val likeLabel: TextView,
        val commentCell: LinearLayout,
        val commentIcon: ImageView,
        val commentLabel: TextView,
        val divider: ImageView,
    )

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

    private data class WindowManagerViewsLookup(
        val roots: List<View>,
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
            locateDetailHook(loader)?.let(::add)
        }.distinctBy { it.method }
        if (points.none { it.kind == HookKind.IMPROVE }) {
            MoodLog.w("MOMENTS_LOCATE_IMPROVE_UNAVAILABLE ImproveInteractionClick.click(View) 未定位")
        }
        resolveImprovePopupField(bridge, loader)
        if (points.isEmpty()) MoodLog.w("MOMENTS_LOCATE_NO_MATCH 微信朋友圈赞/评论浮条入口无匹配")
        points
    }.onFailure { MoodLog.w("MOMENTS_LOCATE_FAILED ${it.javaClass.simpleName}") }
        .getOrDefault(emptyList())
        .also(::reportLocateHealth)

    private fun reportLocateHealth(points: List<HookPoint>) {
        fun report(kind: HookKind, key: String, fallbackMethod: String) {
            val matches = points.filter { it.kind == kind }
            HookHealth.record(
                key,
                matches.isNotEmpty(),
                if (matches.isEmpty()) "未命中，未找到可定位方法" else "LOCATE_MATCH ${matches.size} 个候选",
                matches.joinToString("\n") { it.method.toGenericString() }.ifBlank { fallbackMethod },
            )
        }
        report(HookKind.IMPROVE, HookHealth.KEY_MOMENTS_IMPROVE, "gk4.j0.a(View) / ImproveInteractionUtil")
        report(HookKind.LEGACY, HookHealth.KEY_MOMENTS_LEGACY, "az.a(View)")
        report(HookKind.DETAIL, HookHealth.KEY_MOMENTS_DETAIL, "$DETAIL_CLICK_CLASS_NAME.onClick(View)")
        HookHealth.record(
            HookHealth.KEY_MOMENTS_POPUP_FIELD,
            improvePopupField != null,
            if (improvePopupField == null) "未命中，Popup 字段 d 未解析" else
                "LOCATE_MATCH；已读到字段 ${improvePopupField?.declaringClass?.name}.$IMPROVE_POPUP_FIELD_NAME",
            "mk4.w.$IMPROVE_POPUP_FIELD_NAME / IMPROVE_POPUP_FIELD_NAME",
        )
    }

    internal fun isTargetMethod(method: Method, kind: HookKind): Boolean {
        if (kind == HookKind.DETAIL) return isDetailTargetMethod(method)
        if (method.name != "a" || !method.parameterTypes.contentEquals(arrayOf(View::class.java))) return false
        return when (kind) {
            HookKind.LEGACY -> method.returnType == Boolean::class.javaPrimitiveType &&
                method.declaringClass.name.startsWith("com.tencent.mm.plugin.sns.ui.")
            // The Improve method is found with all three identifying DexKit strings above.
            HookKind.IMPROVE -> method.returnType == Void.TYPE
            HookKind.DETAIL -> false
        }
    }

    internal fun isDetailTargetMethod(method: Method): Boolean =
        method.name == "onClick" && method.parameterTypes.contentEquals(arrayOf(View::class.java)) &&
            method.declaringClass.name == DETAIL_CLICK_CLASS_NAME

    private fun locateDetailHook(loader: ClassLoader): HookPoint? = runCatching {
        val type = Class.forName(DETAIL_CLICK_CLASS_NAME, false, loader)
        type.declaredMethods.firstOrNull(::isDetailTargetMethod)?.let { HookPoint(it, HookKind.DETAIL) }
    }.onFailure {
        MoodLog.w("MOMENTS_DETAIL_LOCATE_FAILED class=$DETAIL_CLICK_CLASS_NAME ${it.javaClass.simpleName}")
    }.getOrNull()?.also {
        MoodLog.i("MOMENTS_DETAIL_LOCATE_MATCH ${it.method.toGenericString()}")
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
            reportInstallHealth(emptyList(), emptySet())
            return
        }
        var installed = 0
        val installedKinds = mutableSetOf<HookKind>()
        points.distinctBy { it.method }.forEach { point ->
            val method = point.method
            runCatching {
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            MoodLog.i("MOMENTS_CLICK_ENTER kind=${point.kind} owner=${method.declaringClass.name}")
                            val clickedView = param.args.firstOrNull() as? View
                            if (clickedView == null) {
                                MoodLog.w("MOMENTS_ANCHOR_UNRESOLVED kind=${point.kind} expected=View")
                                return
                            }
                            val activity = runCatching { clickedView.context.activityOrNull() }.getOrNull()
                            val anchor = if (point.kind == HookKind.DETAIL && activity != null) {
                                resolveDetailAnchor(activity, clickedView)
                            } else clickedView
                            if (activity == null) {
                                MoodLog.w("MOMENTS_ACTIVITY_UNRESOLVED kind=${point.kind} context=${clickedView.context.javaClass.name}")
                                return
                            }
                            val currentPopup = popupWindow(param.thisObject, point.kind)
                            val currentPanel = if (point.kind == HookKind.IMPROVE) {
                                lookupImprovePanel(anchor).panel
                            } else null
                            val currentDetailMenu = if (point.kind == HookKind.DETAIL) {
                                detailMenuRoot(activity, anchor)
                            } else null
                            val isShowing = runCatching {
                                currentPopup?.isShowing == true || currentPanel?.root?.isShown == true ||
                                    currentDetailMenu?.let(::detailMenuIsShowing) == true
                            }.getOrDefault(false)
                            if (point.kind == HookKind.IMPROVE && improvePopupClosesCurrent(isShowing)) {
                                param.setObjectExtra(CLOSE_EXTRA, true)
                                MoodLog.i("MOMENTS_IMPROVE_DISMISS_REQUEST popupShowing=true anchor=${anchor.javaClass.name}")
                                return
                            }
                            if (point.kind == HookKind.DETAIL && isShowing) {
                                param.setObjectExtra(CLOSE_EXTRA, true)
                                param.setObjectExtra(CLOSE_ANCHOR_EXTRA, anchor)
                                MoodLog.i("MOMENTS_DETAIL_DISMISS_REQUEST kind=DETAIL anchor=${anchor.javaClass.name}")
                                return
                            }
                            val snsActivity = activity.javaClass.name.contains("plugin.sns.ui")
                            MoodLog.i("MOMENTS_ACTIVITY kind=${point.kind} class=${activity.javaClass.name} pluginSnsUi=$snsActivity")
                            val preferredInfo = when (point.kind) {
                                HookKind.IMPROVE -> improveSnsInfo(param.thisObject)
                                HookKind.DETAIL -> detailSnsInfo(param.thisObject, activity)
                                HookKind.LEGACY -> null
                            }
                            if (point.kind == HookKind.IMPROVE && preferredInfo == null) {
                                MoodLog.w("MOMENTS_IMPROVE_SNSINFO_UNRESOLVED click=${param.thisObject.javaClass.name} tryingAnchorTags=true")
                            }
                            if (point.kind == HookKind.DETAIL && preferredInfo == null) {
                                MoodLog.w("MOMENTS_DETAIL_SNSINFO_UNRESOLVED click=${param.thisObject.javaClass.name} tryingActivityFields=true")
                            }
                            val bound = runCatching { bindTarget(activity, param.thisObject, anchor, preferredInfo, point.kind) }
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
                                val closeAnchor = param.getObjectExtra(CLOSE_ANCHOR_EXTRA) as? View
                                clearCurrentCard(param.thisObject, point.kind, closeAnchor)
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
                            val detailMenu = if (point.kind == HookKind.DETAIL) {
                                detailMenuRoot(bound.activity, bound.anchor)?.takeIf { nativeMenuViews(it) != null }
                            } else null
                            var content = when (point.kind) {
                                HookKind.IMPROVE -> panel?.root
                                HookKind.DETAIL -> detailMenu?.let { menu ->
                                    runCatching { attachDetailOverlay(menu).wrapper }.onFailure {
                                        MoodLog.w("MOMENTS_DETAIL_OVERLAY_FAILED kind=DETAIL ${it.javaClass.simpleName}")
                                    }.getOrNull()
                                }
                                HookKind.LEGACY -> commentPopup(param.thisObject)
                            }
                            if (content == null) {
                                MoodLog.w("MOMENTS_POPUP_CONTENT_UNRESOLVED kind=${point.kind} nativePopupOrContent=null")
                                return
                            }
                            val menu = detailMenu ?: nativeMenuRoot(content)
                            if (menu == null) {
                                MoodLog.w("MOMENTS_ACTION_ROOT_UNRESOLVED kind=${point.kind} 原生赞/评论条目未识别，保留微信原生行为")
                                return
                            }
                            attached[menu]?.let { existing ->
                                if (existing.postId == bound.post.snsId && existing.isAttached()) {
                                    existing.refresh(bound)
                                    existing.show() // Recheck/reposition on every host show, even for a reused root.
                                    if (point.kind == HookKind.IMPROVE) runCatching {
                                        resizeImprovePanel(requireNotNull(panel), bound.anchor, menu, existing)
                                    }.onFailure {
                                        MoodLog.w("MOMENTS_POPUP_RESIZE_FAILED source=${panel?.source?.logName} reused=true ${it.javaClass.simpleName}")
                                    }
                                    MoodLog.i("MOMENTS_ACTIONS_ATTACHED kind=${point.kind} snsId=${bound.post.snsId} " +
                                        "nativeActions=2 extensionActions=${MOMENTS_ACTION_OPTIONS.size} reused=true")
                                    if (point.kind == HookKind.DETAIL) {
                                        MoodLog.i("MOMENTS_DETAIL_MENU_OPEN kind=DETAIL snsId=${bound.post.snsId} " +
                                            "anchorId=${bound.anchor.id} reused=true nativeActionsPreserved=true")
                                    }
                                    return
                                }
                                existing.dismissImmediately()
                                if (point.kind == HookKind.DETAIL) {
                                    content = runCatching { attachDetailOverlay(menu).wrapper }.getOrElse {
                                        MoodLog.w("MOMENTS_DETAIL_OVERLAY_REATTACH_FAILED ${it.javaClass.simpleName}")
                                        return
                                    }
                                }
                            }
                            val activeContent = content ?: return
                            val card = MomentsActionCard(
                                bound.activity,
                                bound,
                                menu,
                                activeContent,
                                improvePopup = point.kind == HookKind.IMPROVE,
                                detailPopup = point.kind == HookKind.DETAIL,
                                afterDismiss = if (point.kind == HookKind.DETAIL) {
                                    { removeDetailOverlay(menu) }
                                } else null,
                            )
                            attached[menu] = card
                            runCatching { card.show() }.onFailure {
                                card.dismissImmediately()
                                MoodLog.e("MOMENTS_CARD_FAILED kind=${point.kind} 原生赞/评论背板扩展失败，原生选项未拦截", it)
                                return
                            }
                            if (point.kind == HookKind.IMPROVE) {
                                runCatching {
                                    resizeImprovePanel(requireNotNull(panel), bound.anchor, menu, card)
                                }.onFailure {
                                    MoodLog.w("MOMENTS_POPUP_RESIZE_FAILED source=${panel?.source?.logName} ${it.javaClass.simpleName}")
                                }
                            }
                            MoodLog.i("MOMENTS_ACTIONS_ATTACHED kind=${point.kind} snsId=${bound.post.snsId} nativeActions=2 extensionActions=${MOMENTS_ACTION_OPTIONS.size}")
                            if (point.kind == HookKind.DETAIL) {
                                MoodLog.i("MOMENTS_DETAIL_MENU_OPEN kind=DETAIL snsId=${bound.post.snsId} " +
                                    "anchorId=${bound.anchor.id} wrapper=${activeContent.javaClass.name} nativeActionsPreserved=true")
                            }
                        } catch (error: Throwable) {
                            runCatching { MoodLog.e("MOMENTS_HOOK_CALLBACK_FAILED_AFTER kind=${point.kind} 已保留微信原生赞/评论", error) }
                        }
                    }
                })
                installed++
                installedKinds += point.kind
            }.onFailure { MoodLog.w("MOMENTS_HOOK_SKIPPED kind=${point.kind} ${it.javaClass.simpleName}") }
        }
        reportInstallHealth(points, installedKinds)
        if (installed > 0) MoodLog.i("MOMENTS_HOOK_READY 朋友圈原生赞/评论浮条已连接 methods=$installed")
    }

    private fun reportInstallHealth(points: List<HookPoint>, installedKinds: Set<HookKind>) {
        fun report(kind: HookKind, key: String, fallbackMethod: String) {
            val matches = points.filter { it.kind == kind }
            val installed = matches.isNotEmpty() && installedKinds.contains(kind)
            HookHealth.record(
                key,
                installed,
                when {
                    installed -> "LOCATE_MATCH；hook 已安装 methods=${matches.size}"
                    matches.isNotEmpty() -> "LOCATE_MATCH；hook 安装失败"
                    else -> "未命中；hook 未安装"
                },
                matches.joinToString("\n") { it.method.toGenericString() }.ifBlank { fallbackMethod },
            )
        }
        report(HookKind.IMPROVE, HookHealth.KEY_MOMENTS_IMPROVE, "gk4.j0.a(View) / ImproveInteractionUtil")
        report(HookKind.LEGACY, HookHealth.KEY_MOMENTS_LEGACY, "az.a(View)")
        report(HookKind.DETAIL, HookHealth.KEY_MOMENTS_DETAIL, "$DETAIL_CLICK_CLASS_NAME.onClick(View)")
    }

    private fun clearCurrentCard(listener: Any, kind: HookKind, anchor: View? = null) {
        val panelLookup = if (kind == HookKind.IMPROVE) lookupImprovePanel() else null
        val panel = panelLookup?.panel
        val popup = panel?.popup ?: popupWindow(listener, kind)
        val detailMenu = if (kind == HookKind.DETAIL) detailActivity(listener)?.let { detailMenuRoot(it, anchor) } else null
        val content = when (kind) {
            HookKind.IMPROVE -> panel?.root
            HookKind.DETAIL -> detailMenu?.let { detailOverlays[it]?.wrapper ?: it.parent as? ViewGroup }
            HookKind.LEGACY -> commentPopup(listener)
        }
        val menu = if (kind == HookKind.DETAIL) detailMenu else content?.let(::nativeMenuRoot)
        val card = menu?.let { attached[it] }
        if (menu == null || card == null) {
            MoodLog.i(
                "MOMENTS_DISMISS_CLEANUP_EMPTY kind=$kind popupResolved=${popup != null} " +
                    "rootResolved=${menu != null} source=${panel?.source?.logName ?: "none"} " +
                    "reason=${panelLookup?.failure ?: "notRequested"}",
            )
            if (kind == HookKind.DETAIL) MoodLog.i("MOMENTS_DETAIL_MENU_DISMISS kind=DETAIL restored=false cardMissing=true")
            return
        }
        if (card.dismissAfterNativeClose()) {
            MoodLog.i("MOMENTS_DISMISS_CLEANUP_DONE kind=$kind snsId=${card.postId} nativeActionsPreserved=true")
        } else {
            MoodLog.i("MOMENTS_DISMISS_CLEANUP_DEFERRED kind=$kind snsId=${card.postId} " +
                "nativeStyleHeldUntilHidden=true popupResolved=${popup != null}")
        }
    }

    private fun attachDetailOverlay(menu: LinearLayout): DetailOverlay {
        detailOverlays[menu]?.let { existing ->
            if (existing.wrapper.parent === existing.parent) return existing
            detailOverlays.remove(menu)
        }
        val parent = menu.parent as? ViewGroup ?: error("Detail native menu has no ViewGroup parent")
        val params = menu.layoutParams ?: error("Detail native menu has no layout params")
        val index = parent.indexOfChild(menu).takeIf { it >= 0 } ?: error("Detail native menu is not a parent child")
        val clipping = generateSequence(parent as ViewGroup?) { it.parent as? ViewGroup }
            .map { Triple(it, it.clipChildren, it.clipToPadding) }.toList()
        val originalMenuId = menu.id
        val nativeOpeningAnimation = menu.animation as? ScaleAnimation
        val nativeAnimationType = nativeOpeningAnimation?.javaClass?.name ?: "none"
        val nativeViews = nativeMenuViews(menu)
        val nativeHeight = menu.height.takeIf { it > 0 }
            ?: menu.measuredHeight.takeIf { it > 0 }
            ?: nativeViews?.commentCell?.height?.takeIf { it > 0 }
            ?: nativeViews?.commentCell?.measuredHeight?.takeIf { it > 0 }
            ?: params.height.takeIf { it > 0 }
            ?: ViewGroup.LayoutParams.WRAP_CONTENT
        val nativeWidth = menu.width.takeIf { it > 0 }
            ?: menu.measuredWidth.takeIf { it > 0 }
            ?: params.width.takeIf { it > 0 }
            ?: ViewGroup.LayoutParams.MATCH_PARENT
        val extensionHeight = nativeViews?.commentCell?.let { cell ->
            cell.height.takeIf { it > 0 } ?: cell.measuredHeight.takeIf { it > 0 }
        } ?: nativeHeight.takeIf { it > 0 }
        val initialOverlayHeight = MomentsPopupLayout.twoRowHeight(nativeHeight, extensionHeight ?: 0,
            dpForMenu(menu, MomentsGlassBarLayout.ROW_GAP_DP)) ?: ViewGroup.LayoutParams.WRAP_CONTENT
        val overlayParams = copyLayoutParams(parent, params).apply { height = initialOverlayHeight }
        val wrapper = DetailOverlayFrameLayout(menu.context).apply {
            // Keep sibling RelativeLayout rules targeting the original menu id functional.
            id = originalMenuId
            tag = DETAIL_OVERLAY_TAG
            background = ColorDrawable(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            isClickable = false
            elevation = 0f
        }
        // Do not let a parent LayoutTransition retain the removed native menu as a disappearing
        // child. Reparenting that same View while its old transition is active can detach it from
        // the new wrapper when the old animation completes, and can briefly draw a second row.
        val parentLayoutTransition = parent.layoutTransition
        if (parentLayoutTransition != null) parent.layoutTransition = null
        try {
            menu.clearAnimation()
            parent.removeViewAt(index)
            parent.addView(wrapper, index, overlayParams)
            menu.id = View.NO_ID
            wrapper.addView(menu, FrameLayout.LayoutParams(
                nativeWidth,
                nativeHeight,
                Gravity.TOP or Gravity.START,
            ))
        } finally {
            parent.layoutTransition = parentLayoutTransition
        }
        clipping.forEach { (view, _, _) ->
            view.clipChildren = false
            view.clipToPadding = false
        }
        val state = DetailOverlay(parent, wrapper, index, params, originalMenuId, clipping,
            nativeOpeningAnimation != null)
        detailOverlays[menu] = state
        MoodLog.i("MOMENTS_DETAIL_OVERLAY_ATTACHED kind=DETAIL menu=${menu.javaClass.name} " +
            "parent=${parent.javaClass.name} index=$index anchorRulesPreserved=true " +
            "nativeAnimationType=$nativeAnimationType nativeAnimationCaptured=${nativeOpeningAnimation != null} " +
            "nativeAnimationClearedBeforeReparent=true " +
            "layoutTransitionSuppressed=${parentLayoutTransition != null} " +
            "layoutTransition=${parentLayoutTransition?.javaClass?.name ?: "none"}")
        return state
    }

    private fun dpForMenu(menu: View, value: Int): Int =
        (value * menu.resources.displayMetrics.density).toInt().coerceAtLeast(0)

    private fun copyLayoutParams(parent: ViewGroup, params: ViewGroup.LayoutParams): ViewGroup.LayoutParams = when (parent) {
        is FrameLayout -> FrameLayout.LayoutParams(params)
        is android.widget.RelativeLayout -> {
            // The ViewGroup.LayoutParams overload drops RelativeLayout rules. Preserve the
            // native bottom/start-of-anchor slot so both rows stay inside the header bounds.
            val relative = params as? android.widget.RelativeLayout.LayoutParams
                ?: error("RelativeLayout child has no RelativeLayout.LayoutParams")
            android.widget.RelativeLayout.LayoutParams(relative)
        }
        is LinearLayout -> LinearLayout.LayoutParams(params)
        is android.widget.AbsoluteLayout -> {
            val absolute = params as? android.widget.AbsoluteLayout.LayoutParams
                ?: error("AbsoluteLayout child has no AbsoluteLayout.LayoutParams")
            android.widget.AbsoluteLayout.LayoutParams(params.width, params.height, absolute.x, absolute.y)
        }
        else -> ViewGroup.MarginLayoutParams(params)
    }

    private fun removeDetailOverlay(menu: LinearLayout) {
        val state = detailOverlays.remove(menu) ?: return
        runCatching { (menu.parent as? ViewGroup)?.removeView(menu) }
        runCatching { (state.wrapper.parent as? ViewGroup)?.removeView(state.wrapper) }
        runCatching {
            state.parent.addView(menu, state.originalIndex.coerceIn(0, state.parent.childCount), state.originalLayoutParams)
        }.onFailure { MoodLog.w("MOMENTS_DETAIL_NATIVE_RESTORE_FAILED ${it.javaClass.simpleName}") }
        menu.id = state.originalMenuId
        state.originalClipping.forEach { (view, clipChildren, clipToPadding) ->
            if (!view.clipChildren) view.clipChildren = clipChildren
            if (!view.clipToPadding) view.clipToPadding = clipToPadding
        }
        MoodLog.i("MOMENTS_DETAIL_OVERLAY_REMOVED kind=DETAIL restoredParent=${state.parent.javaClass.name} " +
            "originalIndex=${state.originalIndex} nativeParentPreserved=true")
    }

    /** Reinsert a detail wrapper after a transient host detach while native `t` is visible. */
    internal fun reattachDetailOverlay(menu: LinearLayout, wrapper: ViewGroup): Boolean {
        val state = detailOverlays[menu] ?: return false
        if (state.wrapper !== wrapper || menu.parent !== wrapper || menu.visibility != View.VISIBLE) return false
        if (wrapper.parent != null) return true
        val parent = state.parent
        if (!parent.isAttachedToWindow || parent.visibility != View.VISIBLE) return false
        val params = wrapper.layoutParams ?: copyLayoutParams(parent, state.originalLayoutParams).apply {
            height = MomentsPopupLayout.twoRowHeight(
                menu.height.takeIf { it > 0 } ?: menu.measuredHeight,
                menu.height.takeIf { it > 0 } ?: menu.measuredHeight,
                dpForMenu(menu, MomentsGlassBarLayout.ROW_GAP_DP),
            ) ?: ViewGroup.LayoutParams.WRAP_CONTENT
        }
        return runCatching {
            parent.addView(wrapper, state.originalIndex.coerceIn(0, parent.childCount), params)
            true
        }.getOrDefault(false)
    }

    internal fun reattachDetachedDetailMenu(menu: LinearLayout, wrapper: ViewGroup): Boolean {
        val state = detailOverlays[menu] ?: return false
        if (state.wrapper !== wrapper) return false
        return state.wrapper.reattachNativeMenu(menu)
    }

    internal fun detailPopupNativeAnimationCaptured(menu: LinearLayout): Boolean =
        detailOverlays[menu]?.openingAnimationCaptured == true

    private fun resolveDetailAnchor(activity: Activity, clicked: View): View =
        clicked.takeIf { it.id == DETAIL_ANCHOR_ID }
            ?: runCatching { activity.findViewById<View>(DETAIL_ANCHOR_ID) }.getOrNull()
            ?: clicked

    private data class DetailMenuCandidate(
        val menu: LinearLayout,
        val owner: View,
        val source: String,
        val order: Int,
    )

    private fun detailMenuRoot(activity: Activity, anchor: View? = null): LinearLayout? {
        val candidates = mutableListOf<DetailMenuCandidate>()
        val seen = Collections.newSetFromMap(java.util.IdentityHashMap<LinearLayout, Boolean>())
        fun addCandidate(menu: LinearLayout, owner: View, source: String, order: Int) {
            if (seen.add(menu)) candidates += DetailMenuCandidate(menu, owner, source, order)
        }
        fun collectFromTree(root: View?, source: String, order: Int) {
            if (root == null) return
            fun visit(view: View) {
                when (view) {
                    is LinearLayout -> if (nativeMenuViews(view) != null)
                        addCandidate(view, root, source, order)
                    is ViewGroup -> if (view.tag == DETAIL_OVERLAY_TAG)
                        nativeMenuRoot(view)?.let { addCandidate(it, view, source, order) }
                }
                (view as? ViewGroup)?.let { group ->
                    for (index in 0 until group.childCount) visit(group.getChildAt(index))
                }
            }
            runCatching { visit(root) }
        }

        // The detail page's header is hosted by a ListView.  The activity field `t` can
        // retain a recycled header instance whose marker structure is valid but whose
        // window attachment is already gone.  Search the click-time tree first so the
        // candidate represents the menu that can actually be drawn and clicked.
        val anchorRoot = runCatching { anchor?.rootView }.getOrNull()
        collectFromTree(anchorRoot, "anchorViewTree", 3)
        collectFromTree(runCatching { anchor?.parent as? View }.getOrNull(), "anchorParentTree", 2)
        val activityField = runCatching {
            fields(activity.javaClass).firstOrNull { field ->
                field.name == DETAIL_MENU_FIELD_NAME && View::class.java.isAssignableFrom(field.type)
            }?.get(activity) as? View
        }.getOrNull()
        activityField?.let { owner ->
            val menu = when (owner) {
                is LinearLayout -> owner.takeIf { nativeMenuViews(it) != null }
                is ViewGroup -> nativeMenuRoot(owner)
                else -> null
            }
            if (menu != null) addCandidate(menu, owner, "activityField:$DETAIL_MENU_FIELD_NAME", 1)
        }
        val activityMarker = runCatching { activity.findViewById<View>(MENU_ROOT_ID) }.getOrNull()
        activityMarker?.let { marker ->
            val menu = when (marker) {
                is LinearLayout -> marker.takeIf { nativeMenuViews(it) != null }
                is ViewGroup -> nativeMenuRoot(marker)
                else -> null
            }
            if (menu != null) addCandidate(menu, activity.window.decorView, "activityViewTree", 0)
        }

        val windowViews = windowManagerViewRoots()
        windowViews.roots.forEachIndexed { index, view ->
            val root = view as? ViewGroup ?: return@forEachIndexed
            val menu = runCatching { nativeMenuRoot(root) }.getOrNull() ?: return@forEachIndexed
            addCandidate(menu, root, "windowManagerGlobal", windowViews.roots.size - index)
        }

        fun candidateActivity(candidate: DetailMenuCandidate): Activity? =
            candidate.menu.context.activityOrNull() ?: candidate.owner.context.activityOrNull()
        fun candidateSharesAnchorWindow(candidate: DetailMenuCandidate): Boolean {
            val anchorToken = anchor?.windowToken ?: return false
            return candidate.menu.windowToken === anchorToken
        }
        fun distance(candidate: DetailMenuCandidate): Long {
            if (anchor == null) return Long.MAX_VALUE
            val anchorLocation = IntArray(2)
            val menuLocation = IntArray(2)
            if (!runCatching { anchor.getLocationOnScreen(anchorLocation); candidate.menu.getLocationOnScreen(menuLocation) }
                    .isSuccess) return Long.MAX_VALUE
            val dx = anchorLocation[0] + anchor.width / 2 - menuLocation[0] - candidate.menu.width / 2
            val dy = anchorLocation[1] + anchor.height / 2 - menuLocation[1] - candidate.menu.height / 2
            return kotlin.math.abs(dx.toLong()) + kotlin.math.abs(dy.toLong())
        }
        val selected = candidates.sortedWith(
            compareByDescending<DetailMenuCandidate> { candidateActivity(it) === activity }
                .thenByDescending { candidateSharesAnchorWindow(it) }
                .thenByDescending { it.menu.isAttachedToWindow }
                .thenByDescending { it.menu.isShown }
                .thenBy { distance(it) }
                .thenByDescending { it.order },
        ).firstOrNull()

        if (selected == null) {
            MoodLog.w("MOMENTS_DETAIL_ROOT_UNRESOLVED kind=DETAIL " +
                "sources=${DETAIL_PANEL_RESOLUTION_SOURCES.joinToString(",")} " +
                "activityField=${activityField?.javaClass?.name ?: "none"} " +
                "activityMarker=${activityMarker?.javaClass?.name ?: "none"} " +
                "windowRoots=${windowViews.roots.size} reason=${windowViews.failure.ifBlank { "nativeMarkersMissing" }}")
            return null
        }
        val details = candidates.joinToString(";") { candidate ->
            "${candidate.source}:${candidate.menu.javaClass.simpleName}[shown=${candidate.menu.isShown}," +
                "attached=${candidate.menu.isAttachedToWindow},sameAnchorWindow=${candidateSharesAnchorWindow(candidate)}," +
                "distance=${distance(candidate)}]@" +
                "${candidate.owner.javaClass.simpleName}"
        }
        MoodLog.i("MOMENTS_DETAIL_ROOT_RESOLVED kind=DETAIL source=${selected.source} " +
            "root=${selected.menu.javaClass.name} parent=${selected.menu.parent?.javaClass?.name ?: "none"} " +
            "shown=${selected.menu.isShown} attached=${selected.menu.isAttachedToWindow} " +
            "candidateCount=${candidates.size} candidates={$details}")
        return selected.menu
    }

    private fun detailMenuRoot(listener: Any): LinearLayout? =
        detailActivity(listener)?.let { detailMenuRoot(it) }

    private fun detailActivity(listener: Any): Activity? {
        val values = fields(listener.javaClass).mapNotNull { field -> runCatching { field.get(listener) }.getOrNull() }
        return values.firstNotNullOfOrNull { value ->
            when (value) {
                is Activity -> value
                is Context -> value.activityOrNull()
                else -> null
            }
        }
    }

    private fun detailSnsInfo(listener: Any, activity: Activity): Any? {
        fun snsInfo(values: Sequence<Any?>): Any? = values.filterNotNull().firstOrNull {
            it.javaClass.name == "com.tencent.mm.plugin.sns.storage.SnsInfo"
        }
        snsInfo(fields(listener.javaClass).asSequence().map { field -> runCatching { field.get(listener) }.getOrNull() })
            ?.let { return it }
        return snsInfo(fields(activity.javaClass).asSequence().map { field -> runCatching { field.get(activity) }.getOrNull() })
    }

    private fun capturePopupAnchor(anchor: View, activity: Activity, kind: HookKind): MomentsPopupLayout.AnchorSnapshot {
        val frame = Rect()
        runCatching { anchor.getWindowVisibleDisplayFrame(frame) }
        if (frame.width() <= 0 || frame.height() <= 0) {
            runCatching { activity.window.decorView.getWindowVisibleDisplayFrame(frame) }
        }
        if (frame.width() <= 0 || frame.height() <= 0) {
            val metrics = activity.resources.displayMetrics
            frame.set(0, 0, metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
        }

        val location = IntArray(2)
        val global = Rect()
        val raw = runCatching {
            anchor.getLocationOnScreen(location)
            Rect(location[0], location[1], location[0] + anchor.width, location[1] + anchor.height)
        }.getOrNull()
        val hasGlobal = runCatching { anchor.getGlobalVisibleRect(global) && !global.isEmpty }.getOrDefault(false)
        fun intersects(rect: Rect) = rect.right > frame.left && rect.left < frame.right &&
            rect.bottom > frame.top && rect.top < frame.bottom
        val anchorVisible = runCatching { anchor.isShown && anchor.width > 0 && anchor.height > 0 }.getOrDefault(false)
        val candidate = when {
            anchorVisible && raw != null && intersects(raw) -> "locationOnScreen" to raw
            anchorVisible && hasGlobal && intersects(global) -> "globalVisibleFallback" to Rect(global)
            else -> null
        }
        val trusted = candidate != null
        val safe = candidate?.second ?: Rect(frame.centerX(), frame.centerY(), frame.centerX(), frame.centerY())
        val snapshot = MomentsPopupLayout.AnchorSnapshot(
            left = safe.left,
            top = safe.top,
            width = safe.width(),
            height = safe.height(),
            visibleLeft = frame.left,
            visibleTop = frame.top,
            visibleRight = frame.right,
            visibleBottom = frame.bottom,
            trusted = trusted,
            source = candidate?.first ?: "visibleFrameCenterFallback",
        )
        MoodLog.i("MOMENTS_ANCHOR_SNAPSHOT kind=$kind anchor=${anchor.javaClass.name} " +
            "screen=${snapshot.left},${snapshot.top},${snapshot.width}x${snapshot.height} " +
            "visible=${frame.toShortString()} trusted=${snapshot.trusted} source=${snapshot.source}")
        return snapshot
    }

    private fun resizeImprovePanel(panel: ImprovePanel, anchor: View, menu: ViewGroup, card: MomentsActionCard) {
        var request = card.beginPopupExpansion(card.measurePopupLayout().totalHeight)
        val decor = card.popupDecor

        fun runAttempt(attempt: Int) {
            if (attached[menu] !== card || !card.isPopupResizeReady()) return
            if (attempt > MomentsPopupExpansion.MAX_RETRY_FRAMES) return
            val popup = panel.popup?.takeIf { it.contentView?.rootView === decor }
            val popupReady = if (panel.popup == null) true else
                runCatching { panel.popup.isShowing }.getOrDefault(false)
            if (!popupReady) {
                if (attempt < MomentsPopupExpansion.MAX_RETRY_FRAMES) {
                    decor.postOnAnimation { runAttempt(attempt + 1) }
                } else {
                    MoodLog.w("MOMENTS_POPUP_RESIZE_WAIT_EXHAUSTED source=${panel.source.logName} " +
                        "hostHeight=${decor.height} expectedHeight=${request.targetHeight} ${card.popupGeometryState()}")
                }
                return
            }

            // Re-measure on every opening/frame. PopupWindow reuse can restore its old native-only height.
            val size = runCatching { card.measurePopupLayout() }.getOrElse { error ->
                MoodLog.w("MOMENTS_POPUP_MEASURE_RETRY source=${panel.source.logName} ${error.javaClass.simpleName}")
                if (attempt < MomentsPopupExpansion.MAX_RETRY_FRAMES) decor.postOnAnimation { runAttempt(attempt + 1) }
                return
            }
            if (!card.isPopupExpansionCurrent(request) || request.targetHeight != size.totalHeight) {
                request = card.beginPopupExpansion(size.totalHeight)
            }
            val density = menu.resources.displayMetrics.density
            val snapshot = card.popupAnchorSnapshot
                ?: capturePopupAnchor(anchor, card.targetActivity, HookKind.IMPROVE)
            val placement = MomentsPopupLayout.placePopup(
                anchorLeft = snapshot.left,
                anchorTop = snapshot.top,
                anchorWidth = snapshot.width,
                anchorHeight = snapshot.height,
                popupWidth = size.width,
                popupHeight = size.totalHeight,
                visibleLeft = snapshot.visibleLeft,
                visibleTop = snapshot.visibleTop,
                visibleRight = snapshot.visibleRight,
                visibleBottom = snapshot.visibleBottom,
                horizontalGap = (4 * density).toInt(),
            )
            val visibleFrame = Rect(snapshot.visibleLeft, snapshot.visibleTop,
                snapshot.visibleRight, snapshot.visibleBottom)
            val windowLeft = placement.left
            val popupTop = placement.top
            val location = IntArray(2).also(decor::getLocationOnScreen)
            val currentAnchor = IntArray(2).also(anchor::getLocationOnScreen)
            val anchorMatchesSnapshot = anchor.isAttachedToWindow && anchor.width > 0 && anchor.height > 0 &&
                kotlin.math.abs(currentAnchor[0] - snapshot.left) <= (8 * density).toInt() &&
                kotlin.math.abs(currentAnchor[1] - snapshot.top) <= (8 * density).toInt()
            val xOffset = windowLeft - currentAnchor[0]
            val yOffset = popupTop - currentAnchor[1] - anchor.height
            val positionDiffers = location[0] != windowLeft || location[1] != popupTop
            menu.requestLayout()
            decor.requestLayout()
            card.repositionExtension()

            // Re-anchor only while the clicked view still occupies its click-time position.
            // A recycled/off-screen holder is handled by moving the attached window directly.
            if (popup != null && anchorMatchesSnapshot && (attempt == 0 || decor.height < size.totalHeight || positionDiffers)) {
                runCatching { popup.update(anchor, xOffset, yOffset, size.width, size.totalHeight) }
                    .onFailure { MoodLog.w("MOMENTS_POPUP_ANCHOR_UPDATE_FAILED ${it.javaClass.simpleName}") }
            } else if (popup == null || positionDiffers || decor.height < size.totalHeight) {
                runCatching { resizePopupDecor(decor, size, windowLeft, popupTop) }
                    .onFailure { MoodLog.w("MOMENTS_POPUP_WINDOWMANAGER_RESIZE_FAILED ${it.javaClass.simpleName}") }
            }
            decor.postOnAnimation {
                if (attached[menu] !== card || !card.isPopupResizeReady() || !card.isPopupExpansionCurrent(request))
                    return@postOnAnimation
                card.repositionExtension()
                val barInPopup = card.isGlassBarInPopup(size)
                val hostHeight = decor.height
                val actual = IntArray(2).also(decor::getLocationOnScreen)
                if (hostHeight != size.totalHeight || actual[0] != windowLeft || actual[1] != popupTop) {
                    // PopupWindow.update() can be overwritten by a content relayout. Correct the
                    // attached window using the click-time screen target on every invalid frame.
                    runCatching { resizePopupDecor(decor, size, windowLeft, popupTop) }
                        .onFailure { MoodLog.w("MOMENTS_POPUP_GEOMETRY_CORRECTION_FAILED ${it.javaClass.simpleName}") }
                }
                if (card.popupExpansionNeedsRetry(request, attempt, hostHeight, barInPopup)) {
                    decor.postOnAnimation { runAttempt(attempt + 1) }
                    return@postOnAnimation
                }
                val finalLocation = IntArray(2).also(decor::getLocationOnScreen)
                MoodLog.i(
                    "MOMENTS_POPUP_RESIZED source=${panel.source.logName} attempt=$attempt " +
                        "width=${size.width} height=${size.totalHeight} hostHeight=$hostHeight " +
                        "nativeHeight=${size.nativeHeight} barHeight=${size.barHeight} rowGap=${size.gap} " +
                        "plannedBarTop=${size.barTop} barInPopup=$barInPopup host=${decor.javaClass.name} " +
                        "contentView=${(popup?.contentView ?: panel.root).javaClass.name} " +
                    "screen=${finalLocation[0]},${finalLocation[1]} fullyVisible=${placement.fullyVisible} " +
                    "anchor=${snapshot.left},${snapshot.top},${snapshot.width}x${snapshot.height} " +
                    "anchorTrusted=${snapshot.trusted && placement.anchorTrusted} anchorSource=${snapshot.source} " +
                    "xOffset=$xOffset yOffset=$yOffset visibleLeft=${visibleFrame.left} " +
                    "visibleTop=${visibleFrame.top} visibleRight=${visibleFrame.right} visibleBottom=${visibleFrame.bottom} " +
                    "side=${placement.side} popup=${popup != null} " +
                        "windowManagerUpdate=${popup == null} ${card.popupGeometryState()} " +
                        "visual={${card.presentationState()}}",
                )
                if (!placement.fullyVisible || finalLocation[0] != windowLeft || finalLocation[1] != popupTop ||
                    !barInPopup || hostHeight < size.totalHeight)
                    MoodLog.w("MOMENTS_POPUP_LAYOUT_INVALID source=${panel.source.logName} " +
                        "screen=${finalLocation[0]},${finalLocation[1]} expected=$windowLeft,$popupTop " +
                        "hostHeight=$hostHeight expectedHeight=${size.totalHeight} ${card.popupGeometryState()}")
            }
        }
        runAttempt(0)
    }

    private fun resizePopupDecor(decor: ViewGroup, size: MomentsPopupLayout.Size, left: Int, top: Int) {
        val previous = decor.layoutParams as? WindowManager.LayoutParams
            ?: error("Moments extension is not inside a popup window")
        val location = IntArray(2).also(decor::getLocationOnScreen)
        val gravity = Gravity.getAbsoluteGravity(previous.gravity, decor.layoutDirection)
        fun alignment(gravity: Int, center: Int, end: Int) = when (gravity) {
            center -> MomentsPopupLayout.Alignment.CENTER
            end -> MomentsPopupLayout.Alignment.END
            else -> MomentsPopupLayout.Alignment.START
        }
        val params = WindowManager.LayoutParams().apply {
            copyFrom(previous)
            width = size.width
            height = size.totalHeight
            x = MomentsPopupLayout.windowOffset(previous.x, decor.width, width, left - location[0],
                alignment(gravity and Gravity.HORIZONTAL_GRAVITY_MASK, Gravity.CENTER_HORIZONTAL, Gravity.RIGHT))
            y = MomentsPopupLayout.windowOffset(previous.y, decor.height, height, top - location[1],
                alignment(gravity and Gravity.VERTICAL_GRAVITY_MASK, Gravity.CENTER_VERTICAL, Gravity.BOTTOM))
        }
        (decor.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(decor, params)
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
        val viewLookup = windowManagerViewRoots()
        val roots = viewLookup.roots
        if (roots.isEmpty()) return WindowManagerPanelLookup(null, viewLookup.failure.ifBlank { "mViewsEmpty" })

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

    private fun windowManagerViewRoots(): WindowManagerViewsLookup = runCatching {
        val type = Class.forName(WINDOW_MANAGER_GLOBAL_CLASS)
        val instance = type.getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
        val viewsField = generateSequence(type) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name == WINDOW_MANAGER_GLOBAL_VIEWS_FIELD }
            ?: throw NoSuchFieldException(WINDOW_MANAGER_GLOBAL_VIEWS_FIELD)
        viewsField.isAccessible = true
        val values = viewsField.get(instance)
        val roots = when (values) {
            is Iterable<*> -> values.mapNotNull { it as? View }
            is Array<*> -> values.mapNotNull { it as? View }
            else -> throw IllegalStateException("$WINDOW_MANAGER_GLOBAL_VIEWS_FIELD is not Iterable or Array")
        }
        WindowManagerViewsLookup(roots, "")
    }.getOrElse { error -> WindowManagerViewsLookup(emptyList(), "reflection=${error.javaClass.simpleName}") }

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
        HookKind.DETAIL -> null
    }

    private fun improveSnsInfo(click: Any): Any? {
        val model = invokeNoArg(click, "c") ?: return null
        return invokeNoArg(model, "Z0")?.takeIf {
            it.javaClass.name == "com.tencent.mm.plugin.sns.storage.SnsInfo"
        }
    }

    private fun nativeMenuRoot(popup: ViewGroup): LinearLayout? {
        val marker = if (popup.id == MENU_ROOT_ID) popup else
            runCatching { popup.findViewById<View>(MENU_ROOT_ID) }.getOrNull() ?: return null
        (marker as? LinearLayout)?.takeIf { nativeMenuViews(it) != null }?.let { return it }
        // Detail overlay keeps the native root in its original RelativeLayout slot while the
        // wrapper carries oz so existing sibling rules continue to resolve.
        if (marker.tag == DETAIL_OVERLAY_TAG) {
            val wrapped = (marker as? ViewGroup)?.let { group ->
                (0 until group.childCount).asSequence()
                    .mapNotNull { group.getChildAt(it) as? LinearLayout }
                    .firstOrNull { nativeMenuViews(it) != null }
            }
            if (wrapped != null) return wrapped
        }
        return null
    }

    private fun hasNativeMenuIdentity(root: LinearLayout): Boolean {
        if (root.id == MENU_ROOT_ID) return true
        val wrapper = root.parent as? View
        return root.id == View.NO_ID && wrapper?.id == MENU_ROOT_ID &&
            wrapper.tag == DETAIL_OVERLAY_TAG
    }

    internal fun nativeMenuViews(root: LinearLayout): NativeMenuViews? {
        if (!hasNativeMenuIdentity(root)) return null
        val common = MomentsNativeMenuLayouts.timeline
        val likeCell = root.findViewById<View>(common.likeCell) as? LinearLayout ?: return null
        val likeIcon = root.findViewById<View>(common.likeIcon) as? ImageView ?: return null
        val likeLabel = root.findViewById<View>(common.likeLabel) as? TextView ?: return null
        val commentIcon = root.findViewById<View>(common.commentIcon) as? ImageView ?: return null
        val divider = root.findViewById<View>(common.divider) as? ImageView ?: return null

        for (layout in MomentsNativeMenuLayouts.all) {
            if (layout.root != MENU_ROOT_ID || layout.likeCell != likeCell.id || layout.likeIcon != likeIcon.id ||
                layout.likeLabel != likeLabel.id || layout.commentIcon != commentIcon.id || layout.divider != divider.id)
                continue
            val commentCell = root.findViewById<View>(layout.commentCell) as? LinearLayout ?: continue
            val commentLabel = root.findViewById<View>(layout.commentLabel) as? TextView ?: continue
            if (!isDescendant(likeCell, likeIcon) || !isDescendant(likeCell, likeLabel) ||
                !isDescendant(commentCell, commentIcon) || !isDescendant(commentCell, commentLabel) ||
                !isDescendant(root, divider)) continue
            if (!isNativeActionLabels(likeLabel.text?.toString(), commentLabel.text?.toString())) continue
            val resolved = MomentsNativeMenuLayouts.resolve(
                MENU_ROOT_ID, likeCell.id, likeIcon.id, likeLabel.id, commentCell.id,
                commentIcon.id, commentLabel.id, divider.id,
            ) ?: continue
            return NativeMenuViews(resolved, likeCell, likeIcon, likeLabel, commentCell,
                commentIcon, commentLabel, divider)
        }
        return null
    }

    internal fun isNativeActionLabels(like: String?, comment: String?): Boolean =
        like in setOf("赞", "点赞", "取消", "Like", "Unlike") && comment in setOf("评论", "Comment")

    internal fun detailOverlayHostIsVisible(menu: LinearLayout): Boolean {
        val parent = detailOverlays[menu]?.parent ?: return false
        var current: View? = parent
        while (current != null) {
            if (current.visibility != View.VISIBLE) return false
            current = current.parent as? View
        }
        return true
    }

    internal fun detailMenuIsShowing(menu: LinearLayout): Boolean {
        val state = detailOverlays[menu] ?: return menu.isAttachedToWindow && menu.isShown
        return MomentsPopupLayout.detailMenuIsVisible(
            nativeMenuVisible = menu.visibility == View.VISIBLE,
            menuInOverlay = menu.parent === state.wrapper,
            wrapperVisible = state.wrapper.visibility == View.VISIBLE,
            wrapperInHostTree = state.wrapper.parent === state.parent && detailOverlayHostIsVisible(menu),
            wrapperAttached = state.wrapper.isAttachedToWindow,
        )
    }

    internal fun detailOverlayHostIsAttached(menu: LinearLayout): Boolean =
        detailOverlays[menu]?.parent?.isAttachedToWindow == true

    internal fun findOrAttachInlineCard(activity: Activity, target: BoundTarget): MomentsInlineAnalysisCard? {
        val bodyView = if (target.post.text.isBlank()) null else bodyTextView(target.row, target.post.text)
        val timeView = timeTextView(target.row)
        val contentColumn = contentColumn(target.row, bodyView, timeView, target.images)
        val placement = timeView?.let { time -> verticalPlacement(target.row, contentColumn, time) }
        val fallback = placement == null
        val rowParent = target.row as? ViewGroup
        val parent: ViewGroup? = placement?.first ?: when {
            contentColumn is LinearLayout && contentColumn.orientation == LinearLayout.VERTICAL -> contentColumn
            rowParent is LinearLayout && rowParent.orientation == LinearLayout.HORIZONTAL ->
                contentColumn as? ViewGroup ?: rowParent
            else -> rowParent
        }
        if (parent == null) {
            MoodLog.w("MOMENTS_INLINE_ATTACH_FAILED snsId=${target.post.snsId} row=${target.row.javaClass.name}")
            return null
        }
        findInlineCards(target.row).firstOrNull { it.postId == target.post.snsId }?.let { existing ->
            if (existing.isCurrent()) {
                existing.alignToContent(parent, contentColumn)
                MoodLog.i("MOMENTS_INLINE_REUSED snsId=${target.post.snsId}")
                return existing
            }
            existing.remove("recycled")
        }
        val index = placement?.second ?: parent.childCount
        val state = MomentsInlineAnalysisCard(activity, target, bodyView)
        val params = inlineLayoutParams(parent, fallback, activity)
        return runCatching {
            parent.addView(state.root, index.coerceIn(0, parent.childCount), params)
            state.alignToContent(parent, contentColumn)
            MoodLog.i(
                "MOMENTS_INLINE_ATTACHED snsId=${target.post.snsId} placement=${if (fallback) "itemBottom" else "belowTime"} " +
                    "timeFound=${timeView != null} bodyFound=${bodyView != null} contentColumn=${contentColumn.javaClass.name} " +
                    "parent=${parent.javaClass.name} index=$index ${state.inlineLayoutDiagnostic()}",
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

    private fun timeTextView(row: View): TextView? {
        val candidates = mutableListOf<TextView>()
        val timePattern = Regex("""^(?:(?:\d{4}[-/.年]\d{1,2}[-/.月]\d{1,2}日?)(?:[ T]\d{1,2}:\d{2})?|(?:今天|昨天|前天)?\s*\d{1,2}:\d{2}|刚刚|\d+\s*(?:秒|分钟|小时|天)前|星期[一二三四五六日天])(?:\s*[·|丨].*)?$""")
        fun visit(view: View, depth: Int) {
            if (depth > 24 || candidates.size > 1000 || !view.isShown) return
            val text = (view as? TextView)?.text?.toString()?.trim().orEmpty()
            val description = view.contentDescription?.toString()?.trim().orEmpty()
            if ((text.isNotBlank() && timePattern.matches(text)) ||
                (description.isNotBlank() && timePattern.matches(description))) (view as? TextView)?.let(candidates::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(row, 0)
        return candidates.maxByOrNull { view ->
            val text = view.text?.toString().orEmpty()
            if (text.matches(Regex(".*\\d{4}.*"))) 3 else if (text.contains(':')) 2 else 1
        }
    }

    private fun contentColumn(row: View, body: TextView?, time: TextView?, images: List<View>): View {
        val references = listOfNotNull(body, time, images.firstOrNull()).distinct()
        val reference = references.firstOrNull() ?: row
        val ancestors = mutableListOf<ViewGroup>()
        var parent = reference.parent as? ViewGroup
        while (parent != null) {
            ancestors += parent
            if (parent === row) break
            parent = parent.parent as? ViewGroup
        }
        fun contains(group: ViewGroup, child: View): Boolean {
            var current: View? = child
            while (current != null) {
                if (current === group) return true
                current = current.parent as? View
            }
            return false
        }
        return ancestors.asSequence().filter { it !== row }
            .firstOrNull { group ->
                group is LinearLayout && group.orientation == LinearLayout.VERTICAL &&
                    references.all { contains(group, it) }
            }
            ?: ancestors.asSequence().filter { it !== row }
                .firstOrNull { group -> references.size > 1 && references.all { contains(group, it) } }
            ?: ancestors.firstOrNull { it !== row && it is LinearLayout && it.orientation == LinearLayout.VERTICAL }
            ?: (row as? ViewGroup)
            ?: (ancestors.firstOrNull() ?: reference)
    }

    private fun verticalPlacement(row: View, column: View, time: TextView): Pair<ViewGroup, Int>? {
        val parent = column as? LinearLayout ?: return null
        if (parent.orientation != LinearLayout.VERTICAL || !isDescendant(parent, time)) return null
        var branch: View = time
        while (branch.parent !== parent) branch = branch.parent as? View ?: return null
        val index = parent.indexOfChild(branch)
        return if (index >= 0) parent to (index + 1) else null
    }

    internal fun isDescendant(parent: ViewGroup, view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === parent) return true
            current = current.parent as? View
        }
        return false
    }

    private fun inlineLayoutParams(parent: ViewGroup, fallback: Boolean, activity: Activity): ViewGroup.LayoutParams {
        val density = activity.resources.displayMetrics.density
        val top = (8 * density).toInt()
        val bottom = (2 * density).toInt()
        return when (parent) {
            is LinearLayout -> LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, top, 0, bottom)
                weight = 0f
            }
            is FrameLayout -> FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = if (fallback) Gravity.BOTTOM else Gravity.TOP
                setMargins(0, top, 0, bottom)
            }
            else -> ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, top, 0, bottom)
            }
        }
    }

    private fun bindTarget(
        activity: Activity,
        listener: Any,
        anchor: View,
        preferredSnsInfo: Any? = null,
        popupKind: HookKind = HookKind.LEGACY,
    ): BoundTarget? {
        val snsInfo = preferredSnsInfo
            ?: (if (popupKind == HookKind.DETAIL) detailSnsInfo(listener, activity) else null)
            ?: findSnsInfo(listener, anchor)
            ?: return null
        val timeline = invokeNoArg(snsInfo, "getTimeLine") ?: return null
        val snsId = invokeNoArg(snsInfo, "getSnsId")?.toString().orEmpty()
            .ifBlank { readString(timeline, "Id").orEmpty() }.takeIf(String::isNotBlank) ?: return null
        val authorId = invokeNoArg(snsInfo, "getUserName")?.toString().orEmpty()
            .ifBlank { readString(timeline, "UserName").orEmpty() }
        val name = readString(timeline, "publicPhotoAccountNickName").orEmpty()
        val body = readString(timeline, "ContentDesc").orEmpty().trim()
        val author = name.ifBlank { visibleAuthor(anchor, authorId, body) }.ifBlank { authorId.ifBlank { "朋友圈作者" } }
        val row = rowFor(anchor)
        val images = MediaImage.momentsImageViewsIn(row)
        val image = images.firstOrNull()
        val type = (invokeNoArg(snsInfo, "getTypeFlag") as? Number)?.toInt()
        // The host type flag is only a hint. Count/render only photo views found inside this post row.
        val hasPhoto = images.isNotEmpty()
        val time = ((invokeNoArg(snsInfo, "getCreateTime") as? Number)?.toLong() ?: 0L) * 1000L
        val comments = visibleComments(row, author, body)
        MoodLog.i("MOMENTS_IMAGE_DETECT snsId=$snsId hasPhoto=$hasPhoto candidates=${images.size} " +
            "classes=${images.joinToString(",") { view ->
                val resource = if (view.id == View.NO_ID) "" else runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
                "${view.javaClass.simpleName}[${view.width}x${view.height},id=$resource,desc=${view.contentDescription?.toString()?.take(32).orEmpty()},drawable=${MediaImage.drawableOf(view)?.javaClass?.simpleName}]"
            }}")
        if (type == 2 && images.isEmpty()) MoodLog.w("MOMENTS_IMAGE_DETECT_EMPTY snsId=$snsId typeFlag=2 reason=no_post_media_view")
        val post = MomentsContext(snsId, author, body, comments, time, hasPhoto, authorId,
            images.size)
        if (authorId.isBlank()) MoodLog.w("MOMENTS_PROFILE_BOUND snsId=$snsId author=empty talker=${post.talker} hasProfile=false hasVoiceStyle=false")
        return BoundTarget(activity, anchor, row, image, images, post,
            popupAnchor = capturePopupAnchor(anchor, activity, popupKind))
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
        .filterNot { it in setOf("赞", "点赞", "评论", "删除", "转发", "全文", "收起", "展开") }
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
    private val hostActivity = activity
    private val preferences = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val historyPreferences = activity.getSharedPreferences("yanwai_moments_analysis_history", Context.MODE_PRIVATE)
    private val history = MomentsAnalysisHistoryStore(
        read = { historyPreferences.getString("records_v1", null) },
        write = { historyPreferences.edit().putString("records_v1", it).commit() })
    private var expanded = false
    private var imageReadStatus = ""
    val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, theme.dp(4), 0, theme.dp(2))
        tag = this@MomentsInlineAnalysisCard
    }
    private val result = FrostedAnalysisView(activity, momentsSurface = true).apply {
        textSize = 13f
        setPadding(theme.dp(12), theme.dp(7), theme.dp(12), theme.dp(7))
        gravity = Gravity.TOP or Gravity.START
        setLineSpacing(theme.dp(1).toFloat(), 1f)
        setTextIsSelectable(true)
        setOnClickListener {
            if (failureVisible) requestAnalysis?.invoke() else toggleExpanded()
        }
        setOnLongClickListener {
            MessageMenu.showCardMenu(this,
                reanalyze = { requestAnalysis?.invoke() },
                close = { remove("closeMenu") },
                copyResult = lastMood?.takeUnless { it.intentFailed }?.let { mood ->
                    val text = MomentsAnalysisPresentation.shareText(mood, scope.label(target.images.size), imageReadStatus)
                    val action: () -> Unit = { this@MomentsInlineAnalysisCard.copyResult(text) }
                    action
                },
                shareResult = lastMood?.takeUnless { it.intentFailed }?.let { mood ->
                    val text = MomentsAnalysisPresentation.shareText(mood, scope.label(target.images.size), imageReadStatus)
                    val action: () -> Unit = { this@MomentsInlineAnalysisCard.shareResult(text) }
                    action
                },
                history = history.load(postId).takeIf { it.isNotEmpty() }?.let { { showHistory() } },
                clearPostHistory = history.load(postId).takeIf { it.isNotEmpty() }?.let { { confirmClearPostHistory() } },
                clearAllHistory = history.postCount().takeIf { it > 0 }?.let { { confirmClearAllHistory() } })
        }
    }
    private val expandButton = theme.action("展开全文", quiet = true) { toggleExpanded() }.apply {
        textSize = 11.5f; minHeight = theme.dp(32); gravity = Gravity.END or Gravity.CENTER_VERTICAL
        contentDescription = "展开朋友圈分析全文"
    }
    private val imageRetryButton = theme.action("图片读取失败 · 重试", quiet = true) {
        requestAnalysis?.invoke()
    }.apply {
        textSize = 11.5f; minHeight = theme.dp(32); gravity = Gravity.START or Gravity.CENTER_VERTICAL
        visibility = View.GONE
        contentDescription = "图片读取失败，点击重新读取并分析"
    }
    private val scopePicker = theme.action("仅文字", quiet = true, onClick = {}).apply {
        textSize = 12f; minHeight = theme.dp(34); gravity = Gravity.START or Gravity.CENTER_VERTICAL
        maxWidth = theme.dp(220); ellipsize = android.text.TextUtils.TruncateAt.END
        setAutoSizeTextTypeUniformWithConfiguration(10, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
    }
    private val sourceParent = sourceText?.parent
    private var alignmentParent: ViewGroup? = null
    private var alignmentColumn: View? = null
    private var alignmentPosted = false
    private var lastAlignmentLog: String? = null
    private val alignmentListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        scheduleInlineAlignment()
    }
    private val analysisScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var generation = 0L
    private var analysisJob: Job? = null
    private var removed = false
    private var lastMood: Mood? = null
    private var diagnosticMood: Mood? = null
    private var failureVisible = false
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
        result.onContentApplied = { content, spanCount, width ->
            diagnosticMood?.let { mood ->
                val summary = mood.distribution.joinToString(",") { "${it.label}:${it.percent}%" }
                val state = if (content.loading) "loading" else if (expanded) "expanded" else "summary"
                MoodLog.i("MOMENTS_INLINE_RENDER snsId=$postId state=$state emotionsCount=${content.emotions.size} " +
                    "distribution=$summary emotionSpanCount=$spanCount availableWidth=$width")
                if (!content.loading && !mood.intentFailed)
                    MoodLog.i("MOMENTS_INLINE_RESULT_READY snsId=$postId emotionsCount=${content.emotions.size} " +
                        "distribution=$summary emotionSpanCount=$spanCount availableWidth=$width")
            }
        }
        sourceText?.addTextChangedListener(sourceWatcher)
        val heading = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(theme.label("朋友圈 · ${target.post.author}", 13f, theme.ink, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(scopePicker, LinearLayout.LayoutParams(-2, theme.dp(34)))
        }
        root.addView(heading, LinearLayout.LayoutParams(-1, -2))
        root.addView(result, LinearLayout.LayoutParams(-1, -2))
        val cardActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(imageRetryButton, LinearLayout.LayoutParams(0, theme.dp(32), 1f))
            addView(expandButton, LinearLayout.LayoutParams(-2, theme.dp(32)))
        }
        root.addView(cardActions, LinearLayout.LayoutParams(-1, -2))
        scopePicker.setOnClickListener { chooseScope(activity) }
        scopePicker.text = scopeLabel()
        scopePicker.contentDescription = "分析范围：${scopeLabel()}，点击更改"
    }

    fun begin(): Long {
        analysisJob?.cancel(); analysisJob = null; generation++
        lastMood = null; failureVisible = false
        diagnosticMood = Mood("不明确", 0.0, 0, "", "")
        expanded = false
        imageReadStatus = ""
        imageRetryButton.visibility = View.GONE
        updateExpandButton()
        result.updateOpacity(ModulePrefs.analysisSettings()?.cardOpacity ?: CardOpacity.DEFAULT,
            ModulePrefs.analysisSettings()?.cardPalette ?: CardPalette.DEFAULT)
        result.render(AnalysisCardText.content(Mood("不明确", 0.0, 0, "", ""),
            ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings(), loading = true), AnalysisCardMotion.Change.ENTER)
        scopePicker.text = scopeLabel()
        return generation
    }
    fun track(token: Long, job: Job) { if (token != generation || !isCurrent()) job.cancel() else analysisJob = job }
    fun update(token: Long, value: String): Boolean {
        if (token != generation) { MoodLog.i("MOMENTS_INLINE_RESULT_IGNORED snsId=$postId reason=superseded"); return false }
        if (!isCurrent()) { MoodLog.i("MOMENTS_INLINE_RESULT_IGNORED snsId=$postId reason=removedOrRecycled"); remove("recycled"); return false }
        analysisJob = null; failureVisible = true
        val current = lastMood ?: Mood("不明确", 0.0, 0, "", "")
        val failed = current.copy(detail = "分析失败：${value.substringAfter('：', value)}\n点击此卡重试", intentFailed = true)
        lastMood = failed
        renderMood(failed, AnalysisCardMotion.Change.CONTENT)
        return true
    }
    fun updateMood(token: Long, mood: Mood): Boolean {
        if (token != generation || !isCurrent()) return false
        lastMood = mood
        failureVisible = mood.intentFailed || mood.detail.contains("分析失败")
        renderMood(mood, AnalysisCardMotion.Change.CONTENT)
        scopePicker.text = scopeLabel()
        scopePicker.contentDescription = "分析范围：${scopeLabel()}，点击更改"
        if (!failureVisible) {
            val text = MomentsAnalysisPresentation.shareText(mood, scope.label(target.images.size), imageReadStatus)
            history.save(postId, text, scope.label(target.images.size), System.currentTimeMillis(), mood)
            maybeShowFirstCardTip()
        }
        return true
    }
    private fun renderMood(mood: Mood, change: AnalysisCardMotion.Change) {
        diagnosticMood = mood
        result.updateOpacity(ModulePrefs.analysisSettings()?.cardOpacity ?: CardOpacity.DEFAULT,
            ModulePrefs.analysisSettings()?.cardPalette ?: CardPalette.DEFAULT)
        result.render(MomentsAnalysisPresentation.content(mood,
            ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings(), expanded, imageReadStatus), change)
        val emotionDescription = mood.distribution.joinToString("，") { "${it.label} ${it.percent}%" }
        result.contentDescription = "朋友圈分析卡，情绪：$emotionDescription。范围：${scope.label(target.images.size)}。$imageReadStatus。" +
            if (expanded) "已展开全文，点按收起；长按打开操作菜单。" else "摘要，点按展开全文；长按打开操作菜单。"
        imageRetryButton.visibility = if (imageReadStatus.contains("读取失败")) View.VISIBLE else View.GONE
        updateExpandButton()
    }

    private fun toggleExpanded() {
        if (lastMood == null || failureVisible) {
            if (failureVisible) requestAnalysis?.invoke()
            return
        }
        expanded = !expanded
        lastMood?.let { renderMood(it, AnalysisCardMotion.Change.CONTENT) }
    }
    private fun updateExpandButton() {
        expandButton.text = if (expanded) "收起全文" else "展开全文"
        expandButton.contentDescription = if (expanded) "收起朋友圈分析全文" else "展开朋友圈分析全文"
    }
    private fun maybeShowFirstCardTip() {
        val shown = runCatching { preferences.getBoolean(FIRST_CARD_TIP_KEY, false) }.getOrDefault(true)
        if (MomentsFirstCardTip.claim(shown) { preferences.edit().putBoolean(FIRST_CARD_TIP_KEY, true).commit() }) {
            Toast.makeText(hostActivity, "点按展开全文 · 长按可复制、分享或关闭", Toast.LENGTH_SHORT).show()
        }
    }
    fun setProfileBound(value: Boolean) { profileBound = value; scopePicker.text = scopeLabel() }
    private fun scopeLabel() = buildString {
        append(scope.label(target.images.size))
        if (target.images.isNotEmpty()) append(" · 已选${scope.selectedIndices(target.images.size).size}图")
        if (profileBound) append(" · 已结合联系人档案")
    }

    private fun chooseScope(activity: Activity) {
        val images = target.images.take(MAX_MOMENTS_IMAGES)
        var draft = scope
        val dialogStyle = AppDialog(activity)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dialogStyle.theme.dp(4))
        }
        val description = dialogStyle.theme.label("选择正文和配图范围；可先点快捷范围，再逐张微调。", 12f, dialogStyle.theme.muted)
        content.addView(description, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dialogStyle.theme.dp(8) })
        val textToggle = android.widget.Switch(activity).apply {
            text = "包含正文和可见评论"
            textSize = 13f
            setTextColor(dialogStyle.theme.ink)
            isChecked = draft.text
        }
        content.addView(textToggle, LinearLayout.LayoutParams(-1, dialogStyle.theme.dp(48)))

        val selected = { draft.selectedIndices(images.size).toMutableSet() }
        val tiles = mutableListOf<Triple<android.widget.ImageView, TextView, Bitmap?>>()
        val tileViews = mutableListOf<FrameLayout>()
        val quickChips = mutableListOf<TextView>()
        val updateSelection = {
            tiles.forEachIndexed { index, (image, check, _) ->
                val checked = index in draft.selectedIndices(images.size)
                check.visibility = if (checked) View.VISIBLE else View.GONE
                image.contentDescription = "图片 ${index + 1}${if (checked) "，已选择" else "，未选择"}"
                tileViews[index].contentDescription = image.contentDescription
            }
            textToggle.setOnCheckedChangeListener(null)
            textToggle.isChecked = draft.text
            textToggle.setOnCheckedChangeListener { _, checked -> draft = draft.copy(text = checked) }
            if (quickChips.size == 3) {
                val picked = draft.selectedIndices(images.size)
                val states = listOf(draft.text && picked.size == images.size,
                    draft.text && picked.isEmpty(), !draft.text)
                quickChips.forEachIndexed { index, button ->
                    button.isSelected = states[index]
                    button.setTextColor(if (states[index]) dialogStyle.theme.accent else dialogStyle.theme.muted)
                    button.background = dialogStyle.theme.shape(
                        if (states[index]) dialogStyle.theme.soft else dialogStyle.theme.card, 18,
                        if (states[index]) dialogStyle.theme.accent else dialogStyle.theme.border)
                }
            }
        }
        fun chip(label: String, onClick: () -> Unit) = TextView(activity).apply {
            text = label; textSize = 12f; gravity = Gravity.CENTER; includeFontPadding = false
            setTextColor(dialogStyle.theme.accent); minHeight = dialogStyle.theme.dp(38)
            setPadding(dialogStyle.theme.dp(6), dialogStyle.theme.dp(4), dialogStyle.theme.dp(6), dialogStyle.theme.dp(4))
            background = dialogStyle.theme.shape(dialogStyle.theme.soft, 18, dialogStyle.theme.border)
            isClickable = true; isFocusable = true; setOnClickListener { onClick(); updateSelection() }
        }
        if (images.isNotEmpty()) {
            content.addView(dialogStyle.theme.label("快捷范围", 12f, dialogStyle.theme.muted, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dialogStyle.theme.dp(4); bottomMargin = dialogStyle.theme.dp(4) })
            val quick = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val allChip = chip("全部", { draft = MomentsAnalysisScope(text = true) }).apply {
                contentDescription = "全部（正文和所有 ${images.size} 张配图）"
            }
            val textChip = chip("仅文字", { draft = MomentsAnalysisScope(text = true, imageIndices = emptySet()) }).apply {
                contentDescription = "仅文字（正文和可见评论）"
            }
            val imagesChip = chip("仅图片", {
                    val current = selected().ifEmpty { images.indices.toSet() }
                    draft = MomentsAnalysisScope(text = false, imageIndices = current)
                }).apply { contentDescription = "仅图片（当前已选配图）" }
            quickChips += listOf(allChip, textChip, imagesChip)
            quickChips.forEachIndexed { index, button ->
                quick.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) marginStart = dialogStyle.theme.dp(5)
                })
            }
            content.addView(quick, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dialogStyle.theme.dp(8) })
            content.addView(dialogStyle.theme.label("配图 · ${images.size} 张（最多 9 张）", 12f, dialogStyle.theme.muted, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dialogStyle.theme.dp(5) })

            class SquareTile(context: android.content.Context) : FrameLayout(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val measuredWidth = View.MeasureSpec.getSize(widthMeasureSpec)
                    val measuredHeight = View.MeasureSpec.getSize(heightMeasureSpec)
                    val side = (measuredWidth.takeIf { it > 0 } ?: measuredHeight)
                        .coerceAtLeast(dialogStyle.theme.dp(60))
                    val exact = View.MeasureSpec.makeMeasureSpec(side, View.MeasureSpec.EXACTLY)
                    super.onMeasure(exact, exact)
                    setMeasuredDimension(side, side)
                }
            }
            val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            images.indices.chunked(3).forEachIndexed { rowIndex, rowImages ->
                val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
                rowImages.forEachIndexed { columnIndex, imageIndex ->
                    val source = images[imageIndex]
                    val bitmap = MediaImage.thumbnail(source, dialogStyle.theme.dp(108))
                    val tile = SquareTile(activity).apply {
                        clipToOutline = true
                        background = dialogStyle.theme.shape(dialogStyle.theme.card, 10, dialogStyle.theme.border)
                        isClickable = true; isFocusable = true
                    }
                    val preview = android.widget.ImageView(activity).apply {
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        if (bitmap != null) setImageBitmap(bitmap)
                        else setImageBitmap(MediaImage.drawableOf(source))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tile.addView(preview, FrameLayout.LayoutParams(-1, -1))
                    val check = TextView(activity).apply {
                        text = "✓"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(dialogStyle.theme.onAccent)
                        background = dialogStyle.theme.shape(dialogStyle.theme.accent, 20)
                        visibility = View.GONE
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tile.addView(check, FrameLayout.LayoutParams(dialogStyle.theme.dp(24), dialogStyle.theme.dp(24), Gravity.TOP or Gravity.END)
                        .apply { topMargin = dialogStyle.theme.dp(5); marginEnd = dialogStyle.theme.dp(5) })
                    tile.contentDescription = "图片 ${imageIndex + 1}"
                    tileViews += tile
                    tile.setOnClickListener {
                        val next = selected()
                        if (imageIndex in next) next.remove(imageIndex) else next.add(imageIndex)
                        draft = draft.copy(imageIndices = next)
                        updateSelection()
                    }
                    tiles += Triple(preview, check, bitmap)
                    row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply {
                        val side = dialogStyle.theme.dp(3)
                        setMargins(if (columnIndex == 0) 0 else side, 0,
                            if (columnIndex == rowImages.lastIndex) 0 else side, side)
                    })
                }
                repeat(3 - rowImages.size) { row.addView(Space(activity), LinearLayout.LayoutParams(0, 1, 1f)) }
                grid.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    if (rowIndex > 0) topMargin = dialogStyle.theme.dp(3)
                })
            }
            content.addView(grid, LinearLayout.LayoutParams(-1, -2))
        } else {
            content.addView(chip("仅文字", { draft = MomentsAnalysisScope(text = true, imageIndices = emptySet()) }),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dialogStyle.theme.dp(8) })
        }

        val maxDialogHeight = (activity.resources.displayMetrics.heightPixels * 0.58f).toInt()
            .coerceAtLeast(dialogStyle.theme.dp(220))
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = minOf(View.MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: maxDialogHeight,
                    maxDialogHeight)
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST))
            }
        }.apply { isFillViewport = false; addView(content) }
        val dialog = AppDialog.builder(activity).setTitle("分析范围")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始分析", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val chosen = draft.selectedIndices(images.size)
                if (!draft.text && chosen.isEmpty()) {
                    Toast.makeText(activity, "请至少选择正文或一张图片", Toast.LENGTH_SHORT).show()
                } else {
                    scope = draft
                    scopePicker.text = scopeLabel()
                    dialog.dismiss()
                    requestAnalysis?.invoke()
                }
            }
        }
        dialog.setOnDismissListener {
            tiles.forEach { (_, _, bitmap) -> if (bitmap?.isRecycled == false) bitmap.recycle() }
        }
        dialog.show()
        updateSelection()
    }
    fun isCurrent(): Boolean = !removed && root.tag === this && root.parent != null &&
        (sourceText == null || (sourceText.parent === sourceParent && sourceText.text?.toString()?.trim()?.contains(target.post.text) == true))
    fun remove(reason: String) {
        if (removed) return
        removed = true; generation++; analysisJob?.cancel(); analysisJob = null; analysisScope.cancel()
        sourceText?.removeTextChangedListener(sourceWatcher); root.tag = null
        removeInlineAlignmentListeners()
        (root.parent as? ViewGroup)?.removeView(root)
        MoodLog.i("MOMENTS_INLINE_REMOVED snsId=$postId reason=$reason")
    }

    private fun copyResult(text: String) {
        runCatching {
            (hostActivity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("朋友圈分析结果", text))
            Toast.makeText(hostActivity, "已复制朋友圈分析结果", Toast.LENGTH_SHORT).show()
        }.onFailure { MoodLog.w("MOMENTS_ANALYSIS_COPY_FAILED ${it.javaClass.simpleName}") }
    }

    private fun shareResult(text: String) {
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            hostActivity.startActivity(Intent.createChooser(send, "分享朋友圈分析结果"))
        }.onFailure {
            MoodLog.w("MOMENTS_ANALYSIS_SHARE_FAILED ${it.javaClass.simpleName}")
            Toast.makeText(hostActivity, "暂时无法打开系统分享面板", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showHistory() {
        val records = history.load(postId)
        if (records.isEmpty()) {
            Toast.makeText(hostActivity, "这条朋友圈还没有分析历史", Toast.LENGTH_SHORT).show()
            return
        }
        val content = LinearLayout(hostActivity).apply { orientation = LinearLayout.VERTICAL }
        val dialogStyle = AppDialog(hostActivity)
        lateinit var historyDialog: android.app.AlertDialog
        records.forEachIndexed { index, record ->
            val item = LinearLayout(hostActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dialogStyle.theme.dp(9), dialogStyle.theme.dp(7),
                    dialogStyle.theme.dp(9), dialogStyle.theme.dp(7))
                background = dialogStyle.theme.shape(dialogStyle.theme.card, 12, dialogStyle.theme.border)
            }
            val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(record.createdAt))
            item.addView(dialogStyle.theme.label("${index + 1}. $time · ${record.scope}", 12f,
                dialogStyle.theme.accent, bold = true))
            item.addView(dialogStyle.theme.label(record.result.lineSequence().drop(1).take(3)
                .joinToString("\n").take(240), 12f, dialogStyle.theme.muted).apply {
                maxLines = 4; ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dialogStyle.theme.dp(4) })
            val actions = LinearLayout(hostActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END
            }
            val viewButton = dialogStyle.theme.action("查看", quiet = true) { }
            viewButton.textSize = 12f; viewButton.minHeight = dialogStyle.theme.dp(34)
            viewButton.setOnClickListener { showHistoryRecord(record) }
            val deleteButton = dialogStyle.theme.action("删除", quiet = true) { }
            deleteButton.textSize = 12f; deleteButton.minHeight = dialogStyle.theme.dp(34)
            deleteButton.setTextColor(dialogStyle.theme.error)
            deleteButton.contentDescription = "删除 $time 的这条朋友圈分析记录"
            deleteButton.setOnClickListener {
                history.deleteEntry(postId, record.id)
                historyDialog.dismiss()
                showHistory()
            }
            actions.addView(viewButton, LinearLayout.LayoutParams(-2, -2))
            actions.addView(deleteButton, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = dialogStyle.theme.dp(6)
            })
            item.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dialogStyle.theme.dp(2) })
            content.addView(item, LinearLayout.LayoutParams(-1, -2).apply {
                if (index > 0) topMargin = dialogStyle.theme.dp(7)
            })
        }
        val scroll = ScrollView(hostActivity).apply { isFillViewport = false; addView(content) }
        scroll.layoutParams = ViewGroup.LayoutParams(-1,
            (hostActivity.resources.displayMetrics.heightPixels * 0.55f).toInt())
        historyDialog = AppDialog.builder(hostActivity).setTitle("朋友圈分析历史 · 最近 ${records.size} 次")
            .setView(scroll).setNegativeButton("关闭", null).setPositiveButton("清空全部历史", null).create()
        historyDialog.setOnShowListener {
            historyDialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                historyDialog.dismiss(); confirmClearAllHistory()
            }
        }
        historyDialog.show()
    }

    private fun showHistoryRecord(record: MomentsAnalysisHistoryStore.Record) {
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(record.createdAt))
        val mood = record.asMood()
        val imageStatus = record.result.lineSequence().drop(1)
            .firstOrNull { it.startsWith("已读") || it.contains("图片") }.orEmpty()
        val display = ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings()
        val card = FrostedAnalysisView(hostActivity, momentsSurface = true).apply {
            textSize = 13f
            setPadding(theme.dp(12), theme.dp(7), theme.dp(12), theme.dp(7))
            gravity = Gravity.TOP or Gravity.START
            setLineSpacing(theme.dp(1).toFloat(), 1f)
            setTextIsSelectable(true)
            updateOpacity(ModulePrefs.analysisSettings()?.cardOpacity ?: CardOpacity.DEFAULT,
                ModulePrefs.analysisSettings()?.cardPalette ?: CardPalette.DEFAULT)
            render(MomentsAnalysisPresentation.content(mood, display, expanded = true, imageStatus),
                AnalysisCardMotion.Change.DIRECT)
        }
        val content = LinearLayout(hostActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(card, LinearLayout.LayoutParams(-1, -2))
        }
        AppDialog.builder(hostActivity).setTitle("$time · ${record.scope}")
            .setView(content).setPositiveButton("关闭", null).show()
    }

    private fun confirmClearPostHistory() {
        AppDialog.builder(hostActivity, destructive = true).setTitle("清空本条朋友圈的历史？")
            .setMessage("仅删除这条朋友圈保存在本机的分析结果。")
            .setNegativeButton("取消", null).setPositiveButton("清空") { _, _ ->
                if (history.deletePost(postId)) Toast.makeText(hostActivity, "已清空本条历史", Toast.LENGTH_SHORT).show()
            }.show()
    }

    private fun confirmClearAllHistory() {
        AppDialog.builder(hostActivity, destructive = true).setTitle("清空全部朋友圈分析历史？")
            .setMessage("将删除本机保存的所有朋友圈分析记录。")
            .setNegativeButton("取消", null).setPositiveButton("全部清空") { _, _ ->
                if (history.clearAll()) Toast.makeText(hostActivity, "已清空全部朋友圈分析历史", Toast.LENGTH_SHORT).show()
            }.show()
    }

    fun alignToContent(parent: ViewGroup, column: View) {
        if (alignmentParent !== parent || alignmentColumn !== column) {
            removeInlineAlignmentListeners()
            alignmentParent = parent
            alignmentColumn = column
            listOfNotNull(parent, column, root).distinct().forEach {
                it.addOnLayoutChangeListener(alignmentListener)
            }
        }
        scheduleInlineAlignment()
    }

    private fun removeInlineAlignmentListeners() {
        listOfNotNull(alignmentParent, alignmentColumn, root).distinct().forEach {
            it.removeOnLayoutChangeListener(alignmentListener)
        }
    }

    private fun scheduleInlineAlignment() {
        val parent = alignmentParent ?: return
        if (alignmentPosted || removed) return
        alignmentPosted = true
        parent.post {
            alignmentPosted = false
            calibrateInlineAlignment()
        }
    }

    private fun inlineGeometry(): Pair<Rect, MomentsInlineCardLayout.Alignment>? {
        val parent = alignmentParent ?: return null
        val column = alignmentColumn ?: return null
        if (parent.width <= 0 || column.width <= 0 || !MomentsMenu.isDescendant(parent, column)) return null
        val bounds = Rect(0, 0, column.width, column.height)
        if (column !== parent) runCatching { parent.offsetDescendantRectToMyCoords(column, bounds) }
            .onFailure { return null }
        val contentLeft = bounds.left + column.paddingLeft
        val contentRight = bounds.right - column.paddingRight
        val alignment = MomentsInlineCardLayout.align(parent.width, parent.paddingLeft, parent.paddingRight,
            contentLeft, contentRight)
        return bounds to alignment
    }

    private fun calibrateInlineAlignment() {
        val parent = alignmentParent ?: return
        if (removed || root.parent !== parent) return
        val geometry = inlineGeometry() ?: return // A parent or column layout change will retry.
        val alignment = geometry.second
        val params = root.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (params.leftMargin != alignment.leftMargin || params.rightMargin != alignment.rightMargin) {
            params.leftMargin = alignment.leftMargin
            params.rightMargin = alignment.rightMargin
            root.layoutParams = params
            root.requestLayout()
            parent.requestLayout()
        }
        val diagnostic = inlineLayoutDiagnostic()
        if (diagnostic != lastAlignmentLog) {
            lastAlignmentLog = diagnostic
            MoodLog.i("MOMENTS_INLINE_ALIGNED snsId=$postId $diagnostic")
        }
    }

    fun inlineLayoutDiagnostic(): String {
        val parent = alignmentParent
        val column = alignmentColumn
        val geometry = inlineGeometry()
        val contentLeft = geometry?.first?.let { it.left + (column?.paddingLeft ?: 0) } ?: -1
        val contentRight = geometry?.first?.let { it.right - (column?.paddingRight ?: 0) } ?: -1
        val expectedWidth = geometry?.second?.width ?: -1
        val params = root.layoutParams as? ViewGroup.MarginLayoutParams
        return "parentWidth=${parent?.width ?: 0} contentLeft=$contentLeft contentRight=$contentRight " +
            "cardLeftMargin=${params?.leftMargin ?: -1} cardRightMargin=${params?.rightMargin ?: -1} " +
            "cardWidth=${root.width.takeIf { it > 0 } ?: expectedWidth} widthReady=${geometry != null}"
    }

    fun analyze(activity: Activity) {
        if (removed || !isCurrent()) return
        val token = begin()
        val job = analysisScope.launch {
            try {
                val settings = withContext(Dispatchers.IO) {
                    if (ModulePrefs.analysisSettings() == null) ModulePrefs.reload(force = true)
                    ModulePrefs.analysisSettings()
                } ?: error("言外设置尚未连接")
                val mediaEnabled = settings.analysisMediaEnabled && ModulePrefs.analysisMediaEnabled
                val selected = scope.selectedIndices(target.images.size)
                val captures = MutableList<String?>(target.images.size) { null }
                imageReadStatus = when {
                    selected.isNotEmpty() -> "正在读取 0/${selected.size} 张图"
                    target.images.isNotEmpty() -> "已读 0/0 张图 · 本次范围仅文字"
                    else -> ""
                }
                if (mediaEnabled) selected.forEach { index ->
                    val image = target.images[index]
                    captures[index] = runCatching { MediaImage.capture(image) }
                        .onSuccess { uri -> MoodLog.i("MOMENTS_IMAGE_CAPTURED snsId=$postId index=$index bytes=${MediaImage.dataUriBytes(uri)}") }
                        .onFailure { error -> MoodLog.w("MOMENTS_IMAGE_CAPTURE_FAILED snsId=$postId index=$index reason=${error.javaClass.simpleName}") }
                        .getOrNull()
                }
                val readCount = selected.count { captures[it] != null }
                if (selected.isNotEmpty()) imageReadStatus = "已读 $readCount/${selected.size} 张图" +
                    if (readCount < selected.size) " · 图片读取失败，点击重试" else ""
                if (!mediaEnabled && selected.isNotEmpty()) imageReadStatus =
                    "已读 0/${selected.size} 张图 · 图片分析已关闭"
                val unavailable = selected.any { captures[it] == null }
                var input = target.post.analysisInput(imageDataUris = captures, imageUnavailable = unavailable, scope = scope)
                if (!mediaEnabled && !scope.text && selected.isNotEmpty()) {
                    update(token, "图片分析已关闭；请先开启图片分析再试")
                    return@launch
                }
                val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.latestKnownAccount() }
                val key = ReplyContactKey.of(account, target.post.authorUsername)
                if (key != null) {
                    val profile = withContext(Dispatchers.IO) {
                        val background = runCatching { ReplyIdentityBridge.loadBackground(activity, key) }.getOrDefault(ContactBackground())
                        val facts = if (settings.profileUsage.includesAnalysis()) {
                            val page = target.post.replyContext(1).let { current ->
                                if (scope.text) current else current.copy(messages = emptyList())
                            }
                            HostMemory.reply(activity, account, page, includeStyle = false)?.turn?.forReply()?.analysisContactProfile().orEmpty()
                        } else ""
                        val voiceStyle = if (settings.styleUsage.includesAnalysis()) {
                            HostVoiceStyle.read(activity, account, target.post.authorUsername)
                                .ifBlank { HostVoiceStyle.readGeneral(activity) }
                        } else ""
                        Triple(background, facts, voiceStyle)
                    }
                    input = input.copy(background = profile.first, contactProfile = profile.second,
                        contactVoiceStyle = profile.third)
                    setProfileBound(profile.second.isNotBlank())
                    MoodLog.i("MOMENTS_PROFILE_BOUND snsId=$postId author=${target.post.authorUsername} " +
                        "talker=${target.post.talker} profileUsage=${settings.profileUsage.name} styleUsage=${settings.styleUsage.name} " +
                        "hasProfile=${profile.second.isNotBlank()} hasVoiceStyle=${profile.third.isNotBlank()}")
                } else setProfileBound(false)
                val resultMood = withContext(Dispatchers.IO) {
                    input = input.copy(ambient = ModulePrefs.replyAmbient())
                    val recorder = UsageScope.host(account, input.talker, "朋友圈分析").recorder()
                    val client = ReplyHttpClient(recordUsage = recorder)
                    AnalysisRouter.analyze(input, settings,
                        exchangeLlm = { config, payload -> client.request(config, payload) { it } },
                        mediaEnabled = { ModulePrefs.analysisMediaEnabled })
                }
                updateMood(token, resultMood)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                MoodLog.w("MOMENTS_ANALYSIS_FAILED ${error.javaClass.simpleName}")
                if (update(token, "分析失败：${error.message ?: "请检查分析模型设置后重试"}"))
                    MoodLog.i("MOMENTS_INLINE_RESULT_FAILED snsId=$postId")
            }
        }
        track(token, job)
    }

    private companion object { const val FIRST_CARD_TIP_KEY = "moments_analysis_card_tip_shown" }
}

internal class MomentsActionCard(
    private val activity: Activity,
    private var target: MomentsMenu.BoundTarget,
    private val menuRoot: LinearLayout,
    private val popupRoot: ViewGroup,
    private val improvePopup: Boolean = false,
    private val detailPopup: Boolean = false,
    private val afterDismiss: (() -> Unit)? = null,
) {
    private val nativeActions = requireNotNull(MomentsMenu.nativeMenuViews(menuRoot)) {
        "WeChat native Moments menu structure changed"
    }
    private val density = activity.resources.displayMetrics.density
    private val dark = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val popupDecor: ViewGroup = if (improvePopup) {
        popupRoot.rootView as? ViewGroup ?: findExtensionHost(menuRoot, popupRoot)
    } else if (detailPopup) popupRoot else findExtensionHost(menuRoot, popupRoot)
    private val extensionHost = popupDecor
    private val originalExtensionClipChildren = extensionHost.clipChildren
    private val originalExtensionClipToPadding = extensionHost.clipToPadding
    private var extensionRow: MomentsGlassBar? = null
    private var currentNativeStyle: MomentsNativeMenuStyle? = null
    private var originalMenuBackground: Drawable? = menuRoot.background
    private var installedMenuBackground: Drawable? = null
    private val originalMenuElevation = menuRoot.elevation
    private var originalPopupDecorBackground: Drawable? = popupDecor.background
    private val originalPopupDecorClipToOutline = popupDecor.clipToOutline
    private val originalPopupDecorElevation = popupDecor.elevation
    private var installedPopupDecorBackground: MomentsMenuGlassDrawable? = null
    private var glassDrawable: LiquidGlassDrawable? = null
    private var glassBackdropBinding: MomentsGlassBackdropBinding? = null
    private var foregroundAdapter: MomentsNativeForeground? = null
    private val nativeRowHeight = MomentsPopupNativeRowHeight()
    private var currentExpansion = MomentsPopupExpansion()
    private var expansionRequest: MomentsPopupExpansion.Request? = null
    private var originalMenuPadding = intArrayOf(menuRoot.paddingStart, menuRoot.paddingTop,
        menuRoot.paddingEnd, menuRoot.paddingBottom)
    private var replyJob: Job? = null
    private var dismissed = false
    private var dismissRequested = false
    private var detailPositionPosted = false
    private var lastDetailLayoutDiagnostic: String? = null
    private var detailDetachCheckPosted = false
    private var identity = ReplyIdentitySetting()
    private var historyLimit = ReplyHistoryLimit.DEFAULT
    private var knowledgeLabel = "知识库：读取中…"
    val postId: String get() = target.post.snsId
    internal val targetActivity: Activity get() = activity
    internal val popupAnchorSnapshot: MomentsPopupLayout.AnchorSnapshot? get() = target.popupAnchor

    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            if (!detailPopup || dismissed) return
            MoodLog.i("MOMENTS_ACTION_ATTACH kind=DETAIL ${detachDiagnostic(view)}")
            if (view === popupRoot || view === menuRoot) {
                popupRoot.postOnAnimation {
                    if (!dismissed) {
                        ensureDetailPopupInitialSize(menuRoot.height.takeIf { it > 0 } ?: dp(42))
                        positionExtension()
                    }
                }
            }
        }
        override fun onViewDetachedFromWindow(view: View) {
            val stack = if (detailPopup && view === menuRoot) {
                Throwable().stackTrace.drop(1).take(8).joinToString(">") {
                    "${it.className}.${it.methodName}:${it.lineNumber}"
                }
            } else ""
            MoodLog.i("MOMENTS_ACTION_DETACH kind=${if (detailPopup) "DETAIL" else if (improvePopup) "IMPROVE" else "LEGACY"} " +
                detachDiagnostic(view) + if (stack.isNotBlank()) " caller={$stack}" else "")
            if (detailPopup) {
                if (view === menuRoot) popupRoot.postOnAnimation {
                    if (!dismissed && !menuRoot.isAttachedToWindow && hasVisibleDetailNativeMenu()) {
                        val reattached = MomentsMenu.reattachDetachedDetailMenu(menuRoot, popupRoot)
                        MoodLog.i("MOMENTS_DETAIL_NATIVE_MENU_REATTACH attached=$reattached " +
                            "dismissRequested=$dismissRequested ${detachDiagnostic(menuRoot)}")
                        if (reattached) {
                            ensureDetailPopupInitialSize(menuRoot.height.takeIf { it > 0 } ?: dp(42))
                            popupRoot.requestLayout()
                            positionExtension()
                        }
                    }
                }
                scheduleDetailDetachCheck()
            } else finishDismiss("detached")
        }
    }
    private val geometryListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionExtension() }
    private var detailFirstDrawPositionListener: ViewTreeObserver.OnPreDrawListener? = null
    private var detailInitiallyPositioned = false
    private val detailVisibilityListener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
        if (detailPopup && !dismissed && !hasVisibleDetailNativeMenu()) {
            MoodLog.i("MOMENTS_DETAIL_MENU_DISMISS kind=DETAIL reason=nativeVisibility snsId=$postId")
            scheduleDetailDetachCheck()
        }
    }

    private fun installDetailFirstDrawPositioning() {
        if (!detailPopup || detailInitiallyPositioned || detailFirstDrawPositionListener != null) return
        val observer = popupDecor.viewTreeObserver
        if (!observer.isAlive) return
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (dismissed) {
                    removeDetailFirstDrawPositioning()
                    return true
                }
                if (!positionDetailPopup()) {
                    popupDecor.requestLayout()
                    return false
                }
                detailInitiallyPositioned = true
                removeDetailFirstDrawPositioning()
                val location = IntArray(2).also(popupDecor::getLocationOnScreen)
                MoodLog.i("MOMENTS_DETAIL_FIRST_DRAW_POSITION kind=DETAIL " +
                    "screen=${location[0]},${location[1]} positioned=true layout=NATIVE_SLOT")
                return true
            }
        }
        detailFirstDrawPositionListener = listener
        observer.addOnPreDrawListener(listener)
    }

    private fun removeDetailFirstDrawPositioning() {
        val listener = detailFirstDrawPositionListener ?: return
        detailFirstDrawPositionListener = null
        popupDecor.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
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
        dismissed = false
        dismissRequested = false
        if (detailPopup) activity.window.decorView.viewTreeObserver
            .takeIf { it.isAlive }?.addOnGlobalLayoutListener(detailVisibilityListener)
        val commentCell = nativeActions.commentCell
        val likeLabel = nativeActions.likeLabel
        val commentLabel = nativeActions.commentLabel
        val dividerTemplate = nativeActions.divider
        val style = MomentsNativeMenuStyle.read(menuRoot, likeLabel, commentLabel, dividerTemplate,
            dark, density)
        applyNativeMenuBackground()
        if (foregroundAdapter?.matches(likeLabel, commentLabel, dividerTemplate) != true) {
            foregroundAdapter?.restore()
            foregroundAdapter = MomentsNativeForeground(menuRoot, likeLabel, commentLabel, dividerTemplate)
        }
        foregroundAdapter?.apply(style)
        applyPopupGlass(style)
        glassBackdropBinding?.request()
        currentNativeStyle = style
        val height = commentCell?.height?.takeIf { it > 0 }
            ?: commentCell?.measuredHeight?.takeIf { it > 0 }
            ?: menuRoot.height.takeIf { it > 0 }
            ?: menuRoot.measuredHeight.takeIf { it > 0 }
            ?: commentCell?.layoutParams?.height?.takeIf { it > 0 }
            ?: menuRoot.layoutParams?.height?.takeIf { it > 0 }
            ?: dp(42)
        val dividerWidth = style.dividerWidth.coerceAtLeast(1)
        val dividerHeight = style.dividerHeight.takeIf { it > 0 }
            ?: (height * 0.48f).toInt().coerceAtLeast(dp(12))
        if (detailPopup) {
            ensureDetailPopupInitialSize(height)
            installDetailFirstDrawPositioning()
        }
        extensionRow?.let { existing ->
            if (existing.parent === extensionHost) {
                existing.setNativeStyle(style)
                if (menuRoot.width > 0) existing.alignActionGeometry(menuRoot.width, dividerWidth,
                    dividerHeight)
                existing.ensureVisible(height)
                positionExtension()
                if (improvePopup) beginPopupExpansion(measurePopupLayout().totalHeight)
                existing.logOpened("reused")
                MoodLog.i("MOMENTS_GLASS_CARD state=${glassDiagnostic()} ${foregroundAdapter?.diagnostic()} " +
                    "rowsGap=0 contiguous=true ${popupGeometryState()}")
                return
            }
        }
        val bar = MomentsGlassBar(activity, style, ::popupGeometryState).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            setPadding(0, 0, 0, 0)
            elevation = 0f
        }
        val actionWidths = if (menuRoot.width > 0) {
            MomentsGlassBarLayout.actionWidths(menuRoot.width, dividerWidth)
        } else listOf(1, 1)
        bar.weightSum = actionWidths.sum().toFloat()
        MOMENTS_ACTION_OPTIONS.forEachIndexed { index, option ->
            if (index > 0) {
                bar.addView(View(activity).apply {
                    tag = "moments-native-divider"
                    background = ColorDrawable(Color.TRANSPARENT)
                    isClickable = false
                    isFocusable = false
                }, LinearLayout.LayoutParams(dividerWidth, dividerHeight))
            }
            val textStyle = if (index == 0) style.likeText else style.commentText
            val button = LinearLayout(activity).apply {
                tag = index
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isBaselineAligned = false
                isClickable = true
                isFocusable = true
                contentDescription = option.label
                val ripple = if (MomentsGlassPalette.contrastRatio(textStyle.color, style.fillColor) > 5.0) {
                    if ((textStyle.color and 0x00FFFFFF) > 0x007F7F7F) 0x33FFFFFF else 0x22000000
                } else 0x33000000
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(ripple), ColorDrawable(Color.TRANSPARENT),
                    ReplyTheme(activity).shape(Color.WHITE, 8))
                setOnClickListener { dispatch(option.action) }
                val icon = ImageView(activity).apply {
                    tag = "moments-native-icon"
                    setImageDrawable(MomentsActionIconDrawable(density, option.action, textStyle.color))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(icon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(4) })
                val label = TextView(activity).apply {
                    tag = "moments-native-label"
                    text = option.label
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    maxLines = 1
                    setTextColor(textStyle.color)
                    typeface = textStyle.typeface
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textStyle.sizePx)
                    setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE)
                    setPadding(0, 0, 0, 0)
                }
                addView(label, LinearLayout.LayoutParams(0, -1, 1f))
            }
            bar.addView(button, LinearLayout.LayoutParams(0, height, actionWidths[index].toFloat()))
        }
        bar.tag = MOMENTS_ACTION_OPTIONS.map { it.label }
        extensionRow = bar
        popupRoot.addOnAttachStateChangeListener(detachListener)
        menuRoot.addOnAttachStateChangeListener(detachListener)
        menuRoot.addOnLayoutChangeListener(geometryListener)
        extensionHost.addOnLayoutChangeListener(geometryListener)
        extensionHost.clipChildren = false
        extensionHost.clipToPadding = false
        attachExtension(bar, height)
        positionExtension()
        when {
            detailPopup -> bar.animateDetailPopupEntrance(height, menuRoot,
                MomentsMenu.detailPopupNativeAnimationCaptured(menuRoot))
            improvePopup -> bar.animateImprovePopupEntrance(height)
            else -> bar.animateEntrance(height)
        }
        if (improvePopup) beginPopupExpansion(measurePopupLayout().totalHeight)
        bar.logOpened("first")
        MoodLog.i("MOMENTS_NATIVE_MENU_LAYOUT kind=${nativeActions.layout.name} root=${menuRoot.id} " +
            "likeCell=${nativeActions.likeCell.id} likeIcon=${nativeActions.likeIcon.id} " +
            "likeLabel=${nativeActions.likeLabel.id} commentCell=${nativeActions.commentCell.id} " +
            "commentIcon=${nativeActions.commentIcon.id} commentLabel=${nativeActions.commentLabel.id} " +
            "divider=${nativeActions.divider.id}")
        MoodLog.i("MOMENTS_NATIVE_MENU_STYLE fill=${Integer.toHexString(style.fillColor)} fillSource=${style.fillSource} " +
            "ink=${Integer.toHexString(style.likeText.color)},${Integer.toHexString(style.commentText.color)} " +
            "textSizePx=${style.likeText.sizePx},${style.commentText.sizePx} " +
            "typeface=${style.likeText.typeface?.style},${style.commentText.typeface?.style} " +
            "radiusPx=${style.cornerRadiusPx} radiusSource=${style.radiusSource} " +
            "divider=${Integer.toHexString(style.dividerColor)} dividerSource=${style.dividerSource} " +
            "dividerSize=${style.dividerWidth}x${dividerHeight} rowGap=${MomentsGlassBarLayout.ROW_GAP_DP}dp " +
            "${foregroundAdapter?.diagnostic()} rowsGap=0 contiguous=true glass=${glassDiagnostic()} " +
            "children=${bar.presentationState()}")
    }

    private fun applyNativeMenuBackground() {
        if (installedMenuBackground == null || menuRoot.background !== installedMenuBackground) {
            originalMenuBackground = menuRoot.background
            originalMenuPadding = intArrayOf(menuRoot.paddingStart, menuRoot.paddingTop,
                menuRoot.paddingEnd, menuRoot.paddingBottom)
            installedMenuBackground = null
        }
        val replacement = installedMenuBackground ?: ColorDrawable(Color.TRANSPARENT)
        menuRoot.background = replacement
        menuRoot.setPaddingRelative(originalMenuPadding[0], originalMenuPadding[1],
            originalMenuPadding[2], originalMenuPadding[3])
        menuRoot.elevation = 0f
        installedMenuBackground = replacement
    }

    private fun restoreNativeMenuBackground() {
        val installed = installedMenuBackground
        if (installed != null && menuRoot.background === installed) {
            menuRoot.background = originalMenuBackground
            menuRoot.setPaddingRelative(originalMenuPadding[0], originalMenuPadding[1],
                originalMenuPadding[2], originalMenuPadding[3])
        }
        if (menuRoot.elevation == 0f) menuRoot.elevation = originalMenuElevation
        installedMenuBackground = null
    }

    private fun applyPopupGlass(style: MomentsNativeMenuStyle) {
        if (installedPopupDecorBackground == null || popupDecor.background !== installedPopupDecorBackground) {
            originalPopupDecorBackground = popupDecor.background
            installedPopupDecorBackground = null
            glassDrawable = null
        }
        val glass = glassDrawable ?: LiquidGlass.surface(
            popupDecor,
            radiusDp = MomentsGlassPalette.PANEL_RADIUS_DP,
            fill = MomentsGlassPalette.fill(dark),
            tintAlpha = MomentsGlassPalette.GLASS_TINT_ALPHA,
            border = MomentsGlassPalette.border(dark),
        ).also { created ->
            glassDrawable = created
            glassBackdropBinding?.close()
            glassBackdropBinding = MomentsGlassBackdropBinding(popupDecor, activity.window.decorView, created)
        }
        val installed = installedPopupDecorBackground ?: MomentsMenuGlassDrawable(
            glass = glass,
            density = density,
            radiusPx = style.cornerRadiusPx,
            dividerColor = style.dividerColor,
            geometry = {
                val bounds = menuBoundsInPopup()
                MomentsMenuGlassDrawable.Geometry(bounds.left + bounds.width() / 2f, bounds.bottom.toFloat())
            },
        ).also { installedPopupDecorBackground = it }
        popupDecor.background = installed
        popupDecor.clipToOutline = false
        popupDecor.elevation = if (detailPopup) originalPopupDecorElevation
            else maxOf(popupDecor.elevation, dp(4).toFloat())
        popupDecor.invalidate()
    }

    private fun restorePopupGlass() {
        val installed = installedPopupDecorBackground
        if (installed != null && popupDecor.background === installed)
            popupDecor.background = originalPopupDecorBackground
        glassBackdropBinding?.close()
        glassBackdropBinding = null
        glassDrawable?.setBackdrop(null)
        glassDrawable = null
        installedPopupDecorBackground = null
        popupDecor.clipToOutline = originalPopupDecorClipToOutline
        popupDecor.elevation = originalPopupDecorElevation
    }

    private fun ensureDetailPopupInitialSize(nativeRowHeight: Int) {
        if (!detailPopup || popupDecor !== popupRoot) return
        val extensionHeight = extensionRow?.layoutParams?.height?.takeIf { it > 0 } ?: nativeRowHeight
        val nativeHeight = menuRoot.height.takeIf { it > 0 }
            ?: menuRoot.measuredHeight.takeIf { it > 0 } ?: nativeRowHeight
        val targetHeight = MomentsPopupLayout.twoRowHeight(nativeHeight, extensionHeight,
            dp(MomentsGlassBarLayout.ROW_GAP_DP)) ?: return
        val params = popupDecor.layoutParams ?: return
        var changed = false
        if (params.width != menuRoot.width && menuRoot.width > 0) {
            params.width = menuRoot.width
            changed = true
        }
        if (params.height != targetHeight) {
            params.height = targetHeight
            changed = true
        }
        if (changed) popupDecor.layoutParams = params
    }

    private fun detachDiagnostic(view: View): String {
        val parent = view.parent as? View
        val parentParent = parent?.parent as? View
        return "view=${view.javaClass.name} id=${view.id} tag=${view.tag} " +
            "isWrapper=${view === popupRoot} isMenu=${view === menuRoot} " +
            "isExtension=${view === extensionRow} attached=${view.isAttachedToWindow} " +
            "windowToken=${view.windowToken != null} " +
            "shown=${view.isShown} parent=${parent?.javaClass?.name ?: "none"} " +
            "childIndex=${(parent as? ViewGroup)?.indexOfChild(view) ?: -1} " +
            "parentParent=${parentParent?.javaClass?.name ?: "none"} " +
            "parentAttached=${parent?.isAttachedToWindow == true} " +
            "parentParentAttached=${parentParent?.isAttachedToWindow == true}"
    }

    // WeChat 8.0.78's $64 opens `t`; $65 sets it GONE only after the native close animation.
    // The wrapper can remain attached while `t` is transiently detached from its child array.
    private fun hasVisibleDetailNativeMenu(): Boolean = detailPopup &&
        MomentsMenu.detailMenuIsShowing(menuRoot)

    private fun scheduleDetailDetachCheck() {
        if (!detailPopup || dismissed || detailDetachCheckPosted) return
        detailDetachCheckPosted = true
        activity.window.decorView.postDelayed({
            detailDetachCheckPosted = false
            if (dismissed) return@postDelayed
            val nativeVisible = hasVisibleDetailNativeMenu()
            val activityFinishing = activity.isFinishing || activity.isDestroyed
            val hostAttached = MomentsMenu.detailOverlayHostIsAttached(menuRoot)
            when (MomentsPopupLayout.detailDetachAction(
                nativeMenuVisible = nativeVisible,
                wrapperHasParent = popupRoot.parent != null,
                wrapperAttached = popupRoot.isAttachedToWindow,
                nativeHostAttached = hostAttached,
                nativeMenuAttached = menuRoot.isAttachedToWindow,
                activityFinishing = activityFinishing,
            )) {
                MomentsPopupLayout.DetailDetachAction.RESTORE_NATIVE -> {
                    val source = if (!nativeVisible) "nativeVisibility" else if (dismissRequested)
                        "detachedAfterDismissRequest" else "activityFinishing"
                    finishDismiss(source)
                }
                MomentsPopupLayout.DetailDetachAction.WAIT_FOR_HOST -> {
                    MoodLog.i("MOMENTS_DETAIL_DETACH_WAIT_HOST kind=DETAIL nativeVisible=true " +
                        "dismissRequested=$dismissRequested ${detachDiagnostic(popupRoot)}")
                    scheduleDetailDetachCheck()
                }
                MomentsPopupLayout.DetailDetachAction.REATTACH -> {
                    val reattached = MomentsMenu.reattachDetailOverlay(menuRoot, popupRoot)
                    MoodLog.i("MOMENTS_DETAIL_DETACH_DEFERRED kind=DETAIL " +
                        "nativeVisible=true wrapperReattached=$reattached dismissRequested=$dismissRequested " +
                        "${detachDiagnostic(popupRoot)}")
                    if (reattached) {
                        ensureDetailPopupInitialSize(menuRoot.height.takeIf { it > 0 } ?: dp(42))
                        popupRoot.requestLayout()
                        popupRoot.postOnAnimation { positionDetailPopup() }
                    } else if (MomentsMenu.detailOverlayHostIsAttached(menuRoot)) {
                        scheduleDetailDetachCheck()
                    } else {
                        MoodLog.i("MOMENTS_DETAIL_DETACH_WAIT_HOST kind=DETAIL nativeVisible=true " +
                            "dismissRequested=$dismissRequested ${detachDiagnostic(popupRoot)}")
                        scheduleDetailDetachCheck()
                    }
                }
                MomentsPopupLayout.DetailDetachAction.REATTACH_MENU -> {
                    val reattached = MomentsMenu.reattachDetachedDetailMenu(menuRoot, popupRoot)
                    MoodLog.i("MOMENTS_DETAIL_NATIVE_MENU_REATTACH attached=$reattached " +
                        "dismissRequested=$dismissRequested ${detachDiagnostic(menuRoot)}")
                    if (reattached) {
                        ensureDetailPopupInitialSize(menuRoot.height.takeIf { it > 0 } ?: dp(42))
                        popupRoot.requestLayout()
                        popupRoot.postOnAnimation {
                            positionExtension()
                            positionDetailPopup()
                        }
                    } else {
                        scheduleDetailDetachCheck()
                    }
                }
                MomentsPopupLayout.DetailDetachAction.KEEP -> {
                    MoodLog.i("MOMENTS_DETAIL_DETACH_DEFERRED kind=DETAIL nativeVisible=true " +
                        "dismissRequested=$dismissRequested ${detachDiagnostic(popupRoot)} ${detachDiagnostic(menuRoot)}")
                    if (!popupRoot.isAttachedToWindow) scheduleDetailDetachCheck()
                }
            }
        }, DETAIL_DETACH_GRACE_MS)
    }

    private fun glassDiagnostic(): String {
        val menu = menuBoundsInPopup()
        return "unifiedGlass=${popupDecor.background === installedPopupDecorBackground} " +
            "backdrop=${installedPopupDecorBackground?.hasBackdrop == true} " +
            "fill=${Integer.toHexString(MomentsGlassPalette.fill(dark))} " +
            "border=${Integer.toHexString(MomentsGlassPalette.border(dark))} " +
            "radiusPx=${MomentsGlassPalette.PANEL_RADIUS_DP * density} rowsGap=0 " +
            "nativeRow=${menu.top}..${menu.bottom} hostHeight=${popupDecor.height} " +
            "hostBackgroundRestorable=${originalPopupDecorBackground != null}"
    }

    fun dismiss() {
        if (dismissed || dismissRequested) return
        if (hasVisibleNativeSurface()) {
            dismissRequested = true
            expansionRequest = null
            MoodLog.i("MOMENTS_DISMISS_DEFERRED nativeVisible=true originalStyleHeldUntilHidden=true " +
                "kind=${if (detailPopup) "DETAIL" else if (improvePopup) "IMPROVE" else "LEGACY"} snsId=$postId")
            return
        }
        finishDismiss("immediate")
    }

    fun dismissAfterNativeClose(): Boolean {
        dismiss()
        return dismissed
    }

    fun dismissImmediately() = finishDismiss("replacementOrFailure")

    private fun hasVisibleNativeSurface(): Boolean = if (detailPopup) {
        hasVisibleDetailNativeMenu()
    } else popupRoot.isAttachedToWindow && popupRoot.isShown &&
        menuRoot.isAttachedToWindow && menuRoot.isShown

    private fun finishDismiss(source: String) {
        if (dismissed) return
        dismissed = true
        dismissRequested = false
        removeDetailFirstDrawPositioning()
        if (detailPopup) activity.window.decorView.viewTreeObserver
            .takeIf { it.isAlive }?.removeOnGlobalLayoutListener(detailVisibilityListener)
        popupRoot.removeOnAttachStateChangeListener(detachListener)
        menuRoot.removeOnAttachStateChangeListener(detachListener)
        menuRoot.removeOnLayoutChangeListener(geometryListener)
        extensionHost.removeOnLayoutChangeListener(geometryListener)
        extensionRow?.let { (it.parent as? ViewGroup)?.removeView(it) }
        extensionRow = null
        if (!extensionHost.clipChildren) extensionHost.clipChildren = originalExtensionClipChildren
        if (!extensionHost.clipToPadding) extensionHost.clipToPadding = originalExtensionClipToPadding
        foregroundAdapter?.restore()
        foregroundAdapter = null
        restoreNativeMenuHeight()
        restoreNativeMenuBackground()
        restorePopupGlass()
        runCatching { afterDismiss?.invoke() }.onFailure {
            MoodLog.w("MOMENTS_DETAIL_OVERLAY_RESTORE_FAILED kind=DETAIL ${it.javaClass.simpleName}")
        }
        currentNativeStyle = null
        expansionRequest = null
        if (replyJob?.isActive != true) scope.cancel()
        MomentsMenu.onDismiss(menuRoot, this)
        if (detailPopup) MoodLog.i("MOMENTS_DETAIL_MENU_DISMISS kind=DETAIL snsId=$postId " +
            "restored=true source=$source nativeParentPreserved=true")
    }

    fun refresh(bound: MomentsMenu.BoundTarget) { if (bound.post.snsId == postId) target = bound }
    fun isAttached(): Boolean {
        val nativeVisible = if (detailPopup) MomentsMenu.detailMenuIsShowing(menuRoot)
            else menuRoot.isAttachedToWindow && menuRoot.isShown
        return !dismissed && !dismissRequested && extensionRow?.parent === extensionHost &&
            popupRoot.isAttachedToWindow && popupRoot.isShown && nativeVisible &&
            (!improvePopup || extensionRow?.windowToken === menuRoot.windowToken)
    }

    internal fun measurePopupLayout(): MomentsPopupLayout.Size {
        check(improvePopup) { "Only Improve popup cards have a popup window layout" }
        val bar = requireNotNull(extensionRow) { "Moments glass row is missing" }
        check(bar.parent === popupDecor) { "Moments glass row is outside the popup decor" }
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        menuRoot.measure(unspecified, unspecified)
        val nativeHeight = menuRoot.measuredHeight
        pinNativeMenuHeight(nativeHeight)
        if (popupRoot !== popupDecor) popupRoot.measure(unspecified, unspecified)
        val width = maxOf(menuRoot.measuredWidth, popupRoot.measuredWidth)
        bar.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), unspecified)
        val contentHeight = popupRoot.measuredHeight
        val contentWidth = popupRoot.measuredWidth
        val barHeight = bar.layoutParams?.height?.takeIf { it > 0 } ?: bar.measuredHeight
        return MomentsPopupLayout.measure(
            nativeWidth = width,
            nativeHeight = nativeHeight,
            barHeight = barHeight,
            gap = dp(MomentsGlassBarLayout.ROW_GAP_DP),
            contentHeight = contentHeight,
            contentWidth = contentWidth,
        )
    }

    private fun pinNativeMenuHeight(measuredHeight: Int) {
        val params = requireNotNull(menuRoot.layoutParams) { "Native Moments row has no layout params" }
        val fixedHeight = nativeRowHeight.pin(params.height, measuredHeight)
        if (params.height != fixedHeight) {
            params.height = fixedHeight
            menuRoot.layoutParams = params
        }
    }

    private fun restoreNativeMenuHeight() {
        val params = menuRoot.layoutParams ?: return
        val restoredHeight = nativeRowHeight.restore(params.height)
        if (params.height != restoredHeight) {
            params.height = restoredHeight
            menuRoot.layoutParams = params
        }
    }

    internal fun beginPopupExpansion(targetHeight: Int): MomentsPopupExpansion.Request {
        val request = currentExpansion.begin(targetHeight)
        expansionRequest = request
        return request
    }

    internal fun isPopupExpansionCurrent(request: MomentsPopupExpansion.Request) =
        !dismissed && !dismissRequested && expansionRequest == request && currentExpansion.isCurrent(request)

    internal fun popupExpansionNeedsRetry(request: MomentsPopupExpansion.Request, attempt: Int,
        hostHeight: Int, barVisible: Boolean) = currentExpansion.needsRetry(request, attempt, hostHeight, barVisible)

    internal fun isPopupResizeReady(): Boolean = !dismissed && !dismissRequested && improvePopup &&
        extensionRow?.parent === popupDecor && menuRoot.parent != null

    internal fun isGlassBarInPopup(size: MomentsPopupLayout.Size): Boolean {
        val bar = extensionRow ?: return false
        val visibleRect = Rect()
        val visible = bar.getGlobalVisibleRect(visibleRect) && !visibleRect.isEmpty
        val sameParent = bar.parent === popupDecor
        val sameWindow = bar.windowToken != null && bar.windowToken === menuRoot.windowToken
        return size.totalHeight <= popupDecor.height && MomentsPopupLayout.containsBar(
            hostHeight = popupDecor.height,
            barTop = bar.top,
            barBottom = bar.bottom,
            visibleRectNonEmpty = visible,
            sameParent = sameParent,
            sameWindow = sameWindow,
        )
    }

    internal fun repositionExtension() = positionExtension()

    internal fun nativeMenuScreenTop(): Int = IntArray(2).also(menuRoot::getLocationOnScreen)[1]

    internal fun nativeMenuTopInPopup(): Int = menuBoundsInPopup().top

    internal fun popupDecorScreenTop(): Int = IntArray(2).also(popupDecor::getLocationOnScreen)[1]

    internal fun popupGeometryState(): String {
        val bar = extensionRow
        val menuBounds = menuBoundsInPopup()
        val visibleRect = Rect()
        val visible = bar?.getGlobalVisibleRect(visibleRect) == true && !visibleRect.isEmpty
        val barTop = bar?.top ?: -1
        val barBottom = bar?.bottom ?: -1
        val gap = when {
            barTop >= menuBounds.bottom -> barTop - menuBounds.bottom
            barBottom <= menuBounds.top -> menuBounds.top - barBottom
            else -> -1
        }
        val menuPath = generateSequence(menuRoot as View) { it.parent as? View }
            .takeWhile { it !== popupDecor }
            .joinToString(">") { view ->
                val params = view.layoutParams
                val gravity = (params as? FrameLayout.LayoutParams)?.gravity ?: -1
                "${view.javaClass.simpleName}[${view.top},${view.bottom},lp=${params?.javaClass?.simpleName}," +
                    "h=${params?.height},gravity=$gravity]"
            }
        return "menuTop=${menuBounds.top} menuBottom=${menuBounds.bottom} " +
            "nativeDividerCenter=${nativeDividerCenter(menuRoot.width)} dividerCenterIgnoredForWeights=true " +
            "barTop=$barTop barBottom=$barBottom gap=$gap rowGap=${MomentsGlassBarLayout.ROW_GAP_DP}dp " +
            "contiguous=${gap == 0} hostHeight=${popupDecor.height} " +
            "visibleRect=$visible:${visibleRect.toShortString()} glass={${glassDiagnostic()}} " +
            "nativeForeground={${foregroundAdapter?.diagnostic() ?: "restored"}} menuPath=$menuPath"
    }

    internal fun presentationState(): String = extensionRow?.presentationState() ?: "missing"

    private fun attachExtension(bar: LinearLayout, rowHeight: Int) {
        val reservedHeight = if (detailPopup) rowHeight.coerceAtLeast(1) else ViewGroup.LayoutParams.WRAP_CONTENT
        val params = when (val host = extensionHost) {
            is LinearLayout -> LinearLayout.LayoutParams(menuRoot.width.takeIf { it > 0 } ?: ViewGroup.LayoutParams.MATCH_PARENT,
                reservedHeight).apply { topMargin = dp(MomentsGlassBarLayout.ROW_GAP_DP) }
            is FrameLayout -> FrameLayout.LayoutParams(menuRoot.width.takeIf { it > 0 } ?: ViewGroup.LayoutParams.MATCH_PARENT,
                reservedHeight, Gravity.TOP or Gravity.START)
            is android.widget.RelativeLayout -> android.widget.RelativeLayout.LayoutParams(
                menuRoot.width.takeIf { it > 0 } ?: ViewGroup.LayoutParams.MATCH_PARENT,
                reservedHeight)
            else -> ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, reservedHeight)
        }
        extensionHost.addView(bar, params)
    }

    private fun positionExtension() {
        if (dismissed || dismissRequested) return
        val bar = extensionRow ?: return
        if (bar.parent !== extensionHost || menuRoot.width <= 0 || menuRoot.height <= 0) return
        currentNativeStyle?.let { style ->
            val rowHeight = bar.layoutParams?.height?.takeIf { it > 0 } ?: bar.measuredHeight
            val dividerHeight = style.dividerHeight.takeIf { it > 0 }
                ?: (rowHeight * 0.48f).toInt().coerceAtLeast(dp(12))
            bar.alignActionGeometry(menuRoot.width, style.dividerWidth.coerceAtLeast(1), dividerHeight)
        }
        val branch = branchWithinHost(menuRoot, extensionHost)
        val menuBounds = if (extensionHost === popupDecor) menuBoundsInPopup() else Rect(0, 0, menuRoot.width, menuRoot.height).also {
            if (menuRoot !== extensionHost) extensionHost.offsetDescendantRectToMyCoords(menuRoot, it)
        }
        val rowHeight = bar.height.takeIf { it > 0 } ?: bar.layoutParams?.height?.takeIf { it > 0 } ?: bar.measuredHeight
        val gap = dp(MomentsGlassBarLayout.ROW_GAP_DP)
        if (detailPopup) {
            val targetHeight = MomentsPopupLayout.twoRowHeight(menuRoot.height, rowHeight, gap) ?: return
            val hostParams = popupDecor.layoutParams
            if (hostParams != null && (hostParams.width != menuRoot.width || hostParams.height != targetHeight)) {
                hostParams.width = menuRoot.width
                hostParams.height = targetHeight
                popupDecor.layoutParams = hostParams
            }
            scheduleDetailPosition()
        }
        val predictedHeight = if (detailPopup) menuRoot.height + gap + rowHeight.coerceAtLeast(1) else extensionHost.height
        val placement = MomentsPopupLayout.placeBar(menuBounds.top, menuBounds.bottom,
            maxOf(extensionHost.height, predictedHeight), rowHeight.coerceAtLeast(1), gap)
        val width = menuRoot.width
        var changed = false
        var params = bar.layoutParams
        when {
            extensionHost is LinearLayout && extensionHost.orientation == LinearLayout.VERTICAL -> {
                val index = extensionHost.indexOfChild(branch)
                if (index >= 0 && extensionHost.indexOfChild(bar) != index + 1) {
                    (bar.parent as? ViewGroup)?.removeView(bar)
                    extensionHost.addView(bar, index + 1, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { topMargin = dp(MomentsGlassBarLayout.ROW_GAP_DP) })
                    params = bar.layoutParams
                    changed = true
                } else if (params is LinearLayout.LayoutParams && params.width != width) {
                    params.width = width
                    changed = true
                }
            }
            params is FrameLayout.LayoutParams -> {
                if (params.width != width || params.leftMargin != menuBounds.left || params.topMargin != placement.top) {
                    params.width = width
                    params.leftMargin = menuBounds.left
                    params.topMargin = placement.top
                    changed = true
                }
            }
            params is android.widget.RelativeLayout.LayoutParams -> {
                val oldWidth = params.width
                val oldLeft = params.leftMargin
                val oldTop = params.topMargin
                val oldBottom = params.bottomMargin
                val oldAbove = params.getRule(android.widget.RelativeLayout.ABOVE)
                val oldBelow = params.getRule(android.widget.RelativeLayout.BELOW)
                val oldAlignStart = params.getRule(android.widget.RelativeLayout.ALIGN_START)
                val desiredRule = if (placement.side == MomentsPopupLayout.Side.ABOVE)
                    android.widget.RelativeLayout.ABOVE else android.widget.RelativeLayout.BELOW
                if (branch.id != View.NO_ID && extensionHost.indexOfChild(branch) >= 0) {
                    params.removeRule(android.widget.RelativeLayout.BELOW)
                    params.removeRule(android.widget.RelativeLayout.ABOVE)
                    params.addRule(desiredRule, branch.id)
                    params.addRule(android.widget.RelativeLayout.ALIGN_START, branch.id)
                    params.topMargin = if (placement.side == MomentsPopupLayout.Side.BELOW)
                        dp(MomentsGlassBarLayout.ROW_GAP_DP) else 0
                    params.bottomMargin = if (placement.side == MomentsPopupLayout.Side.ABOVE)
                        dp(MomentsGlassBarLayout.ROW_GAP_DP) else 0
                } else {
                    params.leftMargin = menuBounds.left
                    params.topMargin = placement.top
                }
                params.width = width
                changed = oldWidth != params.width || oldLeft != params.leftMargin || oldTop != params.topMargin ||
                    oldBottom != params.bottomMargin || oldAbove != params.getRule(android.widget.RelativeLayout.ABOVE) ||
                    oldBelow != params.getRule(android.widget.RelativeLayout.BELOW) ||
                    oldAlignStart != params.getRule(android.widget.RelativeLayout.ALIGN_START)
            }
            params is ViewGroup.MarginLayoutParams -> {
                if (params.width != width || params.topMargin != placement.top || params.leftMargin != menuBounds.left) {
                    params.width = width
                    params.topMargin = placement.top
                    params.leftMargin = menuBounds.left
                    changed = true
                }
            }
        }
        if (extensionHost.indexOfChild(bar) != extensionHost.childCount - 1) {
            bar.bringToFront()
            changed = true
        }
        if (changed) {
            if (extensionHost.indexOfChild(bar) >= 0) bar.layoutParams = params
            bar.requestLayout()
            extensionHost.requestLayout()
        }
    }

    private fun menuBoundsInPopup() = Rect(0, 0, menuRoot.width, menuRoot.height).also { bounds ->
        if (menuRoot !== popupDecor && menuRoot.isAttachedToWindow) {
            val descendant = MomentsMenu.isDescendant(popupDecor, menuRoot)
            if (descendant) {
                runCatching { popupDecor.offsetDescendantRectToMyCoords(menuRoot, bounds) }
            } else {
                val menuLocation = IntArray(2).also(menuRoot::getLocationOnScreen)
                val popupLocation = IntArray(2).also(popupDecor::getLocationOnScreen)
                bounds.offset(menuLocation[0] - popupLocation[0], menuLocation[1] - popupLocation[1])
            }
        }
    }

    private fun scheduleDetailPosition() {
        if (!detailPopup || detailPositionPosted || dismissed || dismissRequested) return
        detailPositionPosted = true
        popupDecor.postOnAnimation {
            detailPositionPosted = false
            positionDetailPopup()
        }
    }

    private fun positionDetailPopup(): Boolean {
        if (!detailPopup || dismissed || dismissRequested || popupDecor.parent == null) return false
        val bar = extensionRow ?: return false
        // RelativeLayout lays the complete card out in native `t`'s slot. Translating it
        // outside that slot bypasses drawing clips but cannot bypass ancestor touch bounds.
        // Keep the first-draw gate until both rows and their host have finished normal layout.
        if (popupDecor.translationX != 0f || popupDecor.translationY != 0f ||
            !popupDecor.isLaidOut || popupDecor.isLayoutRequested ||
            !menuRoot.isLaidOut || menuRoot.isLayoutRequested || !bar.isLaidOut || bar.isLayoutRequested) return false
        val bounds = menuBoundsInPopup()
        val gap = dp(MomentsGlassBarLayout.ROW_GAP_DP)
        val height = MomentsPopupLayout.twoRowHeight(bounds.height(), bar.height, gap) ?: return false
        if (bounds.left != 0 || bounds.top != 0 || popupDecor.width != bounds.width() ||
            popupDecor.height != height || bar.left != bounds.left || bar.top != bounds.bottom + gap ||
            bar.width != bounds.width() || bar.bottom != height) return false
        val location = IntArray(2).also(popupDecor::getLocationOnScreen)
        val position = "MOMENTS_DETAIL_POSITION kind=DETAIL layout=NATIVE_SLOT screen=${location[0]},${location[1]} " +
            "size=${popupDecor.width}x${popupDecor.height} " +
            "boundsInParent=${popupDecor.left},${popupDecor.top},${popupDecor.right},${popupDecor.bottom} " +
            "translation=${popupDecor.translationX},${popupDecor.translationY}"
        val touch = detailTouchDiagnostic(bar)
        val diagnostic = "$position $touch"
        if (lastDetailLayoutDiagnostic != diagnostic) {
            lastDetailLayoutDiagnostic = diagnostic
            MoodLog.i(position)
            MoodLog.i("MOMENTS_DETAIL_TOUCH_REACHABILITY kind=DETAIL snsId=$postId $touch")
        }
        return true
    }

    private fun detailTouchDiagnostic(bar: View): String {
        fun screenBounds(view: View): MomentsPopupLayout.TouchBounds {
            val location = IntArray(2).also(view::getLocationOnScreen)
            return MomentsPopupLayout.TouchBounds(location[0], location[1],
                location[0] + view.width, location[1] + view.height)
        }
        fun visibleBounds(view: View): String {
            val visible = Rect()
            val nonEmpty = view.getGlobalVisibleRect(visible) && !visible.isEmpty
            return "$nonEmpty:${visible.toShortString()}"
        }
        val wrapperBounds = screenBounds(popupDecor)
        val menuBounds = screenBounds(menuRoot)
        val barBounds = screenBounds(bar)
        val ancestors = generateSequence(popupDecor.parent as? View) { it.parent as? View }
            .map { it to screenBounds(it) }.toList()
        val ancestorBounds = ancestors.map { it.second }
        val wrapperCovered = MomentsPopupLayout.ancestorsCover(wrapperBounds, ancestorBounds)
        val menuCovered = MomentsPopupLayout.ancestorsCover(menuBounds, listOf(wrapperBounds) + ancestorBounds)
        val barCovered = MomentsPopupLayout.ancestorsCover(barBounds, listOf(wrapperBounds) + ancestorBounds)
        val path = ancestors.joinToString(">") { (view, bounds) ->
            "${view.javaClass.simpleName}#${Integer.toHexString(view.id)}[$bounds," +
                "coversCard=${bounds.contains(wrapperBounds)}]"
        }
        return "ancestorsCovered=${wrapperCovered && menuCovered && barCovered} " +
            "wrapper={$wrapperBounds visible=${visibleBounds(popupDecor)} covered=$wrapperCovered} " +
            "menu={$menuBounds visible=${visibleBounds(menuRoot)} covered=$menuCovered} " +
            "extension={$barBounds visible=${visibleBounds(bar)} covered=$barCovered} ancestors=[$path]"
    }

    private fun nativeDividerCenter(width: Int): Int {
        if (width < 2) return width / 2
        val divider = nativeActions.divider
        if (divider.width > 0) {
            val rootLocation = IntArray(2).also(menuRoot::getLocationOnScreen)
            val dividerLocation = IntArray(2).also(divider::getLocationOnScreen)
            return (dividerLocation[0] - rootLocation[0] + divider.width / 2).coerceIn(1, width - 1)
        }
        return width / 2
    }

    private fun branchWithinHost(view: View, host: ViewGroup): View {
        var branch = view
        while (branch.parent !== host) branch = branch.parent as? View ?: return view
        return branch
    }

    private fun findExtensionHost(menu: View, popupRoot: ViewGroup): ViewGroup {
        var parent = menu.parent as? ViewGroup
        var fallback = parent ?: popupRoot
        while (parent != null) {
            fallback = parent
            if (parent is FrameLayout || parent is android.widget.RelativeLayout ||
                parent is LinearLayout && parent.orientation == LinearLayout.VERTICAL) return parent
            if (parent === popupRoot) break
            parent = parent.parent as? ViewGroup
        }
        if (popupRoot !== menu && (popupRoot is FrameLayout || popupRoot is android.widget.RelativeLayout ||
                popupRoot is LinearLayout && popupRoot.orientation == LinearLayout.VERTICAL)) return popupRoot
        return fallback
    }

    private fun dispatch(action: MomentsAction) {
        when (action) {
            MomentsAction.ANALYZE -> analyze()
            MomentsAction.REPLY -> launchReply()
        }
    }

    private fun analyze() {
        val card = MomentsMenu.findOrAttachInlineCard(activity, target) ?: run {
            Toast.makeText(activity, "无法在朋友圈日期下方显示分析卡", Toast.LENGTH_LONG).show()
            return
        }
        card.requestAnalysis = { card.analyze(activity) }
        card.requestAnalysis?.invoke()
    }

    private fun launchReply() {
        replyJob = scope.launch {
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
                Toast.makeText(activity, "帮我评论面板暂不可用，请在微信中重试。", Toast.LENGTH_LONG).show()
            }
        }
        replyJob?.invokeOnCompletion { if (dismissed) scope.cancel() }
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

    private companion object { const val DETAIL_DETACH_GRACE_MS = 32L }
}
