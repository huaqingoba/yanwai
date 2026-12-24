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
import android.os.SystemClock
import android.widget.*
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.analysis.AnalysisRouter
import dev.jev.wechatmood.usage.UsageScope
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
    internal enum class HookKind { LEGACY, IMPROVE, DETAIL }
    internal data class HookPoint(val method: Method, val kind: HookKind)
    internal data class BoundTarget(val activity: Activity, val anchor: View, val row: View,
        val image: View?, val images: List<MediaImage.MomentsImageRef>,
        val commentImages: List<MediaImage.MomentsImageRef>, val post: MomentsContext,
        val popupAnchor: MomentsPopupLayout.AnchorSnapshot? = null)
    private val attached = Collections.synchronizedMap(WeakHashMap<ViewGroup, MomentsActionCard>())
    private const val TARGET_EXTRA = "dev.jev.wechatmood.moments.target"
    private const val CLOSE_EXTRA = "dev.jev.wechatmood.moments.close"
    private const val CLOSE_ANCHOR_EXTRA = "dev.jev.wechatmood.moments.close.anchor"
    private const val CLICK_ENTER_TIME_EXTRA = "dev.jev.wechatmood.moments.click.enterTime"
    private const val HIDDEN_NATIVE_MENU_EXTRA = "dev.jev.wechatmood.moments.hiddenNativeMenu"
    internal const val DETAIL_CLICK_CLASS_NAME = "com.tencent.mm.plugin.sns.ui.SnsCommentDetailUI\$64"
    internal const val DETAIL_MENU_FIELD_NAME = "t"
    private const val DETAIL_OVERLAY_TAG = MomentsDetailOverlay.DETAIL_OVERLAY_TAG
    private const val MENU_ROOT_ID = MomentsDetailOverlay.MENU_ROOT_ID
    private const val LIKE_LABEL_ID = MomentsDetailOverlay.LIKE_LABEL_ID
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
            MomentsMenuPopup.improvePopupFieldOrNull() != null,
            if (MomentsMenuPopup.improvePopupFieldOrNull() == null) "未命中，Popup 字段 d 未解析" else
                "LOCATE_MATCH；已读到字段 ${MomentsMenuPopup.improvePopupFieldOrNull()?.declaringClass?.name}.$IMPROVE_POPUP_FIELD_NAME",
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
                            val clickEnteredAt = SystemClock.uptimeMillis()
                            param.setObjectExtra(CLICK_ENTER_TIME_EXTRA, clickEnteredAt)
                            val clickedView = param.args.firstOrNull() as? View
                            if (clickedView == null) {
                                MoodLog.w("MOMENTS_ANCHOR_UNRESOLVED kind=${point.kind} expected=View")
                                return
                            }
                            val activity = runCatching { MomentsMenuTargetResolver.activityOrNull(clickedView.context) }.getOrNull()
                            val anchor = if (point.kind == HookKind.DETAIL && activity != null) {
                                MomentsDetailOverlay.resolveDetailAnchor(activity, clickedView)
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
                                MomentsDetailOverlay.detailMenuRoot(activity, anchor)
                            } else null
                            val isShowing = runCatching {
                                currentPopup?.isShowing == true || currentPanel?.root?.isShown == true ||
                                    currentDetailMenu?.let(MomentsDetailOverlay::detailMenuIsShowing) == true
                            }.getOrDefault(false)
                            if (point.kind == HookKind.IMPROVE && improvePopupClosesCurrent(isShowing)) {
                                param.setObjectExtra(CLOSE_EXTRA, true)
                                // The host's own click handler only (re)shows its popup; skip it so a second
                                // tap on the anchor really closes the menu instead of leaving it stuck open.
                                param.result = defaultHookResult((param.method as? java.lang.reflect.Method)?.returnType ?: Void.TYPE)
                                MoodLog.i("MOMENTS_IMPROVE_DISMISS_REQUEST popupShowing=true closedByHook=true " +
                                    "anchor=${anchor.javaClass.name}")
                                return
                            }
                            if (point.kind == HookKind.DETAIL && isShowing) {
                                param.setObjectExtra(CLOSE_EXTRA, true)
                                param.setObjectExtra(CLOSE_ANCHOR_EXTRA, anchor)
                                MoodLog.i("MOMENTS_DETAIL_DISMISS_REQUEST kind=DETAIL anchor=${anchor.javaClass.name}")
                                return
                            }
                            if (point.kind == HookKind.IMPROVE) {
                                // PopupWindow recycles its content view. Make its old native surface
                                // transparent before showAsDropDown(), if the view already exists.
                                val hidden = MomentsNativeMenuVisibility()
                                hidden.hide(currentPopup?.contentView, "before")
                                param.setObjectExtra(HIDDEN_NATIVE_MENU_EXTRA, hidden)
                            }
                            val snsActivity = activity.javaClass.name.contains("plugin.sns.ui")
                            MoodLog.i("MOMENTS_ACTIVITY kind=${point.kind} class=${activity.javaClass.name} pluginSnsUi=$snsActivity")
                            val preferredInfo = when (point.kind) {
                                HookKind.IMPROVE -> MomentsMenuTargetResolver.improveSnsInfo(param.thisObject)
                                HookKind.DETAIL -> MomentsDetailOverlay.detailSnsInfo(param.thisObject, activity)
                                HookKind.LEGACY -> null
                            }
                            if (point.kind == HookKind.IMPROVE && preferredInfo == null) {
                                MoodLog.w("MOMENTS_IMPROVE_SNSINFO_UNRESOLVED click=${param.thisObject.javaClass.name} tryingAnchorTags=true")
                            }
                            if (point.kind == HookKind.DETAIL && preferredInfo == null) {
                                MoodLog.w("MOMENTS_DETAIL_SNSINFO_UNRESOLVED click=${param.thisObject.javaClass.name} tryingActivityFields=true")
                            }
                            val bound = runCatching { MomentsMenuTargetResolver.bindTarget(activity, param.thisObject, anchor, preferredInfo, point.kind) }
                                .onFailure { MoodLog.w("MOMENTS_BIND_FAILED kind=${point.kind} ${it.javaClass.simpleName}") }
                                .getOrNull()
                            if (bound == null) {
                                MoodLog.w("MOMENTS_TARGET_UNRESOLVED kind=${point.kind} 朋友圈浮条没有绑定到SnsInfo，保留微信原生赞/评论")
                                return
                            }
                            if (point.kind == HookKind.LEGACY) {
                                val popup = commentPopup(param.thisObject)
                                val activeId = popup?.tag?.let { MomentsMenuTargetResolver.readString(it, "a") }
                                val holderId = anchor.tag?.let { MomentsMenuTargetResolver.readString(it, "f") }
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
                        var visibilityTransferred = false
                        val hidden = param.getObjectExtra(HIDDEN_NATIVE_MENU_EXTRA) as? MomentsNativeMenuVisibility
                        val clickEnteredAt = (param.getObjectExtra(CLICK_ENTER_TIME_EXTRA) as? Long)
                            ?: SystemClock.uptimeMillis()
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
                                MomentsDetailOverlay.detailMenuRoot(bound.activity, bound.anchor)?.takeIf { nativeMenuViews(it) != null }
                            } else null
                            var content = when (point.kind) {
                                HookKind.IMPROVE -> panel?.root
                                HookKind.DETAIL -> detailMenu?.let { menu ->
                                    runCatching { MomentsDetailOverlay.attachDetailOverlay(menu) }.onFailure {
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
                                    existing.prepareShow(clickEnteredAt, hidden)
                                    visibilityTransferred = hidden != null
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
                                    content = runCatching { MomentsDetailOverlay.attachDetailOverlay(menu) }.getOrElse {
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
                                    { MomentsDetailOverlay.remove(menu) }
                                } else null,
                            )
                            attached[menu] = card
                            card.prepareShow(clickEnteredAt, hidden)
                            visibilityTransferred = hidden != null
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
                        } finally {
                            if (!visibilityTransferred) hidden?.restore("afterHook")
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
        val detailMenu = if (kind == HookKind.DETAIL) MomentsDetailOverlay.detailActivity(listener)?.let { MomentsDetailOverlay.detailMenuRoot(it, anchor) } else null
        val content = when (kind) {
            HookKind.IMPROVE -> panel?.root
            HookKind.DETAIL -> detailMenu?.let { MomentsDetailOverlay.wrapperFor(it) ?: it.parent as? ViewGroup }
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
            return
        }
        // The host will not hide its own popup after a second tap on the anchor. Dismiss it
        // ourselves so detachListener finishes the cleanup instead of staying deferred forever.
        val forced = popup != null && runCatching {
            if (popup.isShowing) popup.dismiss()
            true
        }.getOrDefault(false)
        if (card.dismissAfterNativeClose()) {
            MoodLog.i("MOMENTS_DISMISS_CLEANUP_DONE kind=$kind snsId=${card.postId} " +
                "nativeActionsPreserved=true forcedPopupDismiss=$forced")
        } else {
            MoodLog.i("MOMENTS_DISMISS_CLEANUP_DEFERRED kind=$kind snsId=${card.postId} " +
                "nativeStyleHeldUntilHidden=true popupResolved=${popup != null} forcedPopupDismiss=$forced")
        }
    }

    private fun defaultHookResult(type: Class<*>): Any? = when (type) {
        Void.TYPE -> null
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Character.TYPE -> 0.toChar()
        else -> null
    }

    fun onDismiss(menu: ViewGroup, card: MomentsActionCard) {
        if (attached[menu] === card) attached.remove(menu)
    }

    private fun commentPopup(listener: Any): ViewGroup? = runCatching {
        MomentsMenuTargetResolver.fields(listener.javaClass).firstOrNull {
            it.type.name == "com.tencent.mm.plugin.sns.ui.SnsCommentShowAbLayout"
        }?.get(listener) as? ViewGroup
    }.getOrNull()

    private fun popupWindow(listener: Any, kind: HookKind): PopupWindow? = when (kind) {
        HookKind.LEGACY -> null
        HookKind.IMPROVE -> readImprovePopupWindow()
        HookKind.DETAIL -> null
    }

    private fun nativeMenuRoot(popup: ViewGroup): LinearLayout? = MomentsDetailOverlay.nativeMenuRoot(popup)

    private fun hasNativeMenuIdentity(root: LinearLayout): Boolean =
        MomentsDetailOverlay.hasNativeMenuIdentity(root)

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





    internal fun nativeMenuRootMarker(popup: ViewGroup): View? =
        if (popup.id == MENU_ROOT_ID) popup else runCatching { popup.findViewById<View>(MENU_ROOT_ID) }.getOrNull()

    private fun resolveImprovePopupField(bridge: DexKitBridge, loader: ClassLoader) =
        MomentsMenuPopup.resolveImprovePopupField(bridge, loader)

    private fun lookupImprovePanel(anchor: View? = null): MomentsMenuPopup.ImprovePanelLookup =
        MomentsMenuPopup.lookupImprovePanel(anchor)

    private fun resizeImprovePanel(panel: MomentsMenuPopup.ImprovePanel, anchor: View, menu: ViewGroup, card: MomentsActionCard) =
        MomentsMenuPopup.resizeImprovePanel(panel, anchor, menu, card)

    private fun readImprovePopupWindow(): PopupWindow? = MomentsMenuPopup.readImprovePopupWindow()

    private fun capturePopupAnchor(anchor: View, activity: Activity, kind: HookKind): MomentsPopupLayout.AnchorSnapshot =
        MomentsMenuPopup.capturePopupAnchor(anchor, activity, kind)


    internal fun findDetailActivityMenuMarker(activity: Activity): View? =
        runCatching { activity.findViewById<View>(MENU_ROOT_ID) }.getOrNull()

    internal fun isAttached(menu: ViewGroup, card: MomentsActionCard): Boolean = attached[menu] === card

    internal fun reattachDetailOverlay(menu: LinearLayout, wrapper: ViewGroup): Boolean =
        MomentsDetailOverlay.reattachDetailOverlay(menu, wrapper)

    internal fun reattachDetachedDetailMenu(menu: LinearLayout, wrapper: ViewGroup): Boolean =
        MomentsDetailOverlay.reattachDetachedDetailMenu(menu, wrapper)

    internal fun detailPopupNativeAnimationCaptured(menu: LinearLayout): Boolean =
        MomentsDetailOverlay.detailPopupNativeAnimationCaptured(menu)

    internal fun detailOverlayHostIsVisible(menu: LinearLayout): Boolean =
        MomentsDetailOverlay.detailOverlayHostIsVisible(menu)

    internal fun detailMenuIsShowing(menu: LinearLayout): Boolean =
        MomentsDetailOverlay.detailMenuIsShowing(menu)

    internal fun detailOverlayHostIsAttached(menu: LinearLayout): Boolean =
        MomentsDetailOverlay.detailOverlayHostIsAttached(menu)

    internal fun findOrAttachInlineCard(activity: Activity, target: BoundTarget): MomentsInlineAnalysisCard? =
        MomentsInlineAnalysisHost.findOrAttachInlineCard(activity, target)

    internal fun removeInlineAnalysisCard(target: BoundTarget) =
        MomentsInlineAnalysisHost.removeInlineAnalysisCard(target)

    internal fun isDescendant(parent: ViewGroup, view: View): Boolean =
        MomentsInlineAnalysisHost.isDescendant(parent, view)

}
