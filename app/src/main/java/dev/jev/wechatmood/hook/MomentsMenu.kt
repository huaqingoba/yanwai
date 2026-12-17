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
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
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
                                    return
                                }
                                existing.dismiss()
                            }
                            val card = MomentsActionCard(bound.activity, bound, menu, content,
                                improvePopup = point.kind == HookKind.IMPROVE)
                            attached[menu] = card
                            runCatching { card.show() }.onFailure {
                                card.dismiss()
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

    private fun resizeImprovePanel(panel: ImprovePanel, anchor: View, menu: ViewGroup, card: MomentsActionCard) {
        var originalNativeMenuTop: Int? = null
        var lastVerified: List<Int>? = null
        fun resize() {
            if (attached[menu] !== card || !card.isAttached() || !anchor.isAttachedToWindow ||
                (panel.popup != null && !runCatching { panel.popup.isShowing }.getOrDefault(false))) return
            // contentView can be the native row alone. Its measured height excludes the decor sibling.
            val size = card.measurePopupLayout()
            val density = menu.resources.displayMetrics.density
            val anchorHeight = anchor.height
            val xOffset = -size.width - (4 * density).toInt()
            val location = IntArray(2)
            anchor.getLocationOnScreen(location)
            val visibleFrame = Rect()
            anchor.getWindowVisibleDisplayFrame(visibleFrame)
            val centeredPopupTop = MomentsPopupLayout.popupTop(location[1], anchorHeight, size.totalHeight,
                visibleFrame.top, visibleFrame.bottom)
            if (originalNativeMenuTop == null) originalNativeMenuTop = card.nativeMenuScreenTop()
            val preserveNativeTop = requireNotNull(originalNativeMenuTop) - card.nativeMenuTopInPopup()
            val preserveFits = preserveNativeTop >= visibleFrame.top &&
                preserveNativeTop + size.totalHeight <= visibleFrame.bottom
            // PopupDecorView may bottom-align its unchanged contentView after growing. Move the
            // window by the same amount so the native row stays under the original `..` anchor.
            val popupTop = if (preserveFits) preserveNativeTop else centeredPopupTop
            // PopupWindow.update(anchor, …) measures y from the anchor's bottom edge.
            val yOffset = popupTop - location[1] - anchorHeight
            val decor = card.popupDecor
            val popup = panel.popup?.takeIf { it.contentView?.rootView === decor }
            val signature = listOf(size.width, size.totalHeight, location[0], location[1], anchorHeight,
                popupTop, xOffset, yOffset, if (popup != null) 1 else 0)
            menu.requestLayout()
            decor.requestLayout()
            if (popup != null) {
                popup.update(anchor, xOffset, yOffset, size.width, size.totalHeight)
            } else {
                resizePopupDecor(decor, size, location[0] + xOffset, popupTop)
            }
            // Correct any post-update content shift, then verify the actual row after layout.
            fun verifyAfterLayout(attempt: Int, appliedYOffset: Int) {
                decor.postOnAnimation {
                    if (attached[menu] !== card || !card.isAttached()) return@postOnAnimation
                    card.repositionExtension()
                    val barInPopup = card.isGlassBarInPopup(size)
                    val actualNativeTop = card.nativeMenuScreenTop()
                    val correction = if (preserveFits) requireNotNull(originalNativeMenuTop) - actualNativeTop else 0
                    if (correction != 0 && attempt < 3) {
                        val correctedTop = card.popupDecorScreenTop() + correction
                        val correctedYOffset = appliedYOffset + correction
                        if (popup != null) popup.update(anchor, xOffset, correctedYOffset, size.width, size.totalHeight)
                        else resizePopupDecor(decor, size, location[0] + xOffset, correctedTop)
                        verifyAfterLayout(attempt + 1, correctedYOffset)
                        return@postOnAnimation
                    }
                    if (!barInPopup && attempt < 3) {
                        verifyAfterLayout(attempt + 1, appliedYOffset)
                        return@postOnAnimation
                    }
                    if (barInPopup && lastVerified == signature) return@postOnAnimation
                    if (barInPopup) lastVerified = signature
                    MoodLog.i(
                        "MOMENTS_POPUP_RESIZED source=${panel.source.logName} width=${size.width} " +
                            "height=${size.totalHeight} nativeHeight=${size.nativeHeight} barHeight=${size.barHeight} " +
                            "rowGap=${size.gap} plannedBarTop=${size.barTop} barInPopup=$barInPopup " +
                            "host=${decor.javaClass.name} " +
                            "contentView=${(popup?.contentView ?: panel.root).javaClass.name} " +
                            "anchorHeight=$anchorHeight yOffset=$yOffset visibleTop=${visibleFrame.top} " +
                            "visibleBottom=${visibleFrame.bottom} popup=${popup != null} " +
                            "windowManagerUpdate=${popup == null} ${card.popupGeometryState()} " +
                            "visual={${card.presentationState()}}",
                    )
                    if (!barInPopup) MoodLog.w("MOMENTS_POPUP_LAYOUT_INVALID source=${panel.source.logName} ${card.popupGeometryState()}")
                }
            }
            verifyAfterLayout(0, yOffset)
        }
        resize()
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
        val timeView = timeTextView(target.row)
        val placement = timeView?.let { time -> verticalPlacement(target.row, time) }
        val fallback = placement == null
        val parent = placement?.first ?: target.row as? ViewGroup
        if (parent == null) {
            MoodLog.w("MOMENTS_INLINE_ATTACH_FAILED snsId=${target.post.snsId} row=${target.row.javaClass.name}")
            return null
        }
        val index = placement?.second ?: parent.childCount
        val state = MomentsInlineAnalysisCard(activity, target, bodyView)
        val params = inlineLayoutParams(parent, timeView ?: bodyView, fallback, activity)
        return runCatching {
            parent.addView(state.root, index.coerceIn(0, parent.childCount), params)
            MoodLog.i(
                "MOMENTS_INLINE_ATTACHED snsId=${target.post.snsId} placement=${if (fallback) "itemBottom" else "afterTime"} " +
                    "timeFound=${timeView != null} bodyFound=${bodyView != null} parent=${parent.javaClass.name} index=$index",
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
        val timePattern = Regex("""^(?:(?:\d{4}[-/.年]\d{1,2}[-/.月]\d{1,2}日?)(?:[ T]\d{1,2}:\d{2})?|(?:今天|昨天|前天)?\s*\d{1,2}:\d{2}|刚刚|\d+\s*(?:秒|分钟|小时|天)前|星期[一二三四五六日天])$""")
        fun visit(view: View, depth: Int) {
            if (depth > 24 || candidates.size > 1000 || !view.isShown) return
            val text = (view as? TextView)?.text?.toString()?.trim().orEmpty()
            if (text.isNotBlank() && timePattern.matches(text)) (view as? TextView)?.let(candidates::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(row, 0)
        return candidates.maxByOrNull { view ->
            val text = view.text?.toString().orEmpty()
            if (text.matches(Regex(".*\\d{4}.*"))) 3 else if (text.contains(':')) 2 else 1
        }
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
    private val analysisScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var generation = 0L
    private var analysisJob: Job? = null
    private var removed = false
    private var lastMood: Mood? = null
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
        expanded = false
        imageReadStatus = ""
        imageRetryButton.visibility = View.GONE
        updateExpandButton()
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
            history.save(postId, text, scope.label(target.images.size), System.currentTimeMillis())
            maybeShowFirstCardTip()
        }
        return true
    }
    private fun renderMood(mood: Mood, change: AnalysisCardMotion.Change) {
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
        AppDialog.builder(hostActivity).setTitle("$time · ${record.scope}")
            .setMessage(record.result).setPositiveButton("关闭", null).show()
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
                        val page = target.post.replyContext(1).let { current ->
                            if (scope.text) current else current.copy(messages = emptyList())
                        }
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
                    setProfileBound(profile.first.text.isNotBlank() || profile.second.isNotBlank())
                    MoodLog.i("MOMENTS_PROFILE_BOUND snsId=$postId author=${target.post.authorUsername} " +
                        "talker=${target.post.talker} hasProfile=${profile.first.text.isNotBlank() || profile.second.isNotBlank()} hasVoiceStyle=${profile.third}")
                } else setProfileBound(false)
                val resultMood = withContext(Dispatchers.IO) {
                    AnalysisRouter.analyze(input, settings,
                        exchangeLlm = { config, payload -> ReplyHttpClient().request(config, payload) { it } },
                        mediaEnabled = { ModulePrefs.analysisMediaEnabled })
                }
                if (updateMood(token, resultMood)) MoodLog.i("MOMENTS_INLINE_RESULT_READY snsId=$postId")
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
) {
    private val density = activity.resources.displayMetrics.density
    private val dark = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val popupDecor: ViewGroup = if (improvePopup) {
        popupRoot.rootView as? ViewGroup ?: findExtensionHost(menuRoot, popupRoot)
    } else findExtensionHost(menuRoot, popupRoot)
    private val extensionHost = popupDecor
    private var extensionRow: MomentsGlassBar? = null
    private var replyJob: Job? = null
    private var dismissed = false
    private var identity = ReplyIdentitySetting()
    private var historyLimit = ReplyHistoryLimit.DEFAULT
    private var knowledgeLabel = "知识库：读取中…"
    val postId: String get() = target.post.snsId

    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) = dismiss()
    }
    private val geometryListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionExtension() }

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
        val commentCell = menuRoot.findViewById<View>(0x7f0a02f8)
        val commentLabel = menuRoot.findViewById<TextView>(0x7f0a02f9)
        val dividerTemplate = menuRoot.findViewById<View>(0x7f0a1a47)
        val height = commentCell?.height?.takeIf { it > 0 }
            ?: commentCell?.layoutParams?.height?.takeIf { it > 0 } ?: dp(42)
        val textColor = commentLabel?.currentTextColor ?: if (dark) Color.WHITE else 0xFF343A40.toInt()
        extensionRow?.let { existing ->
            if (existing.parent === extensionHost) {
                existing.setNativeTextColor(textColor)
                existing.ensureVisible(height)
                positionExtension()
                return
            }
        }
        val bar = MomentsGlassBar(activity, activity.window.decorView, textColor, ::popupGeometryState).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            setPadding(0, 0, 0, 0)
        }
        val divider = View(activity).apply {
            background = ColorDrawable(if (dark) 0x66FFFFFF else 0x55767E82)
            isClickable = false
            isFocusable = false
        }
        val buttons = MOMENTS_ACTION_OPTIONS.map { option ->
            TextView(activity).apply {
                text = option.label
                textSize = 13f
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                setTextColor(textColor)
                minWidth = dp(44)
                setPadding(dp(3), 0, dp(3), 0)
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x22000000),
                    ColorDrawable(Color.TRANSPARENT), ReplyTheme(activity).shape(Color.WHITE, 10))
                isClickable = true
                isFocusable = true
                setOnClickListener { dispatch(option.action) }
            }
        }
        bar.addView(buttons[0], LinearLayout.LayoutParams(0, height, 1f))
        bar.addView(divider, LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), (height * 0.48f).toInt().coerceAtLeast(dp(12))))
        bar.addView(buttons[1], LinearLayout.LayoutParams(0, height, 1f))
        bar.tag = buttons
        extensionRow = bar
        popupRoot.addOnAttachStateChangeListener(detachListener)
        menuRoot.addOnAttachStateChangeListener(detachListener)
        menuRoot.addOnLayoutChangeListener(geometryListener)
        extensionHost.addOnLayoutChangeListener(geometryListener)
        extensionHost.clipChildren = false
        extensionHost.clipToPadding = false
        attachExtension(bar, dividerTemplate)
        positionExtension()
        bar.animateEntrance(height)
    }

    fun dismiss() {
        if (dismissed) return
        dismissed = true
        popupRoot.removeOnAttachStateChangeListener(detachListener)
        menuRoot.removeOnAttachStateChangeListener(detachListener)
        menuRoot.removeOnLayoutChangeListener(geometryListener)
        extensionHost.removeOnLayoutChangeListener(geometryListener)
        extensionRow?.let { (it.parent as? ViewGroup)?.removeView(it) }
        extensionRow = null
        if (replyJob?.isActive != true) scope.cancel()
        MomentsMenu.onDismiss(menuRoot, this)
    }

    fun refresh(bound: MomentsMenu.BoundTarget) { if (bound.post.snsId == postId) target = bound }
    fun isAttached() = !dismissed && extensionRow?.parent === extensionHost &&
        popupRoot.isAttachedToWindow && popupRoot.isShown && menuRoot.isAttachedToWindow && menuRoot.isShown &&
        (!improvePopup || extensionRow?.windowToken === menuRoot.windowToken)

    internal fun measurePopupLayout(): MomentsPopupLayout.Size {
        check(improvePopup) { "Only Improve popup cards have a popup window layout" }
        val bar = requireNotNull(extensionRow) { "Moments glass row is missing" }
        check(bar.parent === popupDecor) { "Moments glass row is outside the popup decor" }
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        menuRoot.measure(unspecified, unspecified)
        if (popupRoot !== popupDecor) popupRoot.measure(unspecified, unspecified)
        val width = maxOf(menuRoot.measuredWidth, popupRoot.measuredWidth)
        bar.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), unspecified)
        val nativeHeight = menuRoot.measuredHeight
        val contentHeight = popupRoot.measuredHeight
        val contentWidth = popupRoot.measuredWidth
        val barHeight = bar.layoutParams?.height?.takeIf { it > 0 } ?: bar.measuredHeight
        return MomentsPopupLayout.measure(
            nativeWidth = width,
            nativeHeight = nativeHeight,
            barHeight = barHeight,
            gap = (4 * density).toInt(),
            contentHeight = contentHeight,
            contentWidth = contentWidth,
        )
    }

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
        val menuPath = generateSequence(menuRoot as View) { it.parent as? View }
            .takeWhile { it !== popupDecor }
            .joinToString(">") { view ->
                val params = view.layoutParams
                val gravity = (params as? FrameLayout.LayoutParams)?.gravity ?: -1
                "${view.javaClass.simpleName}[${view.top},${view.bottom},lp=${params?.javaClass?.simpleName}," +
                    "h=${params?.height},gravity=$gravity]"
            }
        return "menuTop=${menuBounds.top} menuBottom=${menuBounds.bottom} " +
            "barTop=${bar?.top ?: -1} barBottom=${bar?.bottom ?: -1} hostHeight=${popupDecor.height} " +
            "visibleRect=$visible:${visibleRect.toShortString()} menuPath=$menuPath"
    }

    internal fun presentationState(): String = extensionRow?.presentationState() ?: "missing"

    private fun attachExtension(bar: LinearLayout, dividerTemplate: View?) {
        val cellHeight = menuRoot.findViewById<View>(0x7f0a02f8)?.height?.takeIf { it > 0 } ?: dp(42)
        val dividerWidth = dividerTemplate?.layoutParams?.width?.takeIf { it > 0 } ?: dp(1)
        (bar.getChildAt(0).layoutParams as LinearLayout.LayoutParams).height = cellHeight
        (bar.getChildAt(1).layoutParams as LinearLayout.LayoutParams).width = dividerWidth.coerceAtLeast(dp(1))
        (bar.getChildAt(1).layoutParams as LinearLayout.LayoutParams).height = (cellHeight * 0.48f).toInt().coerceAtLeast(dp(12))
        (bar.getChildAt(2).layoutParams as LinearLayout.LayoutParams).height = cellHeight
        val params = when (val host = extensionHost) {
            is LinearLayout -> LinearLayout.LayoutParams(menuRoot.width.takeIf { it > 0 } ?: ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
            is FrameLayout -> FrameLayout.LayoutParams(menuRoot.width.takeIf { it > 0 } ?: ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
            is android.widget.RelativeLayout -> android.widget.RelativeLayout.LayoutParams(
                menuRoot.width.takeIf { it > 0 } ?: ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            else -> ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        extensionHost.addView(bar, params)
    }

    private fun positionExtension() {
        val bar = extensionRow ?: return
        if (bar.parent !== extensionHost || menuRoot.width <= 0 || menuRoot.height <= 0) return
        val branch = branchWithinHost(menuRoot, extensionHost)
        val menuBounds = if (extensionHost === popupDecor) menuBoundsInPopup() else Rect(0, 0, menuRoot.width, menuRoot.height).also {
            if (menuRoot !== extensionHost) extensionHost.offsetDescendantRectToMyCoords(menuRoot, it)
        }
        val rowHeight = bar.height.takeIf { it > 0 } ?: bar.layoutParams?.height?.takeIf { it > 0 } ?: bar.measuredHeight
        val placement = MomentsPopupLayout.placeBar(menuBounds.top, menuBounds.bottom, extensionHost.height,
            rowHeight.coerceAtLeast(1), dp(4))
        val width = menuRoot.width
        var changed = false
        var params = bar.layoutParams
        when {
            extensionHost is LinearLayout && extensionHost.orientation == LinearLayout.VERTICAL -> {
                val index = extensionHost.indexOfChild(branch)
                if (index >= 0 && extensionHost.indexOfChild(bar) != index + 1) {
                    (bar.parent as? ViewGroup)?.removeView(bar)
                    extensionHost.addView(bar, index + 1, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { topMargin = dp(4) })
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
                    params.topMargin = if (placement.side == MomentsPopupLayout.Side.BELOW) dp(4) else 0
                    params.bottomMargin = if (placement.side == MomentsPopupLayout.Side.ABOVE) dp(4) else 0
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
        if (bar.setColumnWidths(width, nativeDividerCenter(width))) changed = true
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
            runCatching { popupDecor.offsetDescendantRectToMyCoords(menuRoot, bounds) }
        }
    }

    private fun nativeDividerCenter(width: Int): Int {
        if (width < 2) return width / 2
        val divider = menuRoot.findViewById<View>(0x7f0a1a47)
        if (divider != null && divider.width > 0) {
            val rootLocation = IntArray(2).also(menuRoot::getLocationOnScreen)
            val dividerLocation = IntArray(2).also(divider::getLocationOnScreen)
            return (dividerLocation[0] - rootLocation[0] + divider.width / 2).coerceIn(1, width - 1)
        }
        return width / 2
    }

    private fun LinearLayout.setColumnWidths(width: Int, center: Int): Boolean {
        if (width <= 0) return false
        val split = center.coerceIn(1, width - 1)
        val dividerWidth = (getChildAt(1).layoutParams as LinearLayout.LayoutParams).width.coerceAtLeast(1)
        val leftWidth = (split - dividerWidth / 2).coerceAtLeast(1)
        val rightWidth = (width - leftWidth - dividerWidth).coerceAtLeast(1)
        var changed = false
        (getChildAt(0).layoutParams as LinearLayout.LayoutParams).apply {
            if (this.width != leftWidth || weight != 0f) changed = true
            this.width = leftWidth; weight = 0f
        }
        (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply {
            if (this.width != dividerWidth || weight != 0f) changed = true
            this.width = dividerWidth; weight = 0f
        }
        (getChildAt(2).layoutParams as LinearLayout.LayoutParams).apply {
            if (this.width != rightWidth || weight != 0f) changed = true
            this.width = rightWidth; weight = 0f
        }
        return changed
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
}
