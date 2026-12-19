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

internal object MomentsDetailOverlay {
    internal const val DETAIL_ANCHOR_ID = 0x7f0a0348
    internal const val MENU_ROOT_ID = 0x7f0a02e9
    internal const val LIKE_LABEL_ID = 0x7f0a031f
    internal const val DETAIL_OVERLAY_TAG = "dev.jev.wechatmood.moments.detail.overlay"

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

    private fun attachDetailOverlayState(menu: LinearLayout): DetailOverlay {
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
        val nativeViews = MomentsMenu.nativeMenuViews(menu)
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

    private fun removeDetailOverlayState(menu: LinearLayout) {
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

    internal fun attachDetailOverlay(menu: LinearLayout): ViewGroup =
        attachDetailOverlayState(menu).wrapper

    internal fun remove(menu: LinearLayout) = removeDetailOverlayState(menu)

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

    internal fun resolveDetailAnchor(activity: Activity, clicked: View): View =
        clicked.takeIf { it.id == DETAIL_ANCHOR_ID }
            ?: runCatching { activity.findViewById<View>(DETAIL_ANCHOR_ID) }.getOrNull()
            ?: clicked

    private data class DetailMenuCandidate(
        val menu: LinearLayout,
        val owner: View,
        val source: String,
        val order: Int,
    )

    internal fun detailMenuRoot(activity: Activity, anchor: View? = null): LinearLayout? {
        val candidates = mutableListOf<DetailMenuCandidate>()
        val seen = Collections.newSetFromMap(java.util.IdentityHashMap<LinearLayout, Boolean>())
        fun addCandidate(menu: LinearLayout, owner: View, source: String, order: Int) {
            if (seen.add(menu)) candidates += DetailMenuCandidate(menu, owner, source, order)
        }
        fun collectFromTree(root: View?, source: String, order: Int) {
            if (root == null) return
            fun visit(view: View) {
                when (view) {
                    is LinearLayout -> if (MomentsMenu.nativeMenuViews(view) != null)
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
            MomentsMenuTargetResolver.fields(activity.javaClass).firstOrNull { field ->
                field.name == MomentsMenu.DETAIL_MENU_FIELD_NAME && View::class.java.isAssignableFrom(field.type)
            }?.get(activity) as? View
        }.getOrNull()
        activityField?.let { owner ->
            val menu = when (owner) {
                is LinearLayout -> owner.takeIf { MomentsMenu.nativeMenuViews(it) != null }
                is ViewGroup -> nativeMenuRoot(owner)
                else -> null
            }
            if (menu != null) addCandidate(menu, owner, "activityField:$MomentsMenu.DETAIL_MENU_FIELD_NAME", 1)
        }
        val activityMarker = runCatching { MomentsMenu.findDetailActivityMenuMarker(activity) }.getOrNull()
        activityMarker?.let { marker ->
            val menu = when (marker) {
                is LinearLayout -> marker.takeIf { MomentsMenu.nativeMenuViews(it) != null }
                is ViewGroup -> nativeMenuRoot(marker)
                else -> null
            }
            if (menu != null) addCandidate(menu, activity.window.decorView, "activityViewTree", 0)
        }

        val windowViews = MomentsMenuPopup.windowManagerViewRoots()
        windowViews.roots.forEachIndexed { index, view ->
            val root = view as? ViewGroup ?: return@forEachIndexed
            val menu = runCatching { nativeMenuRoot(root) }.getOrNull() ?: return@forEachIndexed
            addCandidate(menu, root, "windowManagerGlobal", windowViews.roots.size - index)
        }

        fun candidateActivity(candidate: DetailMenuCandidate): Activity? =
            MomentsMenuTargetResolver.activityOrNull(candidate.menu.context) ?:
                MomentsMenuTargetResolver.activityOrNull(candidate.owner.context)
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
                "sources=${MomentsMenu.DETAIL_PANEL_RESOLUTION_SOURCES.joinToString(",")} " +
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

    internal fun detailMenuRoot(listener: Any): LinearLayout? =
        detailActivity(listener)?.let { detailMenuRoot(it) }

    internal fun detailActivity(listener: Any): Activity? {
        val values = MomentsMenuTargetResolver.fields(listener.javaClass).mapNotNull { field -> runCatching { field.get(listener) }.getOrNull() }
        return values.firstNotNullOfOrNull { value ->
            when (value) {
                is Activity -> value
                is Context -> MomentsMenuTargetResolver.activityOrNull(value)
                else -> null
            }
        }
    }

    internal fun detailSnsInfo(listener: Any, activity: Activity): Any? {
        fun snsInfo(values: Sequence<Any?>): Any? = values.filterNotNull().firstOrNull {
            it.javaClass.name == "com.tencent.mm.plugin.sns.storage.SnsInfo"
        }
        snsInfo(MomentsMenuTargetResolver.fields(listener.javaClass).asSequence().map { field -> runCatching { field.get(listener) }.getOrNull() })
            ?.let { return it }
        return snsInfo(MomentsMenuTargetResolver.fields(activity.javaClass).asSequence().map { field -> runCatching { field.get(activity) }.getOrNull() })
    }

    internal fun nativeMenuRoot(popup: ViewGroup): LinearLayout? {
        val marker = MomentsMenu.nativeMenuRootMarker(popup) ?: return null
        (marker as? LinearLayout)?.takeIf { MomentsMenu.nativeMenuViews(it) != null }?.let { return it }
        // Detail overlay keeps the native root in its original RelativeLayout slot while the
        // wrapper carries oz so existing sibling rules continue to resolve.
        if (marker.tag == DETAIL_OVERLAY_TAG) {
            val wrapped = (marker as? ViewGroup)?.let { group ->
                (0 until group.childCount).asSequence()
                    .mapNotNull { group.getChildAt(it) as? LinearLayout }
                    .firstOrNull { MomentsMenu.nativeMenuViews(it) != null }
            }
            if (wrapped != null) return wrapped
        }
        return null
    }

    internal fun hasNativeMenuIdentity(root: LinearLayout): Boolean {
        if (root.id == MENU_ROOT_ID) return true
        val wrapper = root.parent as? View
        return root.id == View.NO_ID && wrapper?.id == MENU_ROOT_ID &&
            wrapper.tag == DETAIL_OVERLAY_TAG
    }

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


    internal fun wrapperFor(menu: LinearLayout): ViewGroup? = detailOverlays[menu]?.wrapper
}
