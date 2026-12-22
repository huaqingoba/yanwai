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

internal object MomentsMenuPopup {
    internal enum class ImprovePanelSource(val logName: String) {
        UTILITY_FIELD("utilityField"),
        WINDOW_MANAGER_GLOBAL("windowManagerGlobal"),
    }

    internal data class ImprovePanel(
        val popup: PopupWindow?,
        val root: ViewGroup,
        val source: ImprovePanelSource,
    )

    internal data class ImprovePanelLookup(
        val panel: ImprovePanel?,
        val failure: String,
    )

    internal data class WindowManagerPanelLookup(
        val root: ViewGroup?,
        val failure: String,
    )

    internal data class WindowManagerViewsLookup(
        val roots: List<View>,
        val failure: String,
    )

    @Volatile private var improvePopupField: Field? = null

    internal fun resolveImprovePopupField(bridge: DexKitBridge, loader: ClassLoader) {
        if (improvePopupField != null) return
        val classes = buildList {
            runCatching {
                bridge.findClass {
                    matcher { usingStrings(*MomentsMenu.IMPROVE_POPUP_UTILITY_LOCATE_STRINGS.toTypedArray()) }
                }.mapNotNull { data -> runCatching { data.getInstance(loader) }.getOrNull() }
            }.onFailure {
                MoodLog.w("MOMENTS_POPUP_DEXKIT_LOOKUP_FAILED ${it.javaClass.simpleName}")
            }.getOrDefault(emptyList()).forEach { add(it) }
            MomentsMenu.IMPROVE_POPUP_CLASS_CANDIDATES.forEach { name ->
                runCatching { Class.forName(name, false, loader) }
                    .onSuccess { add(it) }
            }
        }.distinctBy { it.name }
        val utilityAndField = classes.asSequence()
            .filter { it.name in MomentsMenu.IMPROVE_POPUP_CLASS_CANDIDATES }
            .mapNotNull { type ->
                val declaredFields = generateSequence(type) { it.superclass }
                    .flatMap { it.declaredFields.asSequence() }.toList()
                val field = declaredFields.firstOrNull {
                    it.name == MomentsMenu.IMPROVE_POPUP_FIELD_NAME &&
                        Modifier.isStatic(it.modifiers) && PopupWindow::class.java.isAssignableFrom(it.type)
                } ?: declaredFields.firstOrNull {
                    Modifier.isStatic(it.modifiers) && PopupWindow::class.java.isAssignableFrom(it.type)
                }
                field?.let { type to it }
            }
            .firstOrNull()
        if (utilityAndField == null) {
            val classNames = classes.filter { it.name in MomentsMenu.IMPROVE_POPUP_CLASS_CANDIDATES }
                .joinToString(",") { it.name }
            MoodLog.w(
                if (classNames.isBlank()) {
                    "MOMENTS_POPUP_CLASS_UNRESOLVED candidates=${MomentsMenu.IMPROVE_POPUP_CLASS_CANDIDATES.joinToString(",")} " +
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

    internal fun capturePopupAnchor(anchor: View, activity: Activity, kind: MomentsMenu.HookKind): MomentsPopupLayout.AnchorSnapshot {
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

    internal fun resizeImprovePanel(panel: ImprovePanel, anchor: View, menu: ViewGroup, card: MomentsActionCard) {
        var request = card.beginPopupExpansion(card.measurePopupLayout().totalHeight)
        val decor = card.popupDecor

        fun runAttempt(attempt: Int) {
            if (!MomentsMenu.isAttached(menu, card) || !card.isPopupResizeReady()) return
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
                ?: capturePopupAnchor(anchor, card.targetActivity, MomentsMenu.HookKind.IMPROVE)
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
            // PopupWindow.update can replace the decor params. Re-merge blur flags and radius
            // from that latest copy before the next frame, without changing its new geometry.
            card.applyPopupWindowBlur()
            decor.postOnAnimation {
                if (!MomentsMenu.isAttached(menu, card) || !card.isPopupResizeReady() || !card.isPopupExpansionCurrent(request))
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
                    card.applyPopupWindowBlur()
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

    internal fun lookupImprovePanel(anchor: View? = null): ImprovePanelLookup {
        val failures = mutableListOf<String>()
        val popup = readImprovePopupWindow()
        if (popup == null) {
            failures += "utilityField=empty"
        } else {
            val showing = runCatching { popup.isShowing }.getOrDefault(false)
            val content = runCatching { popup.contentView as? ViewGroup }.getOrNull()
            if (showing && content != null) {
                if (MomentsDetailOverlay.nativeMenuRoot(content) != null) {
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
            runCatching { MomentsDetailOverlay.nativeMenuRoot(root) }.getOrNull()?.let { root }
        }
        if (candidates.isEmpty()) return WindowManagerPanelLookup(null, "noVisibleNativeMenuRoot")

        val anchorActivity = runCatching { anchor?.context?.let { MomentsMenuTargetResolver.activityOrNull(it) } }.getOrNull()
        val selected = anchorActivity?.let { expected ->
            candidates.firstOrNull { candidate ->
                runCatching { MomentsMenuTargetResolver.activityOrNull(candidate.context) === expected }.getOrDefault(false)
            }
        } ?: candidates.first()
        return WindowManagerPanelLookup(selected, "")
    }

    internal fun windowManagerViewRoots(): WindowManagerViewsLookup = runCatching {
        val type = Class.forName(MomentsMenu.WINDOW_MANAGER_GLOBAL_CLASS)
        val instance = type.getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
        val viewsField = generateSequence(type) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name == MomentsMenu.WINDOW_MANAGER_GLOBAL_VIEWS_FIELD }
            ?: throw NoSuchFieldException(MomentsMenu.WINDOW_MANAGER_GLOBAL_VIEWS_FIELD)
        viewsField.isAccessible = true
        val values = viewsField.get(instance)
        val roots = when (values) {
            is Iterable<*> -> values.mapNotNull { it as? View }
            is Array<*> -> values.mapNotNull { it as? View }
            else -> throw IllegalStateException("$MomentsMenu.WINDOW_MANAGER_GLOBAL_VIEWS_FIELD is not Iterable or Array")
        }
        WindowManagerViewsLookup(roots, "")
    }.getOrElse { error -> WindowManagerViewsLookup(emptyList(), "reflection=${error.javaClass.simpleName}") }

    internal fun readImprovePopupWindow(): PopupWindow? = runCatching {
        improvePopupField?.get(null) as? PopupWindow
    }.getOrNull()


    internal fun improvePopupFieldOrNull(): Field? = improvePopupField
}
