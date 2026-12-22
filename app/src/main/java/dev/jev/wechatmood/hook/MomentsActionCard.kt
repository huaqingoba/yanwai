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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import dev.jev.wechatmood.glass.LiveGlassBackdropBinding
import kotlinx.coroutines.*
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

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
    private var glassBackdropBinding: LiveGlassBackdropBinding? = null
    private var popupSystemBlurRequested = false
    private var popupSystemBlurFailed = false
    private var lastSystemBlurActive: Boolean? = null
    private val popupWindowManager = runCatching {
        popupDecor.context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    }.getOrNull()
    private var clickEnteredAt = SystemClock.uptimeMillis()
    private var nativeVisibility: MomentsNativeMenuVisibility? = null
    private var popupRevealObserver: ViewTreeObserver? = null
    private var popupRevealListener: ViewTreeObserver.OnPreDrawListener? = null
    private var measuredPopupSize: MomentsPopupLayout.Size? = null
    private val popupRevealHandler = Handler(Looper.getMainLooper())
    private val popupRevealWatchdog = Runnable {
        if (nativeVisibility != null) {
            MoodLog.w("MOMENTS_POPUP_REVEAL_TIMEOUT kind=IMPROVE timeoutMs=$POPUP_REVEAL_TIMEOUT_MS")
            restoreNativePopupVisibility("timeout")
        }
    }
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
    private val geometryListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        positionExtension()
        applyPopupWindowBlur()
    }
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

    internal fun prepareShow(enteredAt: Long, hidden: MomentsNativeMenuVisibility? = null) {
        restoreNativePopupVisibility("reused")
        clickEnteredAt = enteredAt
        if (!improvePopup || hidden == null) return
        nativeVisibility = hidden
        hidden.hide(popupRoot, "after")
        hidden.hide(popupDecor, "decor") // PopupWindow's own background must not draw ahead of its content.
        val observer = popupDecor.viewTreeObserver
        if (observer.isAlive) {
            val listener = ViewTreeObserver.OnPreDrawListener {
                try {
                    val size = measuredPopupSize
                    val bar = extensionRow
                    val ready = !dismissed && !dismissRequested && size != null && bar != null &&
                        !popupDecor.isLayoutRequested && !menuRoot.isLayoutRequested && !bar.isLayoutRequested &&
                        popupDecor.isLaidOut && menuRoot.isLaidOut && bar.isLaidOut &&
                        isGlassBarInPopup(size)
                    if (ready) {
                        applyPopupWindowBlur()
                        restoreNativePopupVisibility("ready")
                    }
                    ready // Cancel a native-only first draw while the synchronous resize is laying out.
                } catch (error: Throwable) {
                    restoreNativePopupVisibility("preDrawFailure")
                    MoodLog.w("MOMENTS_POPUP_REVEAL_FAILED kind=IMPROVE ${error.javaClass.simpleName}")
                    true
                }
            }
            popupRevealObserver = observer
            popupRevealListener = listener
            observer.addOnPreDrawListener(listener)
        }
        popupRevealHandler.removeCallbacks(popupRevealWatchdog)
        popupRevealHandler.postDelayed(popupRevealWatchdog, POPUP_REVEAL_TIMEOUT_MS)
    }

    internal fun restoreNativePopupVisibility(reason: String) {
        popupRevealHandler.removeCallbacks(popupRevealWatchdog)
        popupRevealListener?.let { listener ->
            popupRevealObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
        }
        popupRevealListener = null
        popupRevealObserver = null
        nativeVisibility?.restore(reason)
        nativeVisibility = null
    }

    fun show() {
        dismissed = false
        dismissRequested = false
        glassBackdropBinding?.close()
        glassBackdropBinding = null
        popupSystemBlurFailed = false
        popupSystemBlurRequested = Build.VERSION.SDK_INT >= 31 &&
            popupDecor !== activity.window.decorView &&
            runCatching { popupWindowManager?.isCrossWindowBlurEnabled == true }.getOrDefault(false)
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
        MoodLog.i("MOMENTS_GLASS_APPLIED kind=${menuKind()} ms=${SystemClock.uptimeMillis() - clickEnteredAt} " +
            "tintAlpha=${MomentsGlassPalette.GLASS_TINT_ALPHA} liquidLens=true")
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
            glassBackdropBinding?.close()
            glassBackdropBinding = null
            glassDrawable?.setSystemBlurActive(false)
            glassDrawable?.setBackdropExpected(false)
            glassDrawable?.setBackdrop(null)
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
            liquidLens = true,
        ).also { created ->
            glassDrawable = created
            created.setBackdropFrost(MomentsGlassPalette.frostTop(dark), MomentsGlassPalette.frostBottom(dark))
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
        applyPopupWindowBlur()
        popupDecor.invalidate()
    }

    /** PopupWindow.update can recreate flags; merge against the latest geometry after each resize. */
    internal fun applyPopupWindowBlur() {
        if (dismissed) return
        val glass = glassDrawable ?: return
        val radiusPx = (MomentsGlassPalette.WINDOW_BLUR_RADIUS_DP * density + .5f).toInt()
        var active = false
        if (Build.VERSION.SDK_INT >= 31 && popupDecor !== activity.window.decorView &&
            popupDecor.isAttachedToWindow && popupDecor.layoutParams is WindowManager.LayoutParams) {
            val requested = popupSystemBlurRequested && !popupSystemBlurFailed
            active = runCatching {
                updatePopupBlurParams(requested, radiusPx)
                requested
            }.getOrElse { error ->
                popupSystemBlurFailed = true // Retry on the next show, never on every failed layout.
                runCatching { updatePopupBlurParams(false, 0) }
                MoodLog.w("MOMENTS_GLASS_SYSTEM_BLUR_FAILED kind=${menuKind()} ${error.javaClass.simpleName}")
                false
            }
        }
        if (active) {
            glass.setSystemBlurActive(true)
            glass.setBackdropExpected(false)
            glassBackdropBinding?.close()
            glassBackdropBinding = null
            glass.setBackdrop(null)
        } else {
            glass.setSystemBlurActive(false)
            glass.setBackdropExpected(true)
            if (glassBackdropBinding == null) glassBackdropBinding = LiquidGlass.liveBackdrop(
                popupDecor, activity.window.decorView, glass, MomentsGlassPalette.LIVE_BACKDROP_INTERVAL_MS)
            glassBackdropBinding?.updateVisibility()
        }
        logSystemBlur(active, if (active) radiusPx else 0)
    }

    private fun updatePopupBlurParams(active: Boolean, radiusPx: Int) {
        if (Build.VERSION.SDK_INT < 31) return
        val previous = popupDecor.layoutParams as? WindowManager.LayoutParams ?: return
        val flags = if (active) previous.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            else previous.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
        val radius = if (active) radiusPx else 0
        if (previous.flags == flags && previous.blurBehindRadius == radius) return
        val params = WindowManager.LayoutParams().apply {
            copyFrom(previous)
            this.flags = flags
            blurBehindRadius = radius
        }
        requireNotNull(popupWindowManager).updateViewLayout(popupDecor, params)
    }

    private fun logSystemBlur(active: Boolean, radiusPx: Int) {
        if (lastSystemBlurActive == active) return
        lastSystemBlurActive = active
        MoodLog.i("MOMENTS_GLASS_SYSTEM_BLUR enabled=$active radiusPx=$radiusPx kind=${menuKind()}")
    }

    private fun menuKind() = if (detailPopup) MomentsMenu.HookKind.DETAIL
        else if (improvePopup) MomentsMenu.HookKind.IMPROVE else MomentsMenu.HookKind.LEGACY

    private fun restorePopupGlass() {
        restoreNativePopupVisibility("restorePopupGlass")
        runCatching { updatePopupBlurParams(false, 0) }
        glassDrawable?.setSystemBlurActive(false)
        glassDrawable?.setBackdropExpected(false)
        logSystemBlur(false, 0)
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
        restoreNativePopupVisibility("dismiss")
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
        restoreNativePopupVisibility(source)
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
        ).also { measuredPopupSize = it }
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
            val captures = (target.images + target.commentImages).take(MAX_MOMENTS_TOTAL_IMAGES).mapIndexed { index, image ->
                runCatching { image.capture() }.onSuccess { uri ->
                    uri?.let { MoodLog.i("MOMENTS_IMAGE_CAPTURED snsId=${target.post.snsId} index=$index bytes=${MediaImage.dataUriBytes(it)}") }
                }.onFailure { error ->
                    MoodLog.w("MOMENTS_IMAGE_CAPTURE_FAILED snsId=${target.post.snsId} index=$index reason=${error.javaClass.simpleName}")
                }.getOrNull()
            }
            // Preserve failed capture slots so the range picker keeps host image indices stable.
            val post = withContext(Dispatchers.IO) { MomentsInteractionEvidence.resolveContactNames(target.post) }
            val context = post.replyContext(historyLimit, imageDataUris = captures,
                includeLocation = dev.jev.wechatmood.core.ModulePrefs.momentsLocationEnabled)
            val host = withContext(Dispatchers.Main.immediate) {
                MessageSniffer.suggestMomentsReply(context, identity, historyLimit)
            }
            if (host) {
                dismiss()
                if (!dismissed) closeNativeMenuAfterReply()
            } else if (!dismissed) {
                Toast.makeText(activity, "帮我评论面板暂不可用，请在微信中重试。", Toast.LENGTH_LONG).show()
            }
        }
        replyJob?.invokeOnCompletion { if (dismissed) scope.cancel() }
    }

    private fun closeNativeMenuAfterReply() {
        val anchor = target.anchor
        val kind = when {
            detailPopup -> MomentsMenu.HookKind.DETAIL
            improvePopup -> MomentsMenu.HookKind.IMPROVE
            else -> MomentsMenu.HookKind.LEGACY
        }
        val anchorId = if (anchor.id == View.NO_ID) "none" else "0x${anchor.id.toString(16)}"
        val improvePopupToClose = if (improvePopup) {
            MomentsMenuPopup.lookupImprovePanel(anchor).panel?.popup
        } else null
        anchor.postOnAnimation {
            if (dismissed || !hasVisibleNativeSurface()) {
                MoodLog.i("MOMENTS_REPLY_MENU_CLOSE kind=$kind anchor=${anchor.javaClass.name} " +
                    "anchorId=$anchorId via=skipped nativeVisible=${hasVisibleNativeSurface()} dismissed=$dismissed")
                return@postOnAnimation
            }
            val clicked = runCatching { anchor.performClick() }.onFailure {
                MoodLog.w("MOMENTS_REPLY_MENU_CLOSE kind=$kind anchor=${anchor.javaClass.name} " +
                    "anchorId=$anchorId via=performClick failed=${it.javaClass.simpleName}")
            }.getOrDefault(false)
            MoodLog.i("MOMENTS_REPLY_MENU_CLOSE kind=$kind anchor=${anchor.javaClass.name} " +
                "anchorId=$anchorId via=performClick invoked=$clicked")

            if (improvePopup && improvePopupToClose != null) anchor.postDelayed({
                val popup = improvePopupToClose
                val stillShowing = runCatching { popup.isShowing }.getOrDefault(false)
                if (stillShowing) {
                    val dismissedPopup = runCatching { popup.dismiss(); true }.getOrDefault(false)
                    MoodLog.i("MOMENTS_REPLY_MENU_CLOSE kind=IMPROVE anchor=${anchor.javaClass.name} " +
                        "anchorId=$anchorId via=popupFallback checkedAfterMs=200 stillShowing=true " +
                        "dismissed=$dismissedPopup")
                } else {
                    MoodLog.i("MOMENTS_REPLY_MENU_CLOSE kind=IMPROVE anchor=${anchor.javaClass.name} " +
                        "anchorId=$anchorId via=performClick checkedAfterMs=200 stillShowing=false")
                }
            }, 200L)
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

    private companion object {
        const val DETAIL_DETACH_GRACE_MS = 32L
        const val POPUP_REVEAL_TIMEOUT_MS = 500L
    }
}
