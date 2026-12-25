package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Window
import android.view.WindowManager
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.graphics.Insets
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.PanelColor
import dev.jev.wechatmood.core.PanelStyleSettings
import dev.jev.wechatmood.core.ReplyContextScope
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.report.ReportSkin
import kotlinx.coroutines.CoroutineScope

/** Native widget assembly only. The owner retains request state and registers business callbacks. */
internal class ReplyDrawerView(private val activity: Activity, private val style: AppDialog,
    private val composition: ReplyComposition, private val instructionDraft: ReplyInstructionDraft,
    initialEffortLabel: String, initialAnalysisEffortLabel: String, initialMemoryEffortLabel: String,
    initialVariantsLabel: String, private val drawerScope: CoroutineScope,
    private val ownsDrawer: () -> Boolean, private val openSettings: () -> Unit,
    private val onEvidence: (ReplyContext) -> Unit,
    private val fitPageWindow: (fromPage: ReplyPage, toPage: ReplyPage, preparePage: () -> Unit) -> Unit,
    private val onReportFullscreen: (Boolean) -> Unit = {}, private val momentsOnly: Boolean = false,
    private val momentsComments: List<String> = emptyList(),
    private val momentsImages: List<ReplyImage> = emptyList(),
    private val momentsImageCount: Int = momentsImages.size) {
    val theme = style.theme
    fun onCopy(click: () -> Unit) { copy.setOnClickListener { attempt(click) } }
    private fun attempt(click: () -> Unit) =
        runCatching(click).onFailure { MoodLog.w("REPLY_UI_FAILED ${it.javaClass.simpleName}"); toast("操作失败，请重试") }
    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    fun dp(value: Int) = theme.dp(value)
    fun pickerLabel(text: String, expanded: Boolean = false) = "$text ${if (expanded) "▴" else "▾"}"
    fun action(text: String, primary: Boolean = false, destructive: Boolean = false,
        quiet: Boolean = false, chevron: Boolean = false, click: () -> Unit = {}) =
        theme.action(if (chevron) pickerLabel(text) else text, primary, quiet = quiet || !primary) {
            attempt(click)
        }.apply {
            if (destructive) setTextColor(theme.error)
            if (primary) setTypeface(typeface, Typeface.BOLD)
        }
    private fun line() = View(activity).apply { setBackgroundColor(Color.TRANSPARENT) }
    private fun roundedInput(view: EditText) {
        fun background(focused: Boolean) = theme.shape(PanelColor.alpha(theme.soft, 0.10f), 12,
            PanelColor.alpha(if (focused) theme.accent else theme.border, 0.28f))
        view.background = background(false)
        view.setOnFocusChangeListener { _, focused -> view.background = background(focused) }
    }
    private val reportHeaderViews = mutableListOf<View>()
    private var windowHeightLimit = Int.MAX_VALUE
    private var expandedResults = false
    private var measuringWindowHeight = false
    var isWindowHeightAnimating = false
    private var homeWindowTransitionActive = false
    private var homeWindowEnvelopeHeight: Int? = null
    private var homeWindowFrameHeight: Int? = null
    val isHomeWindowHeightAnimating get() = homeWindowTransitionActive
    var onUserInteraction: (() -> Unit)? = null
    var onContentHeightChanged: (() -> Unit)? = null
    private var secondaryContentSignature: Pair<ReplyPage, Long>? = null
    private val secondaryContentLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        val page = pageHost.navigation.current
        if (!ReplyDrawerContentFit.isSecondary(page)) {
            secondaryContentSignature = null
        } else if (!measuringWindowHeight && !isWindowHeightAnimating && !isHomeWindowHeightAnimating) {
            val signature = page to contentHeightSignature(pageHost)
            if (secondaryContentSignature != signature) {
                secondaryContentSignature = signature
                onContentHeightChanged?.invoke()
            }
        }
    }
    private fun contentHeightSignature(view: View): Long {
        if (view.visibility == View.GONE) return 0L
        if (view !is ViewGroup) return view.measuredHeight.toLong() + 1L
        var signature = if (view is AdapterView<*>) view.count.toLong() + 1L else 1L
        for (index in 0 until view.childCount) {
            signature = signature * 31L + contentHeightSignature(view.getChildAt(index))
        }
        return signature
    }
    private var homeViewportClipHeight: Int? = null
    private var homeViewportCleanupPending = false
    private var homeViewportSettlementPending = false
    private var homeViewportTargetHeight = -1
    private var homeViewportVisiblePageHeight = -1
    private var homeViewportReservedPageHeight = 0
    private var homeViewportSettlementDiagnostic: (() -> Unit)? = null
    private val homeViewportOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val clipHeight = homeViewportClipHeight?.coerceIn(0, view.height) ?: view.height
            outline.setRoundRect(0, 0, view.width, clipHeight, dp(24).toFloat())
        }
    }
    private val panelBackdropDrawable = ReplyPanelBackdropDrawable(theme.dialogSurface,
        activity.resources.displayMetrics.density)
    private var panelBackdropCapture: ReplyPanelBackdropCapture? = null
    val body = object : LinearLayout(activity) {
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            synchronized(activeDrawers) { activeDrawers.add(this@ReplyDrawerView) }
            viewTreeObserver.addOnGlobalLayoutListener(secondaryContentLayoutListener)
            applyPanelStyle()
        }
        override fun onDetachedFromWindow() {
            viewTreeObserver.removeOnGlobalLayoutListener(secondaryContentLayoutListener)
            secondaryContentSignature = null
            synchronized(activeDrawers) { activeDrawers.remove(this@ReplyDrawerView) }
            releasePanelBackdrop()
            panelWindow = null
            super.onDetachedFromWindow()
        }
        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            applyPanelStyle()
            panelBackdropCapture?.refresh()
        }
        override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
            val clipHeight = homeViewportClipHeight
            if (clipHeight != null && (event.y < 0f || event.y >= clipHeight)) {
                return false
            }
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) onUserInteraction?.invoke()
            return super.dispatchTouchEvent(event)
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                windowHeightLimit else minOf(windowHeightLimit, View.MeasureSpec.getSize(heightMeasureSpec))
            val mode = if (!measuringWindowHeight &&
                (pageHost.navigation.current == ReplyPage.DETAIL || expandedResults || isWindowHeightAnimating ||
                    isHomeWindowHeightAnimating)) View.MeasureSpec.EXACTLY
                else View.MeasureSpec.AT_MOST
            // Compact pages shrink naturally; weighted scroll regions absorb only overflow.
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(limit, mode))
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        style.padContent(this)
        background = panelBackdropDrawable
        outlineProvider = homeViewportOutlineProvider
        clipToOutline = true
        elevation = dp(12).toFloat()
        isFocusableInTouchMode = true
    }

    private var panelWindow: WeakReference<Window>? = null
    private var lastPanelBlurDiagnostic: PanelBlurDiagnostic? = null
    private data class PanelBlurDiagnostic(
        val radius: Int, val sigmaPx: Float, val renderedSigmaPx: Float, val density: Float,
        val transparency: Int, val blur: Int, val tintAlpha: Float, val ready: Boolean,
        val captureWidth: Int, val captureHeight: Int, val windowHeight: Int,
    )

    fun bindPanelWindow(window: Window) {
        panelWindow = WeakReference(window)
        lastPanelBlurDiagnostic = null
        window.setBackgroundDrawable(panelBlurMask())
        window.setClipToOutline(true)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0f)
        applyPanelStyle()
    }

    fun applyPanelStyle() {
        val value = ModulePrefs.panelStyle.normalized
        val density = activity.resources.displayMetrics.density
        if (!reportFullscreen.isFullscreen) body.background = panelBackdropDrawable
        panelBackdropDrawable.setStyle(value, density)
        if (body.isAttachedToWindow) {
            val capture = panelBackdropCapture ?: ReplyPanelBackdropCapture(activity.window.decorView,
                body, panelBackdropDrawable, ::logPanelBackdrop).also { panelBackdropCapture = it }
            capture.setStyle(value, density)
        }
        panelWindow?.get()?.let { window ->
            // All visible blur is CPU-prepared and clipped by body, on every Android version.
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.setDimAmount(0f)
            if (Build.VERSION.SDK_INT >= 31) {
                runCatching { window.setBackgroundBlurRadius(0) }
                    .onFailure { MoodLog.w("PANEL_BLUR_FAILED stage=disable-background error=${it.javaClass.simpleName}") }
                runCatching {
                    val attributes = window.attributes
                    attributes.setBlurBehindRadius(0)
                    attributes.flags = attributes.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
                    window.attributes = attributes
                }.onFailure { MoodLog.w("PANEL_BLUR_FAILED stage=disable-behind error=${it.javaClass.simpleName}") }
            }
        }
        logPanelBackdrop()
    }

    private fun logPanelBackdrop() {
        val value = ModulePrefs.panelStyle.normalized
        val density = activity.resources.displayMetrics.density
        val capture = panelBackdropCapture
        val diagnostic = PanelBlurDiagnostic(capture?.renderedRadius ?: 0,
            ReplyPanelBackdropPolicy.blurSigmaPx(value, density), capture?.renderedSigmaPx ?: 0f, density,
            value.transparency, value.blur, ReplyPanelBackdropPolicy.tintAlpha(value), panelBackdropDrawable.hasSnapshot,
            panelBackdropDrawable.captureWidth, panelBackdropDrawable.captureHeight,
            panelWindow?.get()?.attributes?.height ?: body.height)
        if (diagnostic == lastPanelBlurDiagnostic) return
        lastPanelBlurDiagnostic = diagnostic
        MoodLog.i("PANEL_BLUR_APPLY mode=panel-backdrop radius=${diagnostic.radius} " +
            "sigmaPx=${diagnostic.sigmaPx} renderedSigmaPx=${diagnostic.renderedSigmaPx} density=$density " +
            "transparency=${value.transparency} blur=${value.blur} tintAlpha=${diagnostic.tintAlpha} " +
            "ready=${diagnostic.ready} captureWidth=${diagnostic.captureWidth} captureHeight=${diagnostic.captureHeight} " +
            "windowHeight=${diagnostic.windowHeight} maskRadiusDp=24")
    }

    fun releasePanelBackdrop() {
        panelBackdropCapture?.close()
        panelBackdropCapture = null
        panelBackdropDrawable.release()
    }

    private fun panelBlurMask() = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(24).toFloat()
        setColor(Color.TRANSPARENT)
    }

    val windowContent = object : FrameLayout(activity) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val activeFrameHeight = homeWindowFrameHeight ?: return super.dispatchTouchEvent(event)
            val frame = ReplyHomeWindowFrame.at(activeFrameHeight,
                maxOf(body.height, homeWindowEnvelopeHeight ?: 0))
            if (!frame.containsTouch(event.y - body.top)) return false
            return super.dispatchTouchEvent(event)
        }
    }.apply {
        clipChildren = true
        clipToPadding = true
        addView(body, FrameLayout.LayoutParams(-1, -1, Gravity.BOTTOM))
    }

    private val homeViewportLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (homeViewportCleanupPending) {
            if (homeViewportSettlementPending && ReplyHomeViewportFrame.canClearAfterLayout(body.height, homeViewportTargetHeight)) {
                clearHomeViewportTransition()
            } else {
                updateHomeViewport(homeViewportVisiblePageHeight, homeViewportReservedPageHeight,
                    registerLayoutListener = false)
                if (homeViewportSettlementPending && ReplyHomeViewportFrame.canClearAfterLayout(body.height, homeViewportTargetHeight)) {
                    clearHomeViewportTransition()
                }
            }
        }
    }

    fun prepareHomeViewportTransition(visiblePageHeight: Int, reservedPageHeight: Int) {
        homeViewportSettlementPending = false
        homeViewportSettlementDiagnostic = null
        updateHomeViewport(visiblePageHeight, reservedPageHeight)
    }

    fun homeWindowChromeHeight() = ReplyHomeViewportFrame.chromeHeight(
        body.height, pageHost.height, 0)

    fun prepareHomeWindowTransition(transition: ReplyHomeWindowHeightTransition, chromeHeight: Int,
        surfaceHeight: Int) {
        val visiblePageHeight = transition.viewportHeightAt(chromeHeight, 0f)
        val reservedPageHeight = maxOf(visiblePageHeight,
            transition.viewportHeightAt(chromeHeight, 1f))
        homeWindowEnvelopeHeight = transition.envelopeHeight
        setBodyWindowHeight(transition.envelopeHeight)
        setWindowHeightLimit(transition.envelopeHeight)
        homePager.prepareWindowHeightTransition(transition, chromeHeight,
            (surfaceHeight - chromeHeight).coerceAtLeast(1))
        applyHomeWindowHeightFrame(transition.from)
        updateHomeViewport(visiblePageHeight, reservedPageHeight)
    }

    fun applyHomeWindowHeightFrame(height: Int) {
        homeWindowTransitionActive = true
        homeWindowFrameHeight = height.coerceAtLeast(1)
        if (homeWindowEnvelopeHeight == null) setWindowHeightLimit(height.coerceAtLeast(1))
    }

    fun releaseHomeViewportReservation() {
        homeWindowTransitionActive = false
        homeWindowEnvelopeHeight = null
        homePager.releaseWindowHeightTransition()
        if (!homeViewportCleanupPending) homeWindowFrameHeight = null
        windowHeightLimit = Int.MAX_VALUE
        setBodyMatchWindow()
        body.requestLayout()
    }

    private fun updateHomeViewport(visiblePageHeight: Int, reservedPageHeight: Int,
        registerLayoutListener: Boolean = true) {
        if (body.width <= 0 || body.height <= 0 || reservedPageHeight <= 0) return
        homeViewportVisiblePageHeight = visiblePageHeight
        homeViewportReservedPageHeight = reservedPageHeight
        if (registerLayoutListener && !homeViewportCleanupPending) {
            body.addOnLayoutChangeListener(homeViewportLayoutListener)
        }
        // pageHost can receive unused weighted space when the body is EXACTLY-sized.
        val baseHeight = ReplyHomeViewportFrame.chromeHeight(
            body.measuredHeight, pageHost.measuredHeight, 0,
        )
        val nextClipHeight: Int
        val nextTranslationY: Float
        val nextVisibleBodyHeight: Int
        val activeFrameHeight = homeWindowFrameHeight
        if (activeFrameHeight != null) {
            val frame = ReplyHomeWindowFrame.at(activeFrameHeight,
                maxOf(body.height, homeWindowEnvelopeHeight ?: 0))
            nextClipHeight = frame.clipHeight
            nextTranslationY = frame.translationY
            nextVisibleBodyHeight = frame.visibleBodyHeight
        } else {
            val frame = ReplyHomeViewportFrame.at(baseHeight, visiblePageHeight, reservedPageHeight, body.height)
            nextClipHeight = frame.clipHeight
            nextTranslationY = frame.translationY
            nextVisibleBodyHeight = frame.visibleBodyHeight
        }
        val outlineChanged = homeViewportClipHeight != nextClipHeight
        homeViewportClipHeight = nextClipHeight
        if (body.translationY != nextTranslationY) {
            body.translationY = nextTranslationY
            panelBackdropDrawable.invalidateSelf()
        }
        homeViewportTargetHeight = nextVisibleBodyHeight
        homeViewportCleanupPending = true
        if (outlineChanged) body.invalidateOutline()
    }

    private fun prepareHomeViewportSettlement() {
        if (!homeViewportCleanupPending) return
        homeViewportSettlementPending = true
        if (!body.isAttachedToWindow || !homePager.isShown) {
            clearHomeViewportTransition()
            return
        }
        if (ReplyHomeViewportFrame.canClearAfterLayout(body.height, homeViewportTargetHeight)) {
            clearHomeViewportTransition()
        }
    }

    private fun clearHomeViewportTransition() {
        homeViewportCleanupPending = false
        homeViewportSettlementPending = false
        val outlineChanged = homeViewportClipHeight != null
        homeViewportClipHeight = null
        if (!homeWindowTransitionActive) homeWindowFrameHeight = null
        body.removeOnLayoutChangeListener(homeViewportLayoutListener)
        if (body.translationY != 0f) body.translationY = 0f
        if (outlineChanged) body.invalidateOutline()
        val diagnostic = homeViewportSettlementDiagnostic
        homeViewportSettlementDiagnostic = null
        diagnostic?.invoke()
    }

    private fun setBodyWindowHeight(height: Int) {
        val params = body.layoutParams as? FrameLayout.LayoutParams ?: return
        val nextHeight = height.coerceAtLeast(1)
        if (params.height == nextHeight && params.gravity == Gravity.BOTTOM) return
        params.width = ViewGroup.LayoutParams.MATCH_PARENT
        params.height = nextHeight
        params.gravity = Gravity.BOTTOM
        body.layoutParams = params
    }

    private fun setBodyMatchWindow() {
        val params = body.layoutParams as? FrameLayout.LayoutParams ?: return
        if (params.height == ViewGroup.LayoutParams.MATCH_PARENT && params.gravity == Gravity.BOTTOM) return
        params.width = ViewGroup.LayoutParams.MATCH_PARENT
        params.height = ViewGroup.LayoutParams.MATCH_PARENT
        params.gravity = Gravity.BOTTOM
        body.layoutParams = params
    }

    internal val currentHomeWindowFrameHeight: Int? get() = homeWindowFrameHeight
    private val contentPaddingLeft = body.paddingLeft
    private val contentPaddingTop = body.paddingTop
    private val contentPaddingRight = body.paddingRight
    private val contentPaddingBottom = body.paddingBottom
    private var reportSafeInsets: (Insets) -> Unit = {}
    private val fullscreenContent = ReplyReportFullscreenContent(body) { reportSafeInsets(it) }
    fun bindReportSafeInsets(apply: (Insets) -> Unit) { reportSafeInsets = apply }
    var reportUsesDarkBackground = theme.dark
        private set
    private var reportBackground = theme.dialogSurface
    fun setReportPresentation(skin: ReportSkin, background: Int) {
        reportUsesDarkBackground = skin == ReportSkin.WRAPPED || theme.dark
        reportBackground = background
        if (reportFullscreen.isFullscreen) onReportFullscreen(true)
    }
    fun setReportFullscreenContent(fullscreen: Boolean) {
        if (fullscreen) {
            fullscreenContent.enter(reportBackground)
        } else {
            fullscreenContent.restore()
            applyPanelStyle()
        }
    }
    fun setWindowHeightLimit(height: Int) {
        if (windowHeightLimit == height) return
        windowHeightLimit = height
        body.requestLayout()
    }
    fun measureWindowHeight(width: Int, limit: Int, homePage: ReplyHomePage? = null): Int {
        val previousLimit = windowHeightLimit
        measuringWindowHeight = true
        homePager.measuringWindowHeight = true
        homePager.windowMeasurementPage = homePage
        windowHeightLimit = limit.coerceAtLeast(1)
        return try {
            homePager.forceLayout()
            home.forceLayout()
            pageHost.forceLayout()
            body.forceLayout()
            body.measure(View.MeasureSpec.makeMeasureSpec(width.coerceAtLeast(1), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            if (ReplyDrawerContentFit.isSecondary(pageHost.navigation.current)) {
                val chromeHeight = (body.measuredHeight - pageHost.measuredHeight).coerceAtLeast(0)
                pageHost.forceLayout()
                pageHost.measure(View.MeasureSpec.makeMeasureSpec(pageHost.measuredWidth.coerceAtLeast(1),
                    View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                (chromeHeight + pageHost.measuredHeight).coerceIn(1, limit.coerceAtLeast(1))
            } else body.measuredHeight.coerceAtLeast(1)
        } finally {
            measuringWindowHeight = false
            homePager.measuringWindowHeight = false
            homePager.windowMeasurementPage = null
            windowHeightLimit = previousLimit
            body.requestLayout()
        }
    }
    fun setExpandedResults(expanded: Boolean) {
        if (expandedResults == expanded) return
        expandedResults = expanded
        body.requestLayout()
    }
    fun setSafeInsets(left: Int, right: Int, bottom: Int, top: Int = 0) {
        val safeLeft = contentPaddingLeft + left
        val safeTop = contentPaddingTop + top
        val safeRight = contentPaddingRight + right
        val safeBottom = contentPaddingBottom + bottom
        if (reportFullscreen.isFullscreen) {
            fullscreenContent.applyInsets(Insets.of(left, top, right, bottom))
            updatePageWidth()
        } else if (body.paddingLeft != safeLeft || body.paddingTop != safeTop || body.paddingRight != safeRight || body.paddingBottom != safeBottom) {
            body.setPadding(safeLeft, safeTop, safeRight, safeBottom)
            updatePageWidth()
        }
    }
    init {
        body.addView(View(activity).apply { background = theme.shape(Color.TRANSPARENT, 2) }.also { reportHeaderViews += it },
            LinearLayout.LayoutParams(dp(32), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6) })
    }
    val pageHost = ReplyPageHost(activity)
    val reportFullscreen = ReplyReportFullscreen(reportHeaderViews,
        { ownsDrawer() && pageHost.navigation.current == ReplyPage.DETAIL }, onReportFullscreen)
    fun bindReportFullscreen(action: TextView) = reportFullscreen.bindAction(action)
    fun bindReportToolbar(toolbar: View) = reportFullscreen.bindToolbar(toolbar)
    fun releaseReportFullscreen() { reportFullscreen.restore(); reportFullscreen.unbindAction() }
    private var reportDetailFullWidth = false
    val home = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private lateinit var mainPageContainer: LinearLayout
    fun setReportDetailWidth(fullWidth: Boolean) {
        reportDetailFullWidth = fullWidth
        updatePageWidth()
    }
    private fun updatePageWidth() {
        val params = pageHost.layoutParams as? LinearLayout.LayoutParams ?: return
        val fullWidth = pageHost.navigation.current == ReplyPage.DETAIL && reportDetailFullWidth
        body.clipToPadding = !fullWidth
        // Remove only the original side spacing; keep any navigation/cutout safe inset.
        val left = if (fullWidth) -contentPaddingLeft else 0
        val right = if (fullWidth) -contentPaddingRight else 0
        if (params.leftMargin == left && params.rightMargin == right) return
        params.leftMargin = left
        params.rightMargin = right
        pageHost.layoutParams = params
    }
    fun showPage(page: ReplyPage) {
        if (!ownsDrawer()) return
        val fromPage = pageHost.navigation.current
        val focused = body.findFocus()
        val imeVisible = ViewCompat.getRootWindowInsets(body)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (imeVisible) {
            body.requestFocus()
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(focused?.windowToken ?: body.windowToken, 0)
        } else if (focused is EditText) body.requestFocus()
        fitPageWindow(fromPage, page) {
            pageHost.show(page, beforeDisplay = {
                // Keep the current surface and toolbar until the destination is installed.
            }, afterDisplay = {
                reportFullscreen.onPageChanged(page)
                updatePageWidth()
            })
        }
    }
    fun secondaryPage(title: String, content: View, scrolling: Boolean = true) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val heading = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(action("‹ 返回", quiet = true) { showPage(ReplyPage.HOME) }.apply {
                textSize = 13f; minHeight = dp(38); contentDescription = "返回主页"
            }, LinearLayout.LayoutParams(-2, dp(38)))
            addView(theme.label(title, 14f, bold = true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        }
        addView(heading)
        val region = if (scrolling) ScrollView(activity).apply { addView(content); isFillViewport = true } else content
        addView(region, LinearLayout.LayoutParams(-1, -2, 1f).apply { topMargin = dp(6) })
    }
    fun mountHeading(reportHeading: ReplyReportHeading) {
        reportHeaderViews += reportHeading
        body.addView(reportHeading)
        if (!momentsOnly) body.addView(theme.label("言外 ${BuildConfig.VERSION_NAME} · 狗头军师 · 关系攻略师", 12f, theme.muted).apply {
            setSingleLine(true)
            includeFontPadding = false
        }.also { reportHeaderViews += it }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        if (!momentsOnly) body.addView(ReplyWeatherRow(activity, theme, drawerScope) { openSettings() }.also { reportHeaderViews += it },
            LinearLayout.LayoutParams(-1, dp(44)))
        body.addView(line().also { reportHeaderViews += it }, LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(if (momentsOnly) 8 else 12); bottomMargin = dp(if (momentsOnly) 8 else 12) })
        body.addView(pageHost, LinearLayout.LayoutParams(-1, -2, 1f))
    }
    val progress = ReplyLoadingView(activity, theme)
    val scroll = ScrollView(activity).apply { isFillViewport = false; clipToPadding = false }
    val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(8)) }
    val moreResults = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, dp(ReplyDrawerSizing.TOOL_GAP_DP))
    }
    val gap = dp(ReplyDrawerSizing.CONTROL_GAP_DP)
    private fun spacedRow(margin: Int = gap) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = margin }
    private fun buttonRow(vararg buttons: TextView, height: Int = 38, padding: Int = 3,
        weighted: Boolean = true) = LinearLayout(activity).apply {
        isBaselineAligned = false
        buttons.forEachIndexed { index, button ->
            button.textSize = 12.5f
            button.minHeight = dp(height)
            button.setSingleLine(true)
            button.setPadding(dp(padding), 0, dp(padding), 0)
            val params = if (weighted) LinearLayout.LayoutParams(0, dp(height), 1f)
                else LinearLayout.LayoutParams(-2, dp(height))
            addView(button, params.apply {
                if (index > 0) marginStart = gap
            })
        }
    }
    fun roleLabel() = if (composition.relationship == ReplyRelationship.UNSPECIFIED) "选择身份"
        else "身份 · ${composition.relationship.displayLabel(composition.customRelationship)}"
    val rolePicker = action(roleLabel(), chevron = true).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
    }
    fun historyLabel() = "最近 ${composition.historyLimit} 条"
    val historyPicker = action(historyLabel(), chevron = true)
    fun focusBeforeLabel() = "向上 ${composition.focusRange.beforeCount} 条"
    fun focusAfterLabel() = "向下 ${composition.focusRange.afterCount} 条"
    val focusBeforePicker = action(focusBeforeLabel(), chevron = true)
    val focusAfterPicker = action(focusAfterLabel(), chevron = true)
    val focusHistoryRow = LinearLayout(activity).apply {
        isBaselineAligned = false
        addView(buttonRow(focusBeforePicker, focusAfterPicker, height = 48, padding = 4),
            LinearLayout.LayoutParams(-1, -2))
    }
    val focusHistorySection = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(theme.label("长按消息上下文 · 目标消息另计且必含", 11.5f, theme.muted),
            LinearLayout.LayoutParams(-1, -2))
        addView(focusHistoryRow, LinearLayout.LayoutParams(-1, -2))
    }
    val conversationSearch = action("搜索对话 · 找原文")
    val dataToolsEntry = action("微信数据工具 · 联系人、群聊、聊天记录与导出")
    val groupRolesEntry = action("群聊分工图 · 本地统计", quiet = true)
    val memoryTimeline = action("共同回忆时间线")
    val effortButton = action(initialEffortLabel, chevron = true)
    val analysisEffortButton = action(initialAnalysisEffortLabel, chevron = true)
    val memoryEffortButton = action(initialMemoryEffortLabel, chevron = true)
    val variantButton = action(initialVariantsLabel, chevron = true)
    val momentsTargetPicker = action("回复对象：整条朋友圈", quiet = true, chevron = true)
    val momentsLengthPicker = action("长度：简短", quiet = true, chevron = true)
    private val toneChipButtons: Map<MomentsReplyTone, TextView>
    private lateinit var moreToneChipButtons: Map<MomentsReplyTone, TextView>
    val moreMomentsToneRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false
    }
    var selectedMomentsTone: MomentsReplyTone? = null
        private set
    var selectedMomentsLength: MomentsReplyLength = MomentsReplyLength.SHORT
        private set
    var momentsDensity: MomentsCandidateDensity = MomentsCandidateDensity.COMFORTABLE
        private set
    var selectedMomentsComment: String? = null
        private set
    var selectedMomentsScope: MomentsAnalysisScope = MomentsAnalysisScope.DEFAULT
        private set
    var onMomentsOptionsChanged: (() -> Unit)? = null
    val selectors = listOf(rolePicker, effortButton, historyPicker)
    val selectorGrid = object : LinearLayout(activity) {
        private var rows: List<List<ReplyDrawerSizing.Selector>> = emptyList()
        init { orientation = VERTICAL }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthDp = View.MeasureSpec.getSize(widthMeasureSpec) / resources.displayMetrics.density
            val next = ReplyDrawerSizing.selectorRows(widthDp, resources.configuration.fontScale)
            if (rows != next) {
                selectors.forEach { (it.parent as? ViewGroup)?.removeView(it) }
                removeAllViews()
                next.forEachIndexed { rowIndex, row ->
                    val controls = buttonRow(*row.map { selectors[it.ordinal] }.toTypedArray(), height = 48, padding = 4)
                    row.forEach { selector ->
                        selectors[selector.ordinal].setAutoSizeTextTypeUniformWithConfiguration(10, 12, 1, TypedValue.COMPLEX_UNIT_SP)
                        selectors[selector.ordinal].ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    addView(controls, LinearLayout.LayoutParams(-1, -2).apply { if (rowIndex > 0) topMargin = gap })
                }
                rows = next
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
    init {
        results.addView(selectorGrid, spacedRow())
        results.addView(focusHistorySection, spacedRow())
    }
    init { conversationSearch.tag = "reply_conversation_search" }
    init { groupRolesEntry.tag = "reply_group_roles" }
    init { memoryTimeline.tag = "reply_memory_timeline" }
    init { effortButton.tag = "reply_effort" }
    init { analysisEffortButton.tag = "reply_analysis_effort" }
    init { memoryEffortButton.tag = "reply_memory_effort" }
    val knowledgePicker = ReplyKnowledgePicker(activity, theme) {}
    init {
        // These two reply settings remain on the Moments home page; chat keeps them on its tools page.
        if (momentsOnly) results.addView(toolRow(knowledgePicker, variantButton), spacedRow())
    }
    private fun momentsToneChip(tone: MomentsReplyTone) = action(tone.label, quiet = true).apply {
        textSize = 11.5f; minHeight = dp(32); setPadding(dp(8), 0, dp(8), 0)
        contentDescription = "朋友圈评论语气：${tone.label}"
        setOnClickListener { setMomentsTone(if (selectedMomentsTone == tone) null else tone) }
    }
    private fun moreMomentsToneChip(tone: MomentsReplyTone) = action(tone.label, quiet = true).apply {
        tag = "moments_more_tone_${tone.name.lowercase()}"
        textSize = 11.5f; minHeight = dp(32); setPadding(dp(8), 0, dp(8), 0)
        contentDescription = "朋友圈评论语气：${tone.label}"
        setOnClickListener { setMomentsTone(if (selectedMomentsTone == tone) null else tone) }
    }
    private val momentsToneRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false
    }
    init {
        toneChipButtons = MomentsReplyTone.entries.associateWith(::momentsToneChip)
        moreToneChipButtons = MomentsReplyTone.entries.associateWith(::moreMomentsToneChip)
        moreMomentsToneRow.addView(theme.label("语气", 11f, theme.muted).apply {
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(-2, dp(32)).apply { marginEnd = dp(4) })
        moreToneChipButtons.values.forEachIndexed { index, button ->
            moreMomentsToneRow.addView(button, LinearLayout.LayoutParams(-2, dp(32)).apply {
                if (index > 0) marginStart = dp(4)
            })
        }
        if (momentsOnly) {
            momentsTargetPicker.textSize = 11.5f
            momentsTargetPicker.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            momentsTargetPicker.setPadding(dp(7), dp(3), dp(5), dp(3))
            momentsTargetPicker.isSingleLine = true
            momentsTargetPicker.ellipsize = android.text.TextUtils.TruncateAt.END
            momentsLengthPicker.textSize = 11.5f
            momentsLengthPicker.setPadding(dp(5), dp(3), dp(5), dp(3))
            momentsLengthPicker.contentDescription = "选择评论候选长度，默认简短"
            val targetRow = LinearLayout(activity).apply {
                isBaselineAligned = false
                addView(momentsTargetPicker, LinearLayout.LayoutParams(0, dp(38), 1.55f))
                addView(momentsLengthPicker, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(5) })
            }
            results.addView(targetRow, spacedRow(dp(5)))
            momentsToneRow.addView(theme.label("语气", 11f, theme.muted).apply {
                gravity = Gravity.CENTER_VERTICAL
            }, LinearLayout.LayoutParams(-2, dp(32)).apply { marginEnd = dp(4) })
            toneChipButtons.values.forEachIndexed { index, button ->
                momentsToneRow.addView(button, LinearLayout.LayoutParams(-2, dp(32)).apply {
                    if (index > 0) marginStart = dp(4)
                })
            }
            val toneScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false; clipToPadding = false
                addView(momentsToneRow, ViewGroup.LayoutParams(-2, -2))
                contentDescription = "朋友圈评论语气预设，可横向滚动"
            }
            results.addView(toneScroll, spacedRow(dp(2)))
        }
    }
    fun setMomentsTone(tone: MomentsReplyTone?) {
        if (selectedMomentsTone == tone) return
        selectedMomentsTone = tone
        updateMomentsOptions()
        onMomentsOptionsChanged?.invoke()
    }
    fun setMomentsLength(length: MomentsReplyLength) {
        if (selectedMomentsLength == length) return
        selectedMomentsLength = length
        updateMomentsOptions()
        onMomentsOptionsChanged?.invoke()
    }
    fun setMomentsComment(comment: String?) {
        val next = comment?.lineSequence()?.map(String::trim)?.filter { it in momentsComments }
            ?.distinct()?.joinToString("\n")?.takeIf(String::isNotBlank)
        if (selectedMomentsComment == next) return
        selectedMomentsComment = next
        updateMomentsOptions()
        onMomentsOptionsChanged?.invoke()
    }
    fun setMomentsScope(scope: MomentsAnalysisScope) {
        if (selectedMomentsScope == scope) return
        selectedMomentsScope = scope
        updateMomentsOptions()
        onMomentsOptionsChanged?.invoke()
    }
    fun setMomentsDensity(density: MomentsCandidateDensity) {
        momentsDensity = density
        updateMomentsOptions()
    }
    fun setMomentsControlsEnabled(enabled: Boolean) {
        momentsTargetPicker.isEnabled = enabled && momentsOnly
        momentsLengthPicker.isEnabled = enabled
        toneChipButtons.values.forEach { it.isEnabled = enabled }
        moreMomentsLengthPicker.isEnabled = enabled
        moreToneChipButtons.values.forEach { it.isEnabled = enabled }
        momentsDensityButton.isEnabled = enabled
        moreMomentsDensityButton.isEnabled = enabled
    }
    private fun updateMomentsOptions() {
        if (!momentsOnly) return
        val selectedComment = selectedMomentsComment
        val availableCount = momentsImages.size
        val totalCount = momentsImageCount.coerceAtMost(MAX_MOMENTS_TOTAL_IMAGES)
        val selectedCount = selectedMomentsScope.selectedIndices(availableCount).size
        val scopeLabel = when {
            totalCount > 0 && selectedMomentsScope.imageIndices == null ->
                if (selectedMomentsScope.text) "全部" else "仅图片"
            totalCount > 0 && selectedMomentsScope.text && selectedCount == availableCount &&
                selectedCount == totalCount -> "全部"
            selectedMomentsScope.text && selectedCount == 0 -> "仅文字"
            !selectedMomentsScope.text && selectedCount > 0 && selectedCount == availableCount &&
                selectedCount == totalCount -> "仅图片"
            else -> selectedMomentsScope.label(availableCount)
        }
        val comments = selectedComment?.lineSequence()?.filter(String::isNotBlank)?.toList().orEmpty()
        val objectLabel = when (comments.size) {
            0 -> "整条朋友圈"
            1 -> comments.single().replace(Regex("\\s+"), " ").take(18)
            else -> "已选${comments.size}条评论"
        }
        val pickerText = "回复：$objectLabel · $scopeLabel · 已选${selectedCount}图"
        momentsTargetPicker.text = pickerLabel(pickerText)
        momentsTargetPicker.contentDescription = if (comments.isEmpty())
            "当前回复对象为整条朋友圈；回复范围：$scopeLabel，已选${selectedCount}张图片，点击更改"
        else "当前选择${comments.size}条评论；回复范围：$scopeLabel，已选${selectedCount}张图片，点击更改"
        momentsLengthPicker.text = pickerLabel("长度：${selectedMomentsLength.label}")
        momentsLengthPicker.contentDescription = "评论候选长度：${selectedMomentsLength.label}"
        toneChipButtons.forEach { (tone, button) ->
            val selected = selectedMomentsTone == tone
            button.isSelected = selected
            button.background = theme.shape(if (selected) PanelColor.alpha(theme.soft, 0.16f) else Color.TRANSPARENT, 16,
                if (selected) PanelColor.alpha(theme.accent, 0.42f) else Color.TRANSPARENT)
            button.contentDescription = "评论语气：${tone.label}${if (selected) "，已选择，再次点击取消" else "，点击选择"}"
        }
        moreMomentsLengthPicker.text = momentsLengthPicker.text
        moreMomentsLengthPicker.contentDescription = momentsLengthPicker.contentDescription
        moreToneChipButtons.forEach { (tone, button) ->
            val selected = selectedMomentsTone == tone
            button.isSelected = selected
            button.background = theme.shape(if (selected) PanelColor.alpha(theme.soft, 0.16f) else Color.TRANSPARENT, 16,
                if (selected) PanelColor.alpha(theme.accent, 0.42f) else Color.TRANSPARENT)
            button.contentDescription = "评论语气：${tone.label}${if (selected) "，已选择，再次点击取消" else "，点击选择"}"
        }
        moreMomentsDensityButton.text = "候选密度：${momentsDensity.label}"
        moreMomentsDensityButton.contentDescription = "候选显示密度：${momentsDensity.label}，点击切换舒适或紧凑"
    }
    val styleCapture = action("读取中…").apply { isEnabled = false }
    val styleTidy = action("整理", chevron = true)
    val styleClear = action("清空")
    private fun thresholdButton(label: String) = action("读取中…", quiet = true).apply {
        isEnabled = false
        textSize = 13f
        minHeight = dp(48)
        setSingleLine(true)
        setPadding(dp(3), 0, dp(3), 0)
        contentDescription = "设置${label}的自动整理条数"
    }
    private fun analysisSwitch(label: String, tagValue: String) = ReplySwitch(activity, theme, label).apply {
        tag = tagValue
        contentDescription = label
    }
    val analysisImageSwitch = analysisSwitch("分析图片", "analysis_image_enabled")
    val analysisEmojiSwitch = analysisSwitch("分析表情", "analysis_emoji_enabled")
    val analysisContextSwitch = analysisSwitch("结合聊天上下文", "analysis_context_enabled")
    val analysisContextBefore = action("往上 24 条", quiet = true, chevron = true).apply {
        tag = "analysis_context_before"
    }
    val analysisContextAfter = action("往下 0 条", quiet = true, chevron = true).apply {
        tag = "analysis_context_after"
    }
    val chatLocationSwitch = analysisSwitch("聊天使用位置", "analysis_location_enabled")
    val chatAntiRecallSwitch = analysisSwitch("聊天防撤回", "chat_anti_recall")
    val chatAntiRecallOutgoingSwitch = analysisSwitch("防撤回自己的消息", "chat_anti_recall_outgoing")
    val chatAntiRecallBadgeButton = action("撤回标记：图标", quiet = true, chevron = true).apply {
        tag = "chat_anti_recall_badge"
    }
    val momentsLocationSwitch = analysisSwitch("朋友圈使用位置", "moments_location_enabled")
    val momentsAntiDeleteSwitch = analysisSwitch("朋友圈防撤回", "moments_anti_delete")
    val momentsShowCachedSwitch = analysisSwitch("显示缓存与已删除", "moments_filter_show_cached")
    val conversationLearningSwitch = analysisSwitch("口吻与档案学习", "conversation_learning")
    val moreReplyEffortButton = action(initialEffortLabel, chevron = true).apply { tag = "reply_more_effort" }
    val moreMomentsLengthPicker = action("长度：简短", quiet = true, chevron = true).apply {
        tag = "moments_more_length"
    }
    val moreMomentsDensityButton = action("候选密度：舒适", quiet = true).apply {
        tag = "moments_more_density"
    }
    val moreWeatherRefreshButton = action("天气自动刷新：每 ${ModulePrefs.weatherRefreshMinutes} 分钟",
        quiet = true, chevron = true).apply { tag = "more_weather_refresh" }
    val resetMoreButton = action("重置本页设置", quiet = true)
    val cacheStats = theme.label("当前缓存：读取中…", 12f, theme.muted).apply {
        minHeight = dp(44)
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        contentDescription = "当前缓存，点击刷新统计"
    }
    val cacheCapacityButton = action("容量上限：5,000 条 / 32 MB", chevron = true)
    val historyCapacityButton = action("历史保留上限：32 MB · 3,200 条", chevron = true)
    val cacheClearOlderButton = action("清除早于…", chevron = true)
    val cacheKeepNewestButton = action("只保留最近…", chevron = true)
    val cacheClearNewestButton = action("清除最近…", chevron = true)
    val clearAnalysisCacheButton = action("清空分析缓存", destructive = true, quiet = true)
    val clearConversationAnalysisCacheButton = action("清空本对话", quiet = true).apply {
        contentDescription = "清空本对话分析缓存"
    }
    val copyDiagnosticsButton = action("复制诊断日志", quiet = true)
    val exportDiagnosticsButton = action("导出运行日志", quiet = true)
    val styleThreshold = thresholdButton("口吻")
    val profileThreshold = thresholdButton("档案")
    private data class UsageSwitchSet(val container: LinearLayout, val switches: Map<ReplyContextScope, ReplySwitch>)
    private fun usageSwitches(trackKey: String, trackLabel: String): UsageSwitchSet {
        val switches = linkedMapOf<ReplyContextScope, ReplySwitch>()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "reply_${trackKey}_usage"
        }
        ReplyContextScope.entries.chunked(2).forEach { scopes ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
            scopes.forEachIndexed { index, scope ->
                val toggle = ReplySwitch(activity, theme, scope.label, compact = true).apply {
                    isEnabled = false
                    tag = "reply_${trackKey}_scope_${scope.wire}"
                    contentDescription = "${trackLabel}用于${scope.label}"
                }
                switches[scope] = toggle
                row.addView(toggle, LinearLayout.LayoutParams(0, dp(40), 1f).apply { if (index > 0) marginStart = dp(4) })
            }
            if (scopes.size == 1) row.addView(View(activity), LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(4) })
            container.addView(row, LinearLayout.LayoutParams(-1, dp(40)).apply { if (container.childCount > 0) topMargin = dp(4) })
        }
        // A faint outline keeps each switch tappable without introducing a light card fill.
        switches.values.forEach { it.background = theme.shape(Color.TRANSPARENT, 10,
            PanelColor.alpha(theme.border, 0.30f)) }
        return UsageSwitchSet(container, switches)
    }
    private fun moreUsageSwitches(trackKey: String, scopes: List<ReplyContextScope>): UsageSwitchSet {
        val switches = linkedMapOf<ReplyContextScope, ReplySwitch>()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "more_${trackKey}_usage"
        }
        scopes.chunked(2).forEach { rowScopes ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
            rowScopes.forEachIndexed { index, scope ->
                val toggle = ReplySwitch(activity, theme, scope.label, compact = true).apply {
                    isEnabled = false
                    tag = "more_${trackKey}_usage_${scope.wire}"
                    contentDescription = "${if (trackKey == "style") "口吻" else "档案"}用于${scope.label}"
                    background = theme.shape(Color.TRANSPARENT, 10, PanelColor.alpha(theme.border, 0.30f))
                }
                switches[scope] = toggle
                row.addView(toggle, LinearLayout.LayoutParams(0, dp(40), 1f).apply { if (index > 0) marginStart = dp(4) })
            }
            if (rowScopes.size == 1) row.addView(View(activity), LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(4) })
            container.addView(row, LinearLayout.LayoutParams(-1, dp(40)).apply { if (container.childCount > 0) topMargin = dp(4) })
        }
        return UsageSwitchSet(container, switches)
    }
    private val moreVisibleScopes = if (momentsOnly) listOf(
        ReplyContextScope.MOMENTS_ANALYSIS, ReplyContextScope.MOMENTS_REPLY) else ReplyContextScope.entries.toList()
    private val moreStyleUsageViews = moreUsageSwitches("style", moreVisibleScopes)
    private val moreProfileUsageViews = moreUsageSwitches("profile", moreVisibleScopes)
    val moreStyleUsage = moreStyleUsageViews.container
    val moreStyleUsageSwitches = moreStyleUsageViews.switches
    val moreProfileUsage = moreProfileUsageViews.container
    val moreProfileUsageSwitches = moreProfileUsageViews.switches
    private val styleUsageViews = usageSwitches("style", "口吻")
    private val profileUsageViews = usageSwitches("profile", "档案")
    val styleUsage = styleUsageViews.container
    val styleUsageSwitches = styleUsageViews.switches
    val profileUsage = profileUsageViews.container
    val profileUsageSwitches = profileUsageViews.switches
    val profileCapture = action("读取中…").apply { isEnabled = false }
    val profileTidy = action("整理", chevron = true)
    val profileClear = action("清空")
    init {
        styleCapture.tag = "reply_style_capture"
        styleTidy.tag = "reply_style_tidy"
        styleClear.tag = "reply_style_clear"
        styleThreshold.tag = "reply_tidy_threshold"
        profileThreshold.tag = "reply_profile_tidy_threshold"
        styleUsage.tag = "reply_style_usage"
        profileUsage.tag = "reply_profile_usage"
        profileCapture.tag = "reply_profile_capture"
        profileTidy.tag = "reply_profile_tidy"
        profileClear.tag = "reply_profile_clear"
    }
    private fun learningSection(label: String, accent: Int, capture: TextView, tidy: TextView,
        clear: TextView, threshold: TextView, usage: View) = LinearLayout(activity).apply {
        isBaselineAligned = false
        setPadding(dp(4), dp(4), dp(4), dp(4))
        background = theme.shape(Color.TRANSPARENT, 12, PanelColor.alpha(theme.border, 0.32f))
        addView(theme.label(label, 12f, accent, bold = true).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(dp(30), -1))
        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        column.addView(buttonRow(capture, tidy, clear, height = 48, weighted = true),
            LinearLayout.LayoutParams(-1, dp(48)))
        column.addView(threshold, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = gap })
        column.addView(usage, LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap })
        addView(column, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        listOf(capture, tidy, clear, threshold).forEach { button ->
            // Fit the full label inside its cell even with large system fonts.
            button.setHorizontallyScrolling(false)
            button.setAutoSizeTextTypeUniformWithConfiguration(11, 13, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        tidy.contentDescription = "整理${label}，选择对话条数"
        clear.contentDescription = "清空${label}"
    }
    val learningBodies = LearningTrack.entries.associateWith {
        LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    }
    val learningStatus = LearningTrack.entries.associateWith {
        theme.label("尚未开始整理", 12f, theme.muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    }
    val learningCancel = LearningTrack.entries.associateWith { action("取消整理", quiet = true).apply { visibility = View.GONE } }
    val learningRetry = LearningTrack.entries.associateWith { action("重试未完成部分", primary = true).apply { visibility = View.GONE } }
    private fun learningPage(track: LearningTrack, title: String, section: View): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(section)
            addView(learningStatus.getValue(track), spacedRow())
            addView(learningCancel.getValue(track))
            addView(learningRetry.getValue(track))
            addView(learningBodies.getValue(track), spacedRow())
        }
        return secondaryPage(title, content)
    }
    init {
        pageHost.addPage(ReplyPage.STYLE, learningPage(LearningTrack.STYLE, "口吻",
            learningSection("口吻", theme.accent, styleCapture, styleTidy, styleClear, styleThreshold, styleUsage)))
        pageHost.addPage(ReplyPage.PROFILE, learningPage(LearningTrack.PROFILE, "档案",
            learningSection("档案", theme.muted, profileCapture, profileTidy, profileClear, profileThreshold, profileUsage)))
    }
    val roleToggle = action("角色背景", quiet = true, chevron = true)
    val instructionToggle = action("本次补充", quiet = true, chevron = true)
    val disclosureRow = LinearLayout(activity)
    init {
        listOf(roleToggle, instructionToggle).forEachIndexed { index, toggle ->
            toggle.textSize = 12f; toggle.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            toggle.maxLines = 2; toggle.ellipsize = android.text.TextUtils.TruncateAt.END
            toggle.setPadding(dp(4), dp(4), dp(4), dp(4))
            disclosureRow.addView(toggle, LinearLayout.LayoutParams(0, -2, 1f).apply { if (index > 0) marginStart = gap })
        }
        results.addView(disclosureRow, spacedRow(dp(12)))
    }
    val roleEditor = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }.also { results.addView(it, LinearLayout.LayoutParams(-1, -2)) }
    val customRole = EditText(activity).apply {
        hint = "填写对方名称或身份，如：小林、前同事"
        contentDescription = "自定义对方身份，最多 ${ReplyRelationship.MAX_CUSTOM_LENGTH} 字"
        textSize = 14f; setTextColor(theme.ink); setHintTextColor(theme.muted)
        inputType = InputType.TYPE_CLASS_TEXT; setSingleLine(true); minHeight = dp(48)
        filters = arrayOf(InputFilter.LengthFilter(ReplyRelationship.MAX_CUSTOM_LENGTH)); isSaveEnabled = false
        setPadding(dp(10), dp(10), dp(10), dp(10))
        setText(composition.customRelationship)
        visibility = if (composition.relationship == ReplyRelationship.OTHER) View.VISIBLE else View.GONE
        roundedInput(this)
    }
    init {
        roleEditor.addView(customRole, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = gap })
    }
    val identityBackground = EditText(activity).apply {
        hint = "这个角色的经历、偏好或相处方式（选填）"
        textSize = 14f; setTextColor(theme.ink); setHintTextColor(theme.muted)
        gravity = Gravity.TOP or Gravity.START; minLines = 2; maxLines = 4
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        filters = arrayOf(InputFilter.LengthFilter(2000)); isSaveEnabled = false
        setPadding(dp(10), dp(10), dp(10), dp(10))
        setText(composition.background.text)
        roundedInput(this)
    }
    init {
        roleEditor.addView(identityBackground, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = gap })
    }
    val saveIdentityButton = action("保存角色")
    private fun styleEditorAction(button: TextView) {
        button.textSize = 13f; button.setPadding(dp(4), dp(6), dp(4), dp(6))
    }
    val instructionEditor = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    val instruction = EditText(activity).apply {
        hint = "这次想怎么回？如：委婉拒绝、别太正式（选填）"
        textSize = 14f; setTextColor(theme.ink); setHintTextColor(theme.muted)
        gravity = Gravity.TOP or Gravity.START; minLines = 2; maxLines = 4; minHeight = dp(48)
        setPadding(dp(10), dp(10), dp(10), dp(10))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        filters = arrayOf(InputFilter.LengthFilter(ReplyInstructionDraft.MAX_LENGTH)); isSaveEnabled = false
        setText(instructionDraft.text)
        roundedInput(this)
    }
    init { instructionEditor.addView(instruction, LinearLayout.LayoutParams(-1, -2)) }
    val saveInstructionButton = action("保存")
    val clearInstructionButton = action("清空")
    val instructionActions = LinearLayout(activity).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        // Match the role action's one-third width and spacing; keep both actions on the right.
        addView(Space(activity), LinearLayout.LayoutParams(0, -1, 1f).apply { rightMargin = gap })
        listOf(saveInstructionButton, clearInstructionButton).forEachIndexed { index, button ->
            styleEditorAction(button)
            addView(button, LinearLayout.LayoutParams(0, -1, 1f).apply { if (index == 0) rightMargin = gap })
        }
    }
    init {
        instructionEditor.addView(instructionActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap })
        results.addView(instructionEditor, LinearLayout.LayoutParams(-1, -2))
    }
    val generateButton = action(if (momentsOnly) "生成评论" else "生成回复", primary = true)
    val topicButton = action("找找话题")
    val shorter = action("更简短", quiet = true)
    val generationActions = LinearLayout(activity)
    init {
        listOf(saveIdentityButton, generateButton, topicButton).forEachIndexed { index, button ->
            styleEditorAction(button)
            // Let large system fonts wrap instead of clipping an action or shrinking the touch target.
            generationActions.addView(button, LinearLayout.LayoutParams(0, -1, 1f).apply { if (index < 2) rightMargin = gap })
        }
        results.addView(generationActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        if (momentsOnly) topicButton.visibility = View.GONE
    }
    val state = theme.label("", 12f, theme.muted).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, dp(6), 0, dp(6))
    }.also { results.addView(it) }
    val stale = action("有新消息 · 重新读取", quiet = true)
    init {
        stale.visibility = View.GONE
        results.addView(stale, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(8) })
    }
    val replyTitle = action("", quiet = true) { if (!momentsOnly) composition.result?.context?.let(onEvidence) }.apply {
        textSize = 12f; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, 0)
    }
    val phraseLibraryButton = action("我的话术库")
    val savePhraseButton = action("保存这条话术")
    val clearResults = action("清空结果")
    val momentsDensityButton = action("舒适", quiet = true)
    val resultHeader = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(replyTitle, LinearLayout.LayoutParams(0, -2, 1f))
        if (momentsOnly) addView(momentsDensityButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = gap })
        addView(clearResults, LinearLayout.LayoutParams(-2, -2).apply { marginStart = gap })
    }.also { results.addView(it) }
    val topicTitle = theme.label("", 14f, bold = true).also { results.addView(it) }
    val parts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }.also { results.addView(it) }
    val topicHint = theme.label("", 12f, theme.muted).apply { setPadding(0, dp(6), 0, dp(4)) }.also { results.addView(it) }
    val reasonToggle = action("为什么这样回", quiet = true, chevron = true)
    val reason = theme.label("", 12f, theme.muted).apply { visibility = View.GONE }
    fun reasonLabel() = pickerLabel(when {
        reason.visibility == View.VISIBLE -> "收起理由"
        composition.result?.topics != null -> "为什么聊这个"
        else -> "为什么这样回"
    }, expanded = reason.visibility == View.VISIBLE)
    init {
        reasonToggle.setOnClickListener {
            val expanded = reason.visibility != View.VISIBLE
            reason.visibility = if (expanded) View.VISIBLE else View.GONE
            reasonToggle.text = reasonLabel()
        }
    }
    val resultActions = LinearLayout(activity)
    val phraseActions = toolRow(phraseLibraryButton, savePhraseButton)

    /** Tools share compact cells; the main selectors and learning pages retain their own sizing. */
    private fun toolRow(vararg controls: View) = LinearLayout(activity).apply {
        isBaselineAligned = false
        val height = dp(ReplyDrawerSizing.toolControlHeight(resources.configuration.fontScale))
        controls.forEachIndexed { index, control ->
            val button = if (control is ReplyKnowledgePicker) control.button else control as TextView
            button.minHeight = height
            button.includeFontPadding = false
            button.setSingleLine(false)
            button.maxLines = 2
            button.ellipsize = null
            button.setHorizontallyScrolling(false)
            button.setLineSpacing(0f, 1f)
            button.setPadding(dp(6), dp(3), dp(6), dp(3))
            button.setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, TypedValue.COMPLEX_UNIT_SP)
            if (control is ReplyKnowledgePicker) {
                // Size the actual clickable button as well as its wrapper.
                button.layoutParams = FrameLayout.LayoutParams(-1, -1)
            }
            addView(control, LinearLayout.LayoutParams(0, height, 1f).apply {
                if (index > 0) marginStart = dp(ReplyDrawerSizing.TOOL_GAP_DP)
            })
        }
    }

    val homePager = ReplyHomePager(activity, {}, singlePageMode = true).apply {
        isPageExpanded = { page -> page == ReplyHomePage.MAIN &&
            ReplyDrawerSizing.expandsResults(composition.result != null, composition.result?.topics != null) }
        isWindowHeightAnimating = { this@ReplyDrawerView.isWindowHeightAnimating || this@ReplyDrawerView.isHomeWindowHeightAnimating }
        isHomeWindowHeightAnimating = { this@ReplyDrawerView.isHomeWindowHeightAnimating }
        onViewportFrame = ::updateHomeViewport
        onViewportWillSettle = ::prepareHomeViewportSettlement
        onTransitionDiagnostic = ::logHomeViewportTransition
    }

    private fun logHomeViewportTransition(phase: String, fromHeight: Int, targetHeight: Int, viewportHeight: Int) {
        if (phase == "settle" && homeViewportCleanupPending) {
            homeViewportSettlementDiagnostic = { logHomeViewportTransition(phase, fromHeight, targetHeight, viewportHeight) }
            return
        }
        val message = StringBuilder("REPLY_HOME_TRANSITION phase=")
        message.append(phase).append(" fromHeight=").append(fromHeight).append(" targetHeight=").append(targetHeight)
        message.append(" viewportHeight=").append(viewportHeight).append(" body.height=").append(body.height)
        message.append(" homePager.measuredHeight=").append(homePager.measuredHeight)
        message.append(" clipHeight=").append(homeViewportClipHeight ?: body.height).append(" translationY=").append(body.translationY)
        MoodLog.d(message.toString())
    }
    private fun toolSection(title: String) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(View(activity).apply { background = theme.shape(theme.accent, 2) },
            LinearLayout.LayoutParams(dp(3), dp(12)))
        addView(theme.label(title, 12f, theme.muted, bold = true).apply {
            includeFontPadding = false
            setLineSpacing(0f, 1f)
        }, LinearLayout.LayoutParams(-1, -2).apply { marginStart = dp(6) })
    }

    init {
        resultActions.addView(reasonToggle, LinearLayout.LayoutParams(0, -2, 1f))
        resultActions.addView(shorter, LinearLayout.LayoutParams(0, -2, 1f))
        results.addView(resultActions); results.addView(reason)
        val toolGap = dp(ReplyDrawerSizing.TOOL_GAP_DP)
        fun addSection(group: ReplyMorePageCatalog.Group, content: () -> Unit) {
            if (ReplyMorePageCatalog.visible(momentsOnly).none { it.group == group }) return
            moreResults.addView(toolSection(group.title), spacedRow(if (moreResults.childCount == 0) toolGap else dp(8)))
            content()
        }
        fun add(view: View, margin: Int = toolGap) { moreResults.addView(view, spacedRow(margin)) }

        addSection(ReplyMorePageCatalog.Group.FIND_CHAT) {
            add(toolRow(conversationSearch, memoryTimeline))
        }
        addSection(ReplyMorePageCatalog.Group.CHAT_ANALYSIS) {
            add(analysisImageSwitch, dp(2))
            add(analysisEmojiSwitch, dp(2))
            if (!momentsOnly) {
                add(analysisContextSwitch, dp(2))
                add(toolRow(analysisContextBefore, analysisContextAfter))
            }
            add(toolRow(analysisEffortButton))
            if (!momentsOnly) add(chatLocationSwitch, dp(2))
        }
        addSection(ReplyMorePageCatalog.Group.CHAT_ANTI_RECALL) {
            add(chatAntiRecallSwitch, dp(2))
            add(chatAntiRecallOutgoingSwitch, dp(2))
            add(toolRow(chatAntiRecallBadgeButton))
        }
        addSection(ReplyMorePageCatalog.Group.REPLY_SETTINGS) {
            if (!momentsOnly) {
                add(toolRow(knowledgePicker, variantButton))
                add(toolRow(moreReplyEffortButton))
            } else {
                add(toolRow(moreMomentsLengthPicker))
                add(HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false; clipToPadding = false
                    addView(moreMomentsToneRow, ViewGroup.LayoutParams(-2, -2))
                    contentDescription = "朋友圈评论语气预设，可横向滚动"
                })
            }
        }
        addSection(ReplyMorePageCatalog.Group.ORGANIZE) {
            add(toolRow(memoryEffortButton))
        }
        addSection(ReplyMorePageCatalog.Group.PHRASES) {
            add(phraseActions)
            add(toolRow(groupRolesEntry))
        }
        addSection(ReplyMorePageCatalog.Group.LEARNING) {
            add(conversationLearningSwitch, dp(2))
            add(theme.label("口吻用途", 11f, theme.muted), dp(2))
            add(moreStyleUsage)
            add(theme.label("档案用途", 11f, theme.muted), dp(4))
            add(moreProfileUsage)
        }
        addSection(ReplyMorePageCatalog.Group.MOMENTS) {
            add(momentsAntiDeleteSwitch, dp(2))
            add(momentsShowCachedSwitch, dp(2))
            add(momentsLocationSwitch, dp(2))
            if (momentsOnly) add(moreMomentsDensityButton)
        }
        addSection(ReplyMorePageCatalog.Group.WEATHER) {
            add(toolRow(moreWeatherRefreshButton))
        }
        addSection(ReplyMorePageCatalog.Group.ANALYSIS_CACHE) {
            add(theme.label("分析结果缓存在本机言外私有目录；同一消息+同一模型设置不会重复调用模型。失败结果只保留 5 分钟。清空不影响聊天记忆、口吻、档案或话术库。", 12f, theme.muted))
            add(cacheStats, dp(2))
            add(toolRow(cacheCapacityButton))
            add(toolRow(historyCapacityButton))
            add(theme.label("保留聊天与朋友圈分析历史；每对象最多 20 次，按总大小/条数/对象数自动淘汰最旧。更改后的上限在下次保存历史时生效。容量支持 GB，可小数，无上限。", 12f, theme.muted))
            add(toolRow(cacheClearOlderButton, cacheKeepNewestButton))
            if (momentsOnly) add(toolRow(cacheClearNewestButton))
            else add(toolRow(cacheClearNewestButton, clearConversationAnalysisCacheButton))
            add(toolRow(clearAnalysisCacheButton))
        }
        addSection(ReplyMorePageCatalog.Group.LOCAL_TOOLS) {
            add(toolRow(resetMoreButton))
            add(toolRow(copyDiagnosticsButton, exportDiagnosticsButton))
            if (!momentsOnly) add(dataToolsEntry)
        }
        scroll.addView(results)

        mainPageContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        mainPageContainer.addView(progress, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        // Measure natural content first; weight shrinks only the scroll region on overflow.
        mainPageContainer.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))
        mainPageContainer.addView(line(), LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)))
        homePager.addPage(mainPageContainer)
        home.addView(homePager, LinearLayout.LayoutParams(-1, -2))
        homePager.showPage(ReplyHomePage.MAIN, smooth = false)
    }
    val copy = action("复制这条", primary = true)
    val send = action("一键发送", primary = true).apply {
        visibility = if (momentsOnly) View.GONE else View.VISIBLE
    }
    val footerActions = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(16), 0, 0)
    }.also {
        it.addView(copy, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        it.addView(send, LinearLayout.LayoutParams(0, -2, 1f))
    }
    val footerHint = theme.label(if (momentsOnly) "朋友圈评论请复制后发送" else "已选中的那条可一键发送，或复制后自行粘贴发送", 12f, theme.muted).apply {
        gravity = Gravity.CENTER; setPadding(0, gap, 0, dp(4))
    }
    init {
        mainPageContainer.addView(footerActions, LinearLayout.LayoutParams(-1, -2))
        mainPageContainer.addView(footerHint, LinearLayout.LayoutParams(-1, -2))
        // Both home and More controls must exist before the Moments-only labels are synchronized.
        updateMomentsOptions()
    }
    fun renderParts(onSelect: (Int) -> Unit) {
        parts.removeAllViews()
        val result = composition.result
        resultHeader.visibility = if (result == null) View.GONE else View.VISIBLE
        val batch = result?.topics
        topicTitle.text = batch?.current?.title.orEmpty()
        topicTitle.visibility = if (batch == null) View.GONE else View.VISIBLE
        val kind = if (batch == null) "${result?.suggestion?.parts?.size ?: 0} 条建议" else "话题 ${batch.shownCount} / ${batch.items.size}"
        replyTitle.text = result?.let {
            if (momentsOnly) "朋友圈评论 · $kind${if (!composition.canUse) "（上次结果）" else ""}"
            else "${it.relationship.displayLabel(it.customRelationship)} · $kind${if (!composition.canUse) "（上次结果）" else ""} · 查看依据"
        }.orEmpty()
        momentsDensityButton.visibility = if (momentsOnly && result != null) View.VISIBLE else View.GONE
        momentsDensityButton.text = momentsDensity.label
        momentsDensityButton.contentDescription = "候选显示密度：${momentsDensity.label}，点击切换舒适或紧凑"
        result?.suggestion?.parts?.forEachIndexed { index, text ->
            val selected = composition.selectedPart == index
            val row = LinearLayout(activity).apply {
                val density = if (momentsOnly) momentsDensity else MomentsCandidateDensity.COMFORTABLE
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(density.paddingVerticalDp), dp(12), dp(density.paddingVerticalDp))
                minimumHeight = dp(48)
                background = theme.shape(if (selected) PanelColor.alpha(theme.soft, 0.14f) else Color.TRANSPARENT, 12,
                    if (selected) PanelColor.alpha(theme.accent, 0.36f) else Color.TRANSPARENT)
                addView(theme.label("${index + 1} / ${result.suggestion.parts.size}${if (selected) " · 已选" else " · 点选"}",
                    if (momentsOnly && density == MomentsCandidateDensity.COMPACT) 10.5f else 12f, theme.muted))
                addView(theme.label(text, if (momentsOnly) density.textSizeSp else 14f).apply {
                    setPadding(0, dp(3), 0, 0)
                    setLineSpacing(dp(density.lineSpacingDp).toFloat(), 1f)
                })
                isClickable = true; isFocusable = true
                contentDescription = "第 ${index + 1} 条，共 ${result.suggestion.parts.size} 条${if (selected) "，已选" else ""}，$text"
                setOnClickListener { onSelect(index) }
            }
            parts.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                if (index > 0) topMargin = dp(if (momentsOnly) momentsDensity.rowGapDp else 7)
            })
        }
        val coach = result?.suggestion?.coaching?.getOrNull(result.selectedPart)
        reason.text = buildList {
            result?.suggestion?.reason?.takeIf(String::isNotBlank)?.let(::add)
            coach?.let { add(it.display()) }
        }.joinToString("\n\n")
        reasonToggle.visibility = if (reason.text.isBlank()) View.GONE else View.VISIBLE
        if (reason.text.isBlank()) reason.visibility = View.GONE
        reasonToggle.text = reasonLabel()
        phraseLibraryButton.isEnabled = true
        savePhraseButton.isEnabled = result != null && composition.canUse
        phraseActions.visibility = if (momentsOnly) View.GONE else View.VISIBLE
    }

    fun onSend(click: () -> Unit) { send.setOnClickListener { attempt(click) } }

    fun setSendState(enabled: Boolean, sending: Boolean) {
        send.visibility = if (momentsOnly) View.GONE else View.VISIBLE
        send.isEnabled = enabled
        send.text = if (sending) "发送中…" else "一键发送"
    }

    companion object {
        private val activeDrawers = Collections.newSetFromMap(WeakHashMap<ReplyDrawerView, Boolean>())

        fun refreshOpenPanels() {
            synchronized(activeDrawers) { activeDrawers.toList() }.forEach(ReplyDrawerView::applyPanelStyle)
        }
    }

}
