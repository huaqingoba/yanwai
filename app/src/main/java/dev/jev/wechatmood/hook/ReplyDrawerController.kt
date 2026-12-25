package dev.jev.wechatmood.hook

import dev.jev.wechatmood.voice.VoicePreparation
import dev.jev.wechatmood.voice.VoiceState

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.core.KnowledgeModeProvider
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisCacheLimits
import dev.jev.wechatmood.core.AnalysisHistoryLimits
import dev.jev.wechatmood.core.RetentionPickerOptions
import dev.jev.wechatmood.core.RetentionSizes
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.ReplyIdentityBridge
import dev.jev.wechatmood.core.ReplyLimitBridge
import dev.jev.wechatmood.core.ReplyContextScope
import dev.jev.wechatmood.core.ReplyContextSwitches
import dev.jev.wechatmood.core.AnalysisSettings
import dev.jev.wechatmood.core.WeatherRefresh
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.VisibleChatCapture
import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.search.*
import dev.jev.wechatmood.ui.messageCountDialog
import dev.jev.wechatmood.ui.AnalysisContextSelectionUi
import dev.jev.wechatmood.ui.GroupRolesView
import dev.jev.wechatmood.datatools.WeChatWriteActions
import dev.jev.wechatmood.datatools.canSendReply
import dev.jev.wechatmood.report.ReportRange
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.collect
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.PriceFormatter
import dev.jev.wechatmood.usage.PricingStorage
import dev.jev.wechatmood.usage.ReplyUsageEstimator
import java.util.Locale

/** One mounted drawer owns its request state; the Activity supplies only host boundaries. */
internal class ReplyDrawerController(private val activity: Activity, private val scope: CoroutineScope,
    private val live: ReplyContext, private val owner: ReplyIdentityOwner, identity: ReplyIdentitySetting,
    preferredLimit: Int, contactBackground: ContactBackground, focusMessageId: Long?,
    preferredFocusRange: ReplyFocusRange,
    val externalContext: Boolean,
    val momentsOnly: Boolean = false,
    private val current: () -> ReplyDrawerController?, private val editor: () -> EditText?,
    private val openSettings: () -> Unit, private val configure: () -> Unit,
    private val showEvidence: (ReplyContext) -> Unit, private val reportNavigation: ReplyDrawerReportsFactory,
    private val clearDraftWatcher: () -> Unit,
    private val watchDraft: (() -> Unit) -> Unit, private val onInvalidated: () -> Unit,
    private val onDismiss: (ReplyDrawerController) -> Unit) {
    private val session = ReplySession()
    private val history = ReplyHistory.process
    private var job: Job? = null
    private var historyJob: Job? = null
    private var searchJob: Job? = null
    private var searchAnswerJob: Job? = null
    private var groupRolesJob: Job? = null
    private var searchReader: ConversationSearchReader? = null
    private var searchRequest: SearchRequest? = null
    private var snapshot: ReplyContext? = null
    var savingRole = false
        private set
    val isShowing get() = window.isShowing
    val generating get() = job?.isActive == true || historyJob?.isActive == true ||
        searchJob?.isActive == true || searchAnswerJob?.isActive == true
    private val selectedTalker = owner.talker
    /** Latest archive snapshot read for this drawer; batches are rechecked before reuse. */
    private var profileFingerprint = ""
    private var topicStyleFingerprint = ""
    private val generation = ModulePrefs.analysisSettings()?.generation
    var rolesRevision = ModulePrefs.analysisSettings()?.rolesRevision
        private set
    private val remembered = if (momentsOnly) null else history.recall(selectedTalker, focusMessageId, owner.historyScope)
        ?.takeIf { it.focusMessageId == focusMessageId &&
            (focusMessageId == null || it.context.focusAnchor == live.focusAnchor) }
    private val group = selectedTalker.endsWith("@chatroom")
    private val composition = ReplyComposition(remembered, if (group) ReplyIdentitySetting(
        remembered?.relationship ?: ReplyRelationship.UNSPECIFIED, remembered?.customRelationship.orEmpty()) else identity,
        preferredLimit, contactBackground, preferredFocusRange)
    private var selectedIdentity = identity
    private val targetImage = live.targetImage ?: remembered?.context?.targetImage
    private val focusId = focusMessageId
    private val focusWindow get() = focusId?.let { ReplyFocusWindow(it, composition.focusRange) }
    private val expectedMessages = focusWindow?.requestedMessages ?: preferredLimit
    private val reference = ReplyHistorySelection(selectedTalker, remembered?.context?.takeIf {
        it.requestedMessages == expectedMessages && it.focusWindow == focusWindow
    }
        ?.copy(targetImage = targetImage))
    // Reopening saved content must not depend on scrolling to the latest message or text input mode.
    private val captured = remembered?.context ?: live
    private val style = AppDialog(activity)
    private var pageBack: () -> Boolean = { false }
    private val windowContext = if (Build.VERSION.SDK_INT >= 31) ContextThemeWrapper(activity,
        if (style.theme.dark) android.R.style.Theme_Material_Panel else android.R.style.Theme_Material_Light_Panel)
        else activity
    private val window = object : Dialog(windowContext, style.platformTheme) {
        @Deprecated("Handled by the drawer's page navigation")
        override fun onBackPressed() { if (!pageBack()) super.onBackPressed() }
    }.apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val tasks = ReplyDrawerTasks(scope)
    private val drawerScope = tasks.scope
    private val effortControl = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings, ModulePrefs::saveThinkingEffort)
    private val moreEffortControl = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings, ModulePrefs::saveThinkingEffort)
    private val analysisEffortControl = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings,
        { ModulePrefs.saveEffort(ModulePrefs.EffortScope.ANALYSIS, it) },
        effortOf = { it?.intent?.llm?.effort ?: ThinkingEffort.MINIMAL }, labelPrefix = "分析思考")
    private val memoryEffortControl = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings,
        { ModulePrefs.saveEffort(ModulePrefs.EffortScope.MEMORY, it) },
        effortOf = { it?.memoryEffort ?: ThinkingEffort.MINIMAL }, labelPrefix = "整理思考")
    private val instructionDraft = ReplyInstructionDraft(owner.account, selectedTalker,
        read = { prefs.getString(it, null) }, write = { key, value ->
            val edit = prefs.edit()
            if (value == null) edit.remove(key) else edit.putString(key, value)
            edit.commit()
        })
    private var fullscreenWindow: ReplyReportFullscreenWindow? = null
    private val drawer = ReplyDrawerView(activity, style, composition, instructionDraft, effortControl.label,
        analysisEffortControl.label, memoryEffortControl.label, variantsLabel(),
        drawerScope, ::ownsDrawer, openSettings, showEvidence,
        ::fitPageWindow, ::setReportFullscreen, momentsOnly,
        live.momentsVisibleComments, live.targetImages, live.momentsImageCount)
    private val usageEstimateLabel = drawer.theme.label("", 12f, drawer.theme.muted).apply {
        val padding = (6 * activity.resources.displayMetrics.density).toInt()
        setPadding(0, padding, 0, padding)
        isSaveEnabled = false
    }
    private var estimatePriceModel: String? = null
    private var estimatePrice: ModelPrice? = null
    private val searchView = ConversationSearchView(activity, drawer.theme, group, ::searchMessages,
        ::confirmSearchAnswer, ::showSearchOriginal, ::jumpToSearchHit)
    private val groupRolesView = GroupRolesView(activity, drawer.theme)
    private val dataToolsViewLazy = lazy { WeChatDataToolsView(activity, owner.account) }
    private val dataToolsView by dataToolsViewLazy
    private val writeActions = WeChatWriteActions.inWeChat(owner.account)
    private var sendingReply = false
    private var limitDialog: AlertDialog? = null
    private var roleExpanded = composition.relationship == ReplyRelationship.OTHER && composition.customRelationship.isBlank()
    private var instructionExpanded = false
    private val reports = reportNavigation(drawerScope, ::ownsDrawer,
        { window.isShowing && ownsDrawer() }, drawer::showPage)
    private val learning = ReplyDrawerLearningController(activity, owner, scope, drawerScope, drawer, { window.isShowing }, ::ownsDrawer, ::verifyAccount)
    private var contentFitPosted = false
    private var lastFitDiagnostic: String? = null
    private var lastAppliedFit: ReplyDrawerAppliedFit? = null
    private var heightAnimator: ValueAnimator? = null
    private var heightAnimationFit: ReplyDrawerAppliedFit? = null
    private var heightAnimationDeadline = 0L
    private val fitRequests = ReplyDrawerFitQueue()
    private var pendingFitInsets: WindowInsetsCompat? = null
    private var lastContentResult = composition.result
    private var contentFitReason = ReplyDrawerHeightReason.CONTENT
    private var lastImeVisible: Boolean? = null
    private val openingFit = ReplyDrawerOpeningFit()
    private val openingFitPending get() = openingFit.pending
    private data class WindowFitResult(val surfaceHeight: Int, val windowHeight: Int)
    private data class PendingOpenFitDiagnostic(val attrsBefore: Int, val fit: WindowFitResult)
    private var pendingOpenFitDiagnostic: PendingOpenFitDiagnostic? = null
    private var preparingPageFit = false
    private var homeTransitionPreparation: androidx.core.view.OneShotPreDrawListener? = null
    private var openingPreDraw: androidx.core.view.OneShotPreDrawListener? = null
    private var homeTransitionFit: ReplyDrawerAppliedFit? = null
    private var homeWindowTransition: ReplyHomeWindowHeightTransition? = null
    private var homeHeightDiagnosticLogged = false
    private var homeTransitionSettling = false
    private var suppressHomeEnvelopeLog = false
    private val finishOpeningFit: Runnable = object : Runnable {
        override fun run() {
            if (!window.isShowing || !openingFitPending) return
            val now = SystemClock.uptimeMillis()
            if (!openingFit.finishIfStable(now, reference.loading, fitRequests.pending != null || contentFitPosted) &&
                !reference.loading) {
                drawer.body.postDelayed(this, maxOf(16L, openingFit.remainingDelay(now)))
            }
        }
    }
    private val fitAfterContentLayout = Runnable {
        contentFitPosted = false
        if (window.isShowing && !drawer.homePager.isViewportInteractionActive) {
            val request = fitRequests.take()
            if (request != null) {
                val insets = pendingFitInsets ?: ViewCompat.getRootWindowInsets(drawer.body)
                pendingFitInsets = null
                val fromPager = homeTransitionSettling
                if (fromPager) {
                    suppressHomeEnvelopeLog = true
                    homeTransitionSettling = false
                    homeTransitionFit = null
                    homeWindowTransition = null
                    drawer.releaseHomeViewportReservation()
                }
                logOpenFitAfterInsets(fitWindow(insets, reason = request.reason,
                    allowAnimation = request.animate))
                suppressHomeEnvelopeLog = false
                scheduleOpeningFitCheck()
            }
        }
    }
    private val reportHeading = with(drawer) { ReplyReportHeading(activity, theme,
        onStyle = { learning.open(LearningTrack.STYLE) }, onProfile = { learning.open(LearningTrack.PROFILE) },
        onReport = { reports.handle(ReplyDrawerReportEvent.REPORT) },
        onHistory = { reports.handle(ReplyDrawerReportEvent.HISTORY) }, onMore = { showPage(ReplyPage.MORE) },
        onClose = window::dismiss,
        onOpenApp = openSettings) }
    private var knowledgeMode: ReplyKnowledgeMode? = null
    private var candidates = with(drawer) { registerCandidates(remembered) }
    private var busy = false
    private var failed = false
    private var findingTopics = false
    private var applyingRole = false
    private var identitySaving = false
    private var instructionAction: String? = null
    private var saveRevision = 0L
    private var instructionClearDialog: AlertDialog? = null
    private var roleMenuLoading = false
    private var limitSaveRevision = 0L
    private var syncingAnalysisSettings = false
    private var syncingMoreSettings = false
    private val analysisSettingsMutex = Mutex()
    private var cacheOperationBusy = false
    private var cacheDialog: AlertDialog? = null
    private var cacheLimits = AnalysisCacheLimits.DEFAULT
    private var historyLimits = ModulePrefs.analysisHistoryLimits
    private val hostLayoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (window.isShowing && (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom)) {
            if (!drawer.homePager.isViewportInteractionActive && !drawer.isWindowHeightAnimating &&
                !drawer.isHomeWindowHeightAnimating) drawer.homePager.cancelPageTransition()
            requestWindowFit()
        }
    }
    private val bodyLayoutListener = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
        if (window.isShowing && bottom - top != oldBottom - oldTop && !drawer.isWindowHeightAnimating &&
            !drawer.isHomeWindowHeightAnimating && !drawer.homePager.isViewportInteractionActive &&
            homeTransitionFit == null && !preparingPageFit &&
            fitRequests.pending == null) {
            val attrs = window.window?.attributes
            if (attrs != null && attrs.width == lastAppliedFit?.windowWidth && attrs.height == lastAppliedFit?.windowHeight) {
                return@OnLayoutChangeListener
            }
            requestWindowFit(reason = ReplyDrawerHeightReason.CONTENT)
        }
    }

    init {
        if (!momentsOnly) {
            val position = drawer.results.indexOfChild(drawer.state)
            if (position >= 0) drawer.results.addView(usageEstimateLabel, position,
                LinearLayout.LayoutParams(-1, -2))
            refreshUsageEstimate()
        }
        drawer.homePager.onTransitionSettled = {
            homeTransitionSettling = true
            // An unchanged endpoint is a no-op. Asynchronous content gets a fresh smooth fit,
            // never an unconditional non-animated snap after the horizontal animation.
            requestWindowFit(reason = ReplyDrawerHeightReason.PAGE)
        }
        drawer.homePager.onTransitionFrame = ::applyHomeTransitionFrame
        drawer.homePager.onTransitionPreparing = ::prepareHomeTransition
        drawer.homePager.onTransitionPreparationCancelled = ::cancelHomeTransitionPreparation
        drawer.homePager.onTransitionCancelled = ::cancelHomeTransition
        drawer.onUserInteraction = {
            openingFit.end()
            drawer.body.removeCallbacks(finishOpeningFit)
        }
        drawer.onSend { sendSelectedReply() }
        drawer.onContentHeightChanged = {
            val imeVisible = ViewCompat.getRootWindowInsets(drawer.body)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            if (ownsDrawer() && ReplyDrawerContentFit.shouldRequest(drawer.pageHost.navigation.current,
                    imeVisible, drawer.reportFullscreen.isFullscreen)) {
                requestWindowFit(reason = ReplyDrawerHeightReason.CONTENT,
                    delayMillis = ReplyDrawerContentFit.RECHECK_DELAY_MS)
            }
        }
    }

    private fun requestWindowFit(insets: WindowInsetsCompat? = null,
        reason: ReplyDrawerHeightReason = ReplyDrawerHeightReason.OTHER, animate: Boolean = true,
        delayMillis: Long = 0L) {
        if (!window.isShowing) return
        fitRequests.request(reason, animate)
        if (insets != null) pendingFitInsets = insets
        if (!contentFitPosted) {
            contentFitPosted = true
            if (delayMillis > 0L) drawer.body.postDelayed(fitAfterContentLayout, delayMillis)
            else drawer.body.postOnAnimation(fitAfterContentLayout)
        }
    }

    private fun clearQueuedWindowFits() {
        drawer.body.removeCallbacks(fitAfterContentLayout)
        contentFitPosted = false
        fitRequests.clear()
        pendingFitInsets = null
    }

    private fun scheduleOpeningFitCheck() {
        drawer.body.removeCallbacks(finishOpeningFit)
        if (window.isShowing && openingFitPending) {
            drawer.body.postDelayed(finishOpeningFit, maxOf(16L, openingFit.remainingDelay(SystemClock.uptimeMillis())))
        }
    }

    private fun prepareHomeTransition(fromPage: ReplyHomePage, toPage: ReplyHomePage, fromHeight: Int,
        reservedHeight: Int, ready: () -> Unit) {
        clearQueuedWindowFits()
        cancelHomeTransitionPreparation()
        cancelWindowHeightAnimation()
        drawer.prepareHomeViewportTransition(fromHeight, reservedHeight)
        fitWindow(homeTransitionPages = fromPage to toPage, reason = ReplyDrawerHeightReason.PAGE)
        val body = drawer.body
        homeTransitionPreparation = androidx.core.view.OneShotPreDrawListener.add(body) {
            homeTransitionPreparation = null
            if (window.isShowing && drawer.homePager.isTransitionActive) ready()
        }
    }

    private fun cancelHomeTransitionPreparation() {
        homeTransitionPreparation?.removeListener()
        homeTransitionPreparation = null
    }

    private fun cancelHomeTransition() {
        cancelHomeTransitionPreparation()
        val fit = homeTransitionFit ?: lastAppliedFit
        val currentHeight = drawer.currentHomeWindowFrameHeight?.takeIf { it > 0 }
            ?: ReplyDrawerHeightTransition.fromHeight(window.window?.attributes?.height ?: 0,
                lastAppliedFit?.windowHeight?.takeIf { it > 0 } ?: drawer.body.height)
        homeWindowTransition = null
        homeTransitionFit = null
        drawer.applyHomeWindowHeightFrame(currentHeight)
        lastAppliedFit = fit?.let { ReplyDrawerHeightTransition.alignedFit(it, currentHeight, currentHeight) }
        // Preserve the real frame while a finger is down. A new transition replaces this queued
        // fit; otherwise its destination is fitted smoothly after the gesture, from this height.
        homeTransitionSettling = true
        requestWindowFit(reason = ReplyDrawerHeightReason.PAGE)
    }

    private fun applyHomeTransitionFrame(fraction: Float) {
        val transition = homeWindowTransition ?: return
        val target = homeTransitionFit ?: return
        if (!homeHeightDiagnosticLogged && transition.needsAnimation) {
            homeHeightDiagnosticLogged = true
            MoodLog.i("REPLY_DRAWER_HEIGHT from=${transition.from} to=${transition.target} animated=true reason=page fromPager=true")
        }
        val frameWindowHeight = transition.heightAt(fraction)
        drawer.applyHomeWindowHeightFrame(frameWindowHeight)
        lastAppliedFit = ReplyDrawerHeightTransition.alignedFit(target, frameWindowHeight, frameWindowHeight)
    }
    private fun refreshUsageEstimate() {
        if (momentsOnly) return
        runCatching {
            val settings = runCatching { ModulePrefs.replySettings() }.getOrNull()
            val model = ModelPrice.normalizeKey(settings?.model.orEmpty())
            if (model != estimatePriceModel) {
                estimatePriceModel = model
                estimatePrice = model.takeIf(String::isNotBlank)?.let { key ->
                    runCatching { PricingStorage(activity).prices()[key] }.getOrNull()
                }
            }
            val context = reference.context
            val promptTokens = ReplyUsageEstimator.promptTokens(context?.messages?.map { it.text },
                editor()?.text?.toString().orEmpty(), context?.let {
                    maxOf(it.targetImages.size, if (it.targetImage == null) 0 else 1)
                } ?: 0)
            val estimate = ReplyUsageEstimator.estimate(promptTokens, settings?.variants ?: variantCount(),
                estimatePrice, System.currentTimeMillis(), java.time.ZoneId.systemDefault())
            val tokenText = if (estimate.totalTokensLow == estimate.totalTokensHigh) {
                "${String.format(java.util.Locale.US, "%,d", estimate.totalTokensLow)} tokens"
            } else {
                "${String.format(java.util.Locale.US, "%,d", estimate.totalTokensLow)}–" +
                    "${String.format(java.util.Locale.US, "%,d", estimate.totalTokensHigh)} tokens"
            }
            val costText = if (estimate.currency == null || estimate.costLow == null || estimate.costHigh == null) "" else {
                val low = PriceFormatter.format(estimate.currency, estimate.costLow)
                val high = PriceFormatter.format(estimate.currency, estimate.costHigh)
                " · ≈ " + if (low == high) low else "$low–$high"
            }
            usageEstimateLabel.text = "本次约 $tokenText$costText"
            usageEstimateLabel.visibility = View.VISIBLE
        }.onFailure {
            usageEstimateLabel.text = "本次约 ${ReplyUsageEstimator.DEFAULT_PROMPT_TOKENS} tokens"
            usageEstimateLabel.visibility = View.VISIBLE
        }
    }
    private fun ownerTalker() = if (externalContext) owner.talker else MessageSniffer.currentReplyTalker()
    private fun ownsDrawer() = tasks.active { current() === this@ReplyDrawerController } && generation == ModulePrefs.analysisSettings()?.generation &&
        rolesRevision == ModulePrefs.analysisSettings()?.rolesRevision &&
        owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), ownerTalker())
    private suspend fun verifyAccount(): Boolean {
        if (!ownsDrawer()) return false
        if (externalContext) {
            val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.latestKnownAccount() }
            return ownsDrawer() && owner.acceptsAccount(account)
        }
        val currentPage = runCatching { MessageSniffer.replyContext(requireBottom = false) }.getOrNull() ?: return false
        val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(currentPage) }
        return ownsDrawer() && owner.acceptsAccount(account)
    }
    private fun ownerAccountNow(): String? = if (externalContext) ReplyDatabaseHistory.latestKnownAccount()
        else ReplyDatabaseHistory.replyAccount(live)
    private fun setReportFullscreen(fullscreen: Boolean) {
        val panelWindow = window.window ?: return
        val policy = fullscreenWindow ?: ReplyReportFullscreenWindow(panelWindow,
            normalDecorFitsSystemWindows = false).also { fullscreenWindow = it }
        drawer.setReportFullscreenContent(fullscreen)
        if (fullscreen) {
            policy.enter(dark = drawer.reportUsesDarkBackground)
            policy.bindBack { drawer.reportFullscreen.onBackPressed() }
        } else policy.restore()
        drawer.applyPanelStyle()
        if (!preparingPageFit) requestWindowFit(reason = ReplyDrawerHeightReason.OTHER)
        ViewCompat.requestApplyInsets(drawer.body)
    }
    private fun fitInsets(source: WindowInsetsCompat?, types: Int, ignoreVisibility: Boolean = false): ReplyDrawerFitInsets {
        val value = if (ignoreVisibility) source?.getInsetsIgnoringVisibility(types) else source?.getInsets(types)
        return ReplyDrawerFitInsets(value?.left ?: 0, value?.top ?: 0, value?.right ?: 0, value?.bottom ?: 0)
    }

    private fun cancelWindowHeightAnimation() {
        val animator = heightAnimator ?: return
        val fit = heightAnimationFit ?: lastAppliedFit
        heightAnimator = null
        heightAnimationFit = null
        heightAnimationDeadline = 0L
        animator.removeAllUpdateListeners()
        animator.removeAllListeners()
        animator.cancel()
        drawer.isWindowHeightAnimating = false
        val panelWindow = window.window
        val currentHeight = ReplyDrawerHeightTransition.fromHeight(panelWindow?.attributes?.height ?: 0,
            lastAppliedFit?.windowHeight?.takeIf { it > 0 } ?: drawer.body.height)
        if (panelWindow != null && ReplyDrawerFitPolicy.shouldSetLayout(panelWindow.attributes.width,
                panelWindow.attributes.height, ViewGroup.LayoutParams.MATCH_PARENT, currentHeight)) {
            panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, currentHeight)
        }
        drawer.setWindowHeightLimit(currentHeight)
        lastAppliedFit = fit?.let { ReplyDrawerHeightTransition.alignedFit(it, currentHeight, currentHeight) }
    }

    private fun animateWindowHeight(panelWindow: Window, fromAttributeHeight: Int, fromHeight: Int,
        target: ReplyDrawerAppliedFit, reason: ReplyDrawerHeightReason,
        durationMillis: Long = ReplyDrawerHeightTransition.DURATION_MS) {
        val from = fromHeight.coerceAtLeast(1)
        val to = target.windowHeight
        if (fromAttributeHeight != from) panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, from)
        drawer.isWindowHeightAnimating = true
        drawer.setWindowHeightLimit(from)
        heightAnimationFit = target
        lastAppliedFit = ReplyDrawerHeightTransition.alignedFit(target, from, from)
        heightAnimationDeadline = SystemClock.uptimeMillis() + durationMillis
        val animator = ValueAnimator.ofInt(from, to).apply {
            duration = durationMillis
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val frameHeight = it.animatedValue as Int
                drawer.setWindowHeightLimit(frameHeight)
                if (panelWindow.attributes.height != frameHeight) {
                    panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, frameHeight)
                }
                lastAppliedFit = ReplyDrawerHeightTransition.alignedFit(heightAnimationFit ?: target, frameHeight, frameHeight)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (heightAnimator !== animation) return
                    heightAnimator = null
                    val applied = heightAnimationFit ?: target
                    heightAnimationFit = null
                    heightAnimationDeadline = 0L
                    drawer.isWindowHeightAnimating = false
                    drawer.setWindowHeightLimit(applied.surfaceHeight)
                    lastAppliedFit = applied
                    drawer.body.requestLayout()
                    if (fitRequests.pending != null) requestWindowFit()
                }
            })
        }
        heightAnimator = animator
        MoodLog.i("REPLY_DRAWER_HEIGHT from=${ReplyDrawerHeightTransition.diagnosticHeight(fromAttributeHeight, from)} " +
            "to=${ReplyDrawerHeightTransition.diagnosticHeight(to, target.surfaceHeight)} animated=true reason=${reason.diagnostic}")
        animator.start()
    }

    private fun fitWindow(insets: WindowInsetsCompat? = ViewCompat.getRootWindowInsets(drawer.body),
        homeTransitionPages: Pair<ReplyHomePage, ReplyHomePage>? = null,
        reason: ReplyDrawerHeightReason = if (window.isShowing) ReplyDrawerHeightReason.OTHER else ReplyDrawerHeightReason.OPEN,
        allowAnimation: Boolean = true): WindowFitResult? {
        if (preparingPageFit) return null
        if (drawer.homePager.isViewportInteractionActive && homeTransitionPages == null) {
            requestWindowFit(insets, reason, allowAnimation)
            return null
        }
        val panelWindow = window.window ?: return null
        val host = activity.window.decorView
        val hostRootInsets = ViewCompat.getRootWindowInsets(host)
        val metrics = if (Build.VERSION.SDK_INT >= 30) activity.windowManager.currentWindowMetrics else null
        val hostInsets = metrics?.let { WindowInsetsCompat.toWindowInsetsCompat(it.windowInsets) } ?: hostRootInsets
        val resolvedInsets = insets ?: hostInsets
        val page = drawer.pageHost.navigation.current
        val targetHomePage = homeTransitionPages?.second ?: drawer.homePager.navigation.current
        val mode = if (homeTransitionPages != null && page == ReplyPage.HOME) {
            ReplyDrawerSizing.homeTransitionFitMode(homeTransitionPages.second, composition.result != null,
                composition.result?.topics != null)
        } else ReplyDrawerSizing.fitMode(
            isMainHomePage = targetHomePage == ReplyHomePage.MAIN,
            hasResult = composition.result != null,
            hasTopicBatch = composition.result?.topics != null,
            page = page,
            fullscreen = drawer.reportFullscreen.isFullscreen,
        )
        val barsTypes = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        val visibleFrame = if (Build.VERSION.SDK_INT < 30) Rect().also(host::getWindowVisibleDisplayFrame) else Rect()
        val configuration = activity.resources.configuration
        val environment = ReplyDrawerFitEnvironment(
            hostWidth = host.width,
            hostHeight = host.height,
            orientation = configuration.orientation,
            screenWidthDp = configuration.screenWidthDp,
            screenHeightDp = configuration.screenHeightDp,
            densityDpi = configuration.densityDpi,
            visibleFrameTop = if (Build.VERSION.SDK_INT < 30) visibleFrame.top else 0,
            visibleFrameBottom = if (Build.VERSION.SDK_INT < 30) visibleFrame.bottom else 0,
            hostSystemBars = fitInsets(hostInsets, barsTypes, ignoreVisibility = true),
            hostVisibleBars = fitInsets(hostInsets, barsTypes),
            drawerSystemBars = fitInsets(resolvedInsets, barsTypes, ignoreVisibility = true),
            drawerVisibleBars = fitInsets(resolvedInsets, barsTypes),
            drawerIme = fitInsets(resolvedInsets, WindowInsetsCompat.Type.ime()),
            mandatoryGestures = fitInsets(resolvedInsets, WindowInsetsCompat.Type.mandatorySystemGestures()),
        )
        // Window.setLayout mutates LayoutParams. Keep actual pixels for diagnostics and cancellation.
        val attributeWidth = panelWindow.attributes.width
        val attributeHeight = panelWindow.attributes.height
        val homeChromeHeight = drawer.homeWindowChromeHeight()
        // Current Activity bounds also cover rotation and split-screen; maximum display metrics do not.
        val bars = hostInsets?.getInsetsIgnoringVisibility(
            barsTypes) ?: Insets.NONE
        val measuredScreenHeight = metrics?.bounds?.height()?.takeIf { it > 0 } ?: run {
            // On Android 9/10 the visible frame excludes bars and, while editing, the IME.
            val visible = Rect().also { host.getWindowVisibleDisplayFrame(it) }
            val ime = hostInsets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
            visible.height() + bars.top + maxOf(bars.bottom, ime)
        }
        val screenHeight = measuredScreenHeight.takeIf { it > 0 }
            ?: ((configuration.screenHeightDp * activity.resources.displayMetrics.density).toInt() + bars.top + bars.bottom)
                .takeIf { it > 0 }
            ?: activity.resources.displayMetrics.heightPixels
        val expandedResults = mode.expandedResults
        val fullscreen = mode.fullscreen
        val surfaceHeight = ReplyDrawerSizing.windowHeight(page, screenHeight, bars.top, bars.bottom, fullscreen, expandedResults)
        val imeBottom = resolvedInsets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        val imeType = WindowInsetsCompat.Type.ime()
        val imeVisible = resolvedInsets?.isVisible(imeType) == true || hostRootInsets?.isVisible(imeType) == true ||
            hostInsets?.isVisible(imeType) == true
        if (reason == ReplyDrawerHeightReason.CONTENT && ReplyDrawerContentFit.isSecondary(page) && imeVisible) {
            return lastAppliedFit?.let { WindowFitResult(it.surfaceHeight, it.windowHeight) }
        }
        if (homeTransitionPages == null && reason == ReplyDrawerHeightReason.OTHER && !imeVisible &&
            ReplyDrawerFitPolicy.isNoOp(lastAppliedFit, mode, environment,
                attributeWidth, attributeHeight)) {
            val applied = lastAppliedFit ?: return null
            return WindowFitResult(applied.surfaceHeight, applied.windowHeight)
        }
        val safe = ReplyReportFullscreenInsets.resolve(resolvedInsets, bars)
        val statusTop = if (fullscreen) safe.top else 0
        val gestureBottom = if (fullscreen) resolvedInsets?.getInsets(WindowInsetsCompat.Type.navigationBars() or
            WindowInsetsCompat.Type.mandatorySystemGestures())?.bottom ?: 0 else 0
        if (fullscreen) drawer.setSafeInsets(safe.left, safe.right, safe.bottom, statusTop)
        else drawer.setSafeInsets(bars.left, bars.right, maxOf(bars.bottom, imeBottom, gestureBottom), statusTop)

        // Compact content is measured against the full stable surface, then fixed before any
        // system WRAP_CONTENT resize can expose the new rows without an animated window frame.
        val detailFullscreen = mode.detail || lastAppliedFit?.mode?.detail == true
        if (heightAnimator != null && (imeVisible || reason == ReplyDrawerHeightReason.IME || detailFullscreen)) {
            cancelWindowHeightAnimation()
        }
        drawer.setExpandedResults(expandedResults)
        val width = host.width.takeIf { it > 0 } ?: metrics?.bounds?.width()?.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.widthPixels
        val windowHeight = when (ReplyDrawerFitPolicy.windowHeightMode(mode)) {
            ReplyDrawerWindowHeightMode.MATCH_PARENT -> ViewGroup.LayoutParams.MATCH_PARENT
            ReplyDrawerWindowHeightMode.FIXED -> if (expandedResults || mode.detail) surfaceHeight
                else ReplyDrawerContentFit.height(page,
                    drawer.measureWindowHeight(width, surfaceHeight, targetHomePage),
                    (heightAnimationFit ?: lastAppliedFit)?.windowHeight ?: 0, surfaceHeight, reason,
                    environmentUnchanged = lastAppliedFit?.environment == environment)
        }
        val safeInsets = ReplyDrawerFitInsets(safe.left, safe.top, safe.right, safe.bottom)
        val applied = ReplyDrawerAppliedFit(mode, environment, surfaceHeight,
            ViewGroup.LayoutParams.MATCH_PARENT, windowHeight, safeInsets)
        val result = WindowFitResult(surfaceHeight, windowHeight)
        val fromHeight = ReplyDrawerHeightTransition.fromHeight(attributeHeight,
            lastAppliedFit?.windowHeight?.takeIf { it > 0 } ?: drawer.body.height)
        if (homeTransitionPages != null) {
            val plan = ReplyHomeWindowHeightTransition.fromCurrent(
                drawer.currentHomeWindowFrameHeight ?: attributeHeight,
                lastAppliedFit?.windowHeight, drawer.body.height, windowHeight)
            val animate = allowAnimation && ValueAnimator.areAnimatorsEnabled() &&
                ReplyDrawerHeightTransition.shouldAnimate(plan.from, plan.target, reason, imeVisible, detailFullscreen,
                    openingFitPending = openingFitPending)
            homeTransitionFit = applied
            this.homeTransitionSettling = false
            homeHeightDiagnosticLogged = false
            // Opening/IME/sub-four-pixel changes retain their existing snap policy. Every normal
            // home switch starts at the real current window and is driven only by pager frames.
            val transition = if (animate) plan else plan.copy(from = plan.target)
            homeWindowTransition = transition
            drawer.prepareHomeWindowTransition(transition, homeChromeHeight, surfaceHeight)
            lastAppliedFit = ReplyDrawerHeightTransition.alignedFit(applied, transition.from, transition.from)
            val windowTarget = if (animate) transition.envelopeHeight else plan.target
            if (ReplyDrawerFitPolicy.shouldSetLayout(attributeWidth, attributeHeight,
                    ViewGroup.LayoutParams.MATCH_PARENT, windowTarget)) {
                panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, windowTarget)
                if (!animate && plan.from != plan.target && !suppressHomeEnvelopeLog) {
                    MoodLog.i("REPLY_DRAWER_HEIGHT from=${plan.from} to=${plan.target} animated=false reason=${reason.diagnostic}")
                }
            }
            return result
        }
        var animationDuration = ReplyDrawerHeightTransition.DURATION_MS
        if (heightAnimator != null) {
            if (heightAnimationFit?.windowHeight == windowHeight && allowAnimation) {
                heightAnimationFit = applied
                lastAppliedFit = ReplyDrawerHeightTransition.alignedFit(applied, attributeHeight, fromHeight)
                return result
            }
            // A genuine new content target replaces the old endpoint from the actual frame,
            // within the original 180 ms deadline; it never queues a second animation at end.
            animationDuration = (heightAnimationDeadline - SystemClock.uptimeMillis())
                .coerceIn(1L, ReplyDrawerHeightTransition.DURATION_MS)
            cancelWindowHeightAnimation()
        }
        if (ReplyDrawerFitPolicy.isNoOp(lastAppliedFit, mode, environment,
                attributeWidth, attributeHeight,
                ViewGroup.LayoutParams.MATCH_PARENT, windowHeight)) return result

        val animate = allowAnimation && !suppressHomeEnvelopeLog && ValueAnimator.areAnimatorsEnabled() &&
            ReplyDrawerHeightTransition.shouldAnimate(fromHeight, windowHeight, reason, imeVisible, detailFullscreen,
                openingFitPending = openingFitPending)
        if (windowHeight != 0 && ReplyDrawerFitPolicy.shouldSetLayout(
                attributeWidth, attributeHeight,
                ViewGroup.LayoutParams.MATCH_PARENT, windowHeight)) {
            if (animate) {
                animateWindowHeight(panelWindow, attributeHeight, fromHeight, applied, reason, animationDuration)
            } else {
                panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, windowHeight)
                drawer.setWindowHeightLimit(if (windowHeight > 0) windowHeight else surfaceHeight)
                val fromLog = ReplyDrawerHeightTransition.diagnosticHeight(attributeHeight, fromHeight)
                val toLog = ReplyDrawerHeightTransition.diagnosticHeight(windowHeight, surfaceHeight)
                if (fromLog != toLog) {
                    MoodLog.i("REPLY_DRAWER_HEIGHT from=$fromLog to=$toLog animated=false reason=${reason.diagnostic}")
                }
            }
        }
        if (heightAnimator == null && windowHeight != 0) lastAppliedFit = applied
        val resultCount = composition.result?.suggestion?.parts?.size ?: 0
        val homePage = drawer.homePager.navigation.current
        val diagnosticKey = "$mode/$resultCount/$windowHeight/${safe.left},${safe.top},${safe.right},${safe.bottom}"
        if (diagnosticKey != lastFitDiagnostic) {
            lastFitDiagnostic = diagnosticKey
            MoodLog.d(
                "REPLY_DRAWER_WINDOW_FIT page=$page home=$homePage resultCount=$resultCount " +
                    "expanded=$expandedResults windowHeight=$windowHeight attrsHeight=${panelWindow.attributes.height}",
            )
        }
        return result
    }
    private fun fitPageWindow(fromPage: ReplyPage, toPage: ReplyPage, preparePage: () -> Unit) {
        if (fromPage == toPage) {
            preparePage()
            if (toPage == ReplyPage.MORE) refreshAnalysisCache()
            return
        }
        val panelWindow = window.window
        val attrsBefore = panelWindow?.attributes?.height ?: 0
        drawer.homePager.cancelPageTransition()
        if (homeTransitionSettling) {
            homeTransitionSettling = false
            homeTransitionFit = null
            homeWindowTransition = null
            drawer.releaseHomeViewportReservation()
        }
        clearQueuedWindowFits()
        preparingPageFit = true
        try {
            preparePage()
        } finally {
            preparingPageFit = false
        }
        val fit = fitWindow(reason = ReplyDrawerHeightReason.PAGE)
        val attrsAfter = panelWindow?.attributes?.height ?: 0
        MoodLog.i(
            "REPLY_DRAWER_PAGE_FIT page=$fromPage->$toPage windowHeight=${fit?.windowHeight ?: "unavailable"} " +
                "attrsBefore=$attrsBefore attrsAfter=$attrsAfter",
        )
        if (toPage == ReplyPage.MORE) refreshAnalysisCache()
    }
    private fun logOpenFitAfterInsets(fit: WindowFitResult?) {
        val pending = pendingOpenFitDiagnostic ?: return
        pendingOpenFitDiagnostic = null
        val applied = fit ?: pending.fit
        val attrsAfter = window.window?.attributes?.height ?: applied.windowHeight
        MoodLog.i(
            "REPLY_DRAWER_OPEN_FIT windowHeight=${applied.windowHeight} attrsBefore=${pending.attrsBefore} " +
                "attrsAfter=$attrsAfter surfaceHeight=${applied.surfaceHeight}",
        )
    }
    private fun variantCount() = ReplySettings.variantsOf(prefs.getInt(ReplySettings.KEY_VARIANT_COUNT, ReplySettings.DEFAULT_VARIANTS))
    private fun variantsLabel() = "回复 ${variantCount()} 条"
    private fun ReplyDrawerView.effortLabel() = effortControl.label
    private fun ReplyDrawerView.showEffort() {
        fun render(button: TextView, control: dev.jev.wechatmood.core.ThinkingEffortControl,
            enabled: Boolean = !control.saving) {
            button.text = if (control.saving) control.label else pickerLabel(control.label)
            button.isEnabled = enabled
        }
        val replySaving = effortControl.saving || moreEffortControl.saving
        render(effortButton, effortControl, !replySaving)
        render(moreReplyEffortButton, moreEffortControl, !replySaving)
        render(analysisEffortButton, analysisEffortControl)
        render(memoryEffortButton, memoryEffortControl)
    }

    private fun ReplyDrawerView.renderAnalysisSettings() {
        val settings = ModulePrefs.analysisSettings()
        syncingAnalysisSettings = true
        analysisImageSwitch.isChecked = settings?.analysisImageEnabled ?: AnalysisSettings.DEFAULT_IMAGE_ENABLED
        analysisEmojiSwitch.isChecked = settings?.analysisEmojiEnabled ?: AnalysisSettings.DEFAULT_EMOJI_ENABLED
        analysisContextSwitch.isChecked = settings?.analysisContextEnabled ?: AnalysisSettings.DEFAULT_CONTEXT_ENABLED
        chatLocationSwitch.isChecked = settings?.analysisLocationEnabled ?: AnalysisSettings.DEFAULT_LOCATION_ENABLED
        momentsLocationSwitch.isChecked = settings?.momentsLocationEnabled ?: AnalysisSettings.DEFAULT_MOMENTS_LOCATION_ENABLED
        syncingAnalysisSettings = false
        syncingMoreSettings = true
        chatAntiRecallSwitch.isChecked = ModulePrefs.chatAntiRecall
        chatAntiRecallOutgoingSwitch.isChecked = ModulePrefs.chatAntiRecallOutgoing
        chatAntiRecallBadgeButton.text = pickerLabel("撤回标记：${if (ModulePrefs.chatAntiRecallBadge == "text") "文本" else "图标"}")
        chatAntiRecallBadgeButton.contentDescription = "撤回标记：${if (ModulePrefs.chatAntiRecallBadge == "text") "文本" else "图标"}，点击更改"
        momentsAntiDeleteSwitch.isChecked = ModulePrefs.momentsAntiDelete
        momentsShowCachedSwitch.isChecked = MomentsFilterState.showCached(activity)
        conversationLearningSwitch.isChecked = ModulePrefs.conversationLearning
        syncingMoreSettings = false
        val before = (settings?.analysisContextBefore ?: AnalysisSettings.DEFAULT_CONTEXT_BEFORE)
            .coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT)
        val after = (settings?.analysisContextAfter ?: AnalysisSettings.DEFAULT_CONTEXT_AFTER)
            .coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT)
        analysisContextBefore.text = pickerLabel(AnalysisContextSelectionUi.label("往上", before))
        analysisContextAfter.text = pickerLabel(AnalysisContextSelectionUi.label("往下", after))
        analysisContextBefore.contentDescription = "分析往上读取 $before 条消息，点击更改"
        analysisContextAfter.contentDescription = "分析往下读取 $after 条消息，点击更改"
        moreWeatherRefreshButton.text = pickerLabel("天气自动刷新：每 ${ModulePrefs.weatherRefreshMinutes} 分钟")
        moreWeatherRefreshButton.contentDescription = "天气自动刷新间隔：每 ${ModulePrefs.weatherRefreshMinutes} 分钟，点击更改"
        renderHistoryCapacity(ModulePrefs.analysisHistoryLimits)
    }

    private fun ReplyDrawerView.bindAnalysisSettings() {
        renderAnalysisSettings()
        analysisImageSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingAnalysisSettings && ownsDrawer()) saveAnalysisSetting(AnalysisSettings.IMAGE_KEY, value)
        }
        analysisEmojiSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingAnalysisSettings && ownsDrawer()) saveAnalysisSetting(AnalysisSettings.EMOJI_KEY, value)
        }
        analysisContextSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingAnalysisSettings && ownsDrawer()) saveAnalysisSetting(AnalysisSettings.CONTEXT_KEY, value)
        }
        chatLocationSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingAnalysisSettings && ownsDrawer()) saveAnalysisSetting(AnalysisSettings.LOCATION_KEY, value)
        }
        momentsLocationSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingAnalysisSettings && ownsDrawer()) saveAnalysisSetting(AnalysisSettings.MOMENTS_LOCATION_KEY, value)
        }
        chatAntiRecallSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingMoreSettings && ownsDrawer()) saveChatAntiRecallSetting(ModulePrefs.KEY_CHAT_ANTI_RECALL, value)
        }
        chatAntiRecallOutgoingSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingMoreSettings && ownsDrawer()) saveChatAntiRecallSetting(ModulePrefs.KEY_CHAT_ANTI_RECALL_OUTGOING, value)
        }
        chatAntiRecallBadgeButton.setOnClickListener {
            if (!ownsDrawer()) return@setOnClickListener
            val choices = listOf("icon" to "图标", "text" to "文本")
            PopupMenu(activity, chatAntiRecallBadgeButton).apply {
                choices.forEachIndexed { index, (value, label) ->
                    menu.add(0, index, index, label).isChecked = value == ModulePrefs.chatAntiRecallBadge
                }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { item ->
                    val value = choices.getOrNull(item.itemId)?.first ?: return@setOnMenuItemClickListener false
                    if (ownsDrawer() && value != ModulePrefs.chatAntiRecallBadge)
                        saveChatAntiRecallSetting(ModulePrefs.KEY_CHAT_ANTI_RECALL_BADGE, value)
                    true
                }
                show()
            }
        }
        momentsAntiDeleteSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingMoreSettings && ownsDrawer()) saveMomentsAntiDelete(value)
        }
        momentsShowCachedSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingMoreSettings && ownsDrawer()) {
                MomentsFilterState.saveShowCached(activity, value)
            }
        }
        conversationLearningSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingMoreSettings && ownsDrawer()) saveConversationLearning(value)
        }
        moreWeatherRefreshButton.setOnClickListener {
            if (!ownsDrawer()) return@setOnClickListener
            val previous = ModulePrefs.weatherRefreshMinutes
            PopupMenu(activity, moreWeatherRefreshButton).apply {
                WeatherRefresh.OPTIONS.forEach { minutes ->
                    menu.add(0, minutes, minutes, "每 $minutes 分钟").isChecked = minutes == previous
                }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { item ->
                    saveWeatherRefresh(WeatherRefresh.normalize(item.itemId), previous)
                    true
                }
                show()
            }
        }
        analysisContextBefore.setOnClickListener {
            if (!ownsDrawer()) return@setOnClickListener
            val current = ModulePrefs.analysisSettings()?.analysisContextBefore ?: AnalysisSettings.DEFAULT_CONTEXT_BEFORE
            AnalysisContextSelectionUi.show(activity, analysisContextBefore, "往上", current) {
                if (ownsDrawer()) saveAnalysisSetting(AnalysisSettings.CONTEXT_BEFORE_KEY, it)
            }
        }
        analysisContextAfter.setOnClickListener {
            if (!ownsDrawer()) return@setOnClickListener
            val current = ModulePrefs.analysisSettings()?.analysisContextAfter ?: AnalysisSettings.DEFAULT_CONTEXT_AFTER
            AnalysisContextSelectionUi.show(activity, analysisContextAfter, "往下", current) {
                if (ownsDrawer()) saveAnalysisSetting(AnalysisSettings.CONTEXT_AFTER_KEY, it)
            }
        }
    }

    private fun saveWeatherRefresh(minutes: Int, previous: Int) {
        drawerScope.launch {
            val response = withContext(Dispatchers.IO) {
                runCatching {
                    SettingsTransport.call(activity, "weather_refresh_put", null,
                        android.os.Bundle().apply { putInt("value", minutes) })
                }.getOrNull()
            }
            if (!ownsDrawer()) return@launch
            if (response?.getBoolean("saved") == true) {
                response.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
                drawer.moreWeatherRefreshButton.text = drawer.pickerLabel("天气自动刷新：每 ${ModulePrefs.weatherRefreshMinutes} 分钟")
            } else {
                drawer.moreWeatherRefreshButton.text = drawer.pickerLabel("天气自动刷新：每 $previous 分钟")
                toast("天气刷新间隔保存失败，请重试")
            }
        }
    }

    private fun saveAnalysisSetting(key: String, value: Any) {
        if (!ownsDrawer()) return
        if (value is Int) with(drawer) {
            val count = value.coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT)
            when (key) {
                AnalysisSettings.CONTEXT_BEFORE_KEY -> analysisContextBefore.text = pickerLabel(AnalysisContextSelectionUi.label("往上", count))
                AnalysisSettings.CONTEXT_AFTER_KEY -> analysisContextAfter.text = pickerLabel(AnalysisContextSelectionUi.label("往下", count))
            }
        }
        drawerScope.launch {
            val saved = saveAnalysisSettingNow(key, value)
            if (!ownsDrawer()) return@launch
            if (!saved) {
                drawer.renderAnalysisSettings()
                Toast.makeText(activity, "聊天分析设置保存失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }
    private suspend fun saveAnalysisSettingNow(key: String, value: Any): Boolean = analysisSettingsMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                val extras = android.os.Bundle().apply {
                    when (value) {
                        is Boolean -> putBoolean("value", value)
                        is Int -> putInt("value", value.coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT))
                        else -> error("Unsupported analysis setting")
                    }
                }
                val response = SettingsTransport.call(activity, "analysis_setting_put", key, extras)
                val saved = response?.getBoolean("saved") == true
                if (saved) response?.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
                saved
            }.getOrDefault(false)
        }
    }

    private fun saveMomentsAntiDelete(enabled: Boolean) {
        drawerScope.launch {
            val response = withContext(Dispatchers.IO) {
                runCatching {
                    SettingsTransport.call(activity, "moments_setting_put", ModulePrefs.KEY_MOMENTS_ANTI_DELETE,
                        android.os.Bundle().apply { putBoolean("value", enabled) })
                }.getOrNull()
            }
            if (!ownsDrawer()) return@launch
            if (response?.getBoolean("saved") == true) {
                response.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
            } else {
                drawer.renderAnalysisSettings()
                toast("朋友圈防撤回设置保存失败，请重试")
            }
        }
    }

    private fun saveChatAntiRecallSetting(key: String, value: Any) {
        if (!ownsDrawer()) return
        drawerScope.launch {
            val saved = saveChatAntiRecallNow(key, value)
            if (!ownsDrawer()) return@launch
            drawer.renderAnalysisSettings()
            if (!saved) toast("聊天防撤回设置保存失败，请重试")
        }
    }

    private suspend fun saveChatAntiRecallNow(key: String, value: Any): Boolean = analysisSettingsMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                val extras = android.os.Bundle().apply {
                    when (value) {
                        is Boolean -> putBoolean("value", value)
                        is String -> putString("value", value)
                        else -> error("Unsupported chat anti-recall setting")
                    }
                }
                val response = SettingsTransport.call(activity, "chat_anti_recall_put", key, extras)
                val saved = response?.getBoolean("saved") == true
                if (saved) response?.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
                saved
            }.getOrDefault(false)
        }
    }

    private fun saveConversationLearning(enabled: Boolean) {
        drawerScope.launch {
            val response = withContext(Dispatchers.IO) {
                runCatching {
                    SettingsTransport.call(activity, "memory_learning_put", null,
                        android.os.Bundle().apply { putBoolean("value", enabled) })
                }.getOrNull()
            }
            if (!ownsDrawer()) return@launch
            if (response?.getBoolean("saved") == true) {
                response.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
            } else {
                drawer.renderAnalysisSettings()
                toast("口吻与档案学习设置保存失败，请重试")
            }
        }
    }

    private fun confirmResetMoreSettings() {
        if (!ownsDrawer()) return
        AppDialog.builder(activity).setTitle("重置本页设置")
            .setMessage("把「更多」页可见的分析、聊天防撤回、位置、思考档位、回复条数、知识库、口吻与档案学习用途和天气刷新恢复默认值？")
            .setNegativeButton("取消", null)
            .setPositiveButton("重置") { _, _ ->
                drawerScope.launch {
                    val reset = resetMoreSettings()
                    if (!ownsDrawer()) return@launch
                    drawer.renderAnalysisSettings()
                    drawer.showEffort()
                    learning.renderUsageSnapshot()
                    if (reset) toast("已重置") else toast("部分设置重置失败，请重试")
                }
            }.show()
    }

    private suspend fun resetMoreSettings(): Boolean {
        var ok = true
        suspend fun analysis(key: String, value: Any) { if (!saveAnalysisSettingNow(key, value)) ok = false }
        analysis(AnalysisSettings.IMAGE_KEY, AnalysisSettings.DEFAULT_IMAGE_ENABLED)
        analysis(AnalysisSettings.EMOJI_KEY, AnalysisSettings.DEFAULT_EMOJI_ENABLED)
        analysis(AnalysisSettings.CONTEXT_KEY, AnalysisSettings.DEFAULT_CONTEXT_ENABLED)
        analysis(AnalysisSettings.CONTEXT_BEFORE_KEY, AnalysisSettings.DEFAULT_CONTEXT_BEFORE)
        analysis(AnalysisSettings.CONTEXT_AFTER_KEY, AnalysisSettings.DEFAULT_CONTEXT_AFTER)
        if (!saveChatAntiRecallNow(ModulePrefs.KEY_CHAT_ANTI_RECALL, false)) ok = false
        if (!saveChatAntiRecallNow(ModulePrefs.KEY_CHAT_ANTI_RECALL_OUTGOING, false)) ok = false
        if (!saveChatAntiRecallNow(ModulePrefs.KEY_CHAT_ANTI_RECALL_BADGE, "icon")) ok = false
        if (momentsOnly) {
            analysis(AnalysisSettings.MOMENTS_LOCATION_KEY, AnalysisSettings.DEFAULT_MOMENTS_LOCATION_ENABLED)
        } else {
            analysis(AnalysisSettings.LOCATION_KEY, AnalysisSettings.DEFAULT_LOCATION_ENABLED)
            analysis(AnalysisSettings.MOMENTS_LOCATION_KEY, AnalysisSettings.DEFAULT_MOMENTS_LOCATION_ENABLED)
            if (!ModulePrefs.saveEffort(ModulePrefs.EffortScope.REPLY, ThinkingEffort.MINIMAL)) ok = false
            if (!ModulePrefs.saveEffort(ModulePrefs.EffortScope.MEMORY, ThinkingEffort.MINIMAL)) ok = false
        }
        if (!ModulePrefs.saveEffort(ModulePrefs.EffortScope.ANALYSIS, ThinkingEffort.MINIMAL)) ok = false
        if (!saveMomentsAntiDeleteNow(false)) ok = false
        if (!saveConversationLearningNow(false)) ok = false
        if (!saveWeatherRefreshNow(WeatherRefresh.DEFAULT)) ok = false
        fun resetUsage(current: ReplyContextSwitches, defaults: ReplyContextSwitches): ReplyContextSwitches = if (!momentsOnly) defaults
            else ReplyContextSwitches.of(current.enabled.filterNot {
                it == ReplyContextScope.MOMENTS_ANALYSIS || it == ReplyContextScope.MOMENTS_REPLY
            } + defaults.enabled.filter {
                it == ReplyContextScope.MOMENTS_ANALYSIS || it == ReplyContextScope.MOMENTS_REPLY
            })
        if (!saveContextUsageNow("style", resetUsage(ModulePrefs.styleUsage, ReplyContextSwitches.DEFAULT_STYLE))) ok = false
        if (!saveContextUsageNow("profile", resetUsage(ModulePrefs.profileUsage, ReplyContextSwitches.DEFAULT_PROFILE))) ok = false
        runCatching { MomentsFilterState.saveShowCached(activity, false) }.onFailure { ok = false }
        if (!momentsOnly) {
            val countSaved = prefs.edit().putInt(ReplySettings.KEY_VARIANT_COUNT, ReplySettings.DEFAULT_VARIANTS).commit()
            if (!countSaved) ok = false else ModulePrefs.reload(force = true)
            runCatching {
                withContext(Dispatchers.IO) { KnowledgeModeProvider.putGlobal(activity, ReplyKnowledgeMode.HALF) }
            }.onFailure { ok = false }
            with(drawer) { knowledgeMode = ReplyKnowledgeMode.HALF; knowledgePicker.showMode(ReplyKnowledgeMode.HALF) }
            drawer.variantButton.text = drawer.pickerLabel(variantsLabel())
        } else {
            with(drawer) {
                setMomentsTone(null)
                setMomentsLength(MomentsReplyLength.SHORT)
                setMomentsDensity(MomentsCandidateDensity.COMFORTABLE)
                renderParts(); controls(false)
            }
        }
        return ok
    }

    private suspend fun saveMomentsAntiDeleteNow(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val response = SettingsTransport.call(activity, "moments_setting_put", ModulePrefs.KEY_MOMENTS_ANTI_DELETE,
                android.os.Bundle().apply { putBoolean("value", enabled) })
            val saved = response?.getBoolean("saved") == true
            if (saved) response?.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
            saved
        }.getOrDefault(false)
    }

    private suspend fun saveConversationLearningNow(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val response = SettingsTransport.call(activity, "memory_learning_put", null,
                android.os.Bundle().apply { putBoolean("value", enabled) })
            val saved = response?.getBoolean("saved") == true
            if (saved) response?.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
            saved
        }.getOrDefault(false)
    }

    private suspend fun saveWeatherRefreshNow(value: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val response = SettingsTransport.call(activity, "weather_refresh_put", null,
                android.os.Bundle().apply { putInt("value", value) })
            val saved = response?.getBoolean("saved") == true
            if (saved) response?.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
            saved
        }.getOrDefault(false)
    }

    private suspend fun saveContextUsageNow(field: String, value: ReplyContextSwitches): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val current = ModulePrefs.analysisSettings()
            val response = SettingsTransport.call(activity, "reply_context_usage_put", null,
                android.os.Bundle().apply {
                    putString("field", field)
                    putString("value", value.wire)
                    current?.generation?.let { putString(dev.jev.wechatmood.core.SettingsProvider.KEY_GENERATION, it) }
                })
            val saved = response?.getBoolean("saved") == true
            if (saved) response?.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
            saved
        }.getOrDefault(false)
    }

    private fun refreshAnalysisCache() {
        renderHistoryCapacity(ModulePrefs.analysisHistoryLimits)
        requestAnalysisCache("analysis_cache_stats")
    }

    private fun chooseCacheCapacity() = chooseRetentionCapacity(RetentionPickerOptions.Kind.CACHE, cacheLimits.maxMb)

    private fun chooseHistoryCapacity() = chooseRetentionCapacity(RetentionPickerOptions.Kind.HISTORY, historyLimits.maxMb)

    private fun chooseRetentionCapacity(kind: RetentionPickerOptions.Kind, maxMb: Long) {
        if (!ownsDrawer() || cacheOperationBusy) return
        val options = RetentionPickerOptions(kind, maxMb)
        cacheDialog = AppDialog.builder(activity).setTitle(kind.title)
            .setSingleChoiceItems(options.labels.toTypedArray(), options.selectedIndex) { dialog, which ->
                dialog.dismiss()
                val selected = options.maxMbAt(which)
                if (selected == null) chooseCustomRetentionCapacity(kind, maxMb) else saveRetentionCapacity(kind, selected)
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseCustomRetentionCapacity(kind: RetentionPickerOptions.Kind, maxMb: Long) {
        if (!ownsDrawer() || cacheOperationBusy) return
        val input = EditText(activity).apply {
            hint = RetentionPickerOptions.INPUT_HINT
            contentDescription = hint
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            isSingleLine = true
            isSaveEnabled = false
            setText(RetentionSizes.gbInput(maxMb))
            selectAll()
            style.input(this)
        }
        val dialog = AppDialog.builder(activity).setTitle(kind.customTitle)
            .setMessage(RetentionPickerOptions.INPUT_DESCRIPTION).setView(input)
            .setNegativeButton("取消", null).setPositiveButton("保存", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selected = RetentionSizes.parseGb(input.text.toString())
                if (selected == null) {
                    input.error = RetentionPickerOptions.INPUT_ERROR
                    toast(RetentionPickerOptions.INPUT_ERROR)
                } else {
                    dialog.dismiss()
                    saveRetentionCapacity(kind, selected)
                }
            }
        }
        cacheDialog = dialog
        dialog.show()
    }

    private fun saveRetentionCapacity(kind: RetentionPickerOptions.Kind, maxMb: Long) {
        val extras = Bundle().apply { putLong("max_mb", maxMb) }
        if (kind == RetentionPickerOptions.Kind.CACHE) requestAnalysisCache("analysis_cache_settings_put", extras)
        else requestAnalysisHistory(extras)
    }

    private fun requestAnalysisHistory(extras: Bundle) {
        if (!ownsDrawer() || cacheOperationBusy) return
        cacheOperationBusy = true
        enableCacheActions(false)
        drawer.historyCapacityButton.text = "历史保留上限：保存中…"
        drawerScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val response = requireNotNull(SettingsTransport.call(activity, "analysis_history_settings_put", null, extras))
                        check(response.getBoolean("saved")) { "历史容量保存未完成" }
                        response.getBundle("config")?.let(ModulePrefs::acceptSettingsUpdate)
                        AnalysisHistoryLimits.fromMaxMb(requireNotNull(RetentionSizes.readMaxMb(response.get("max_mb"))))
                    }
                }
                if (!ownsDrawer()) return@launch
                result.onSuccess { saved ->
                    renderHistoryCapacity(saved)
                    toast("已保存，历史保留上限：${historyLimits.summary}")
                }.onFailure {
                    MoodLog.e("ANALYSIS_HISTORY_SETTINGS_FAILED", it)
                    toast("保存失败，请重试")
                }
            } finally {
                cacheOperationBusy = false
                if (ownsDrawer()) {
                    renderHistoryCapacity(historyLimits)
                    enableCacheActions(true)
                }
            }
        }
    }

    private fun renderHistoryCapacity(limits: AnalysisHistoryLimits) {
        historyLimits = limits
        drawer.historyCapacityButton.text = drawer.pickerLabel("历史保留上限：${historyLimits.short}")
    }

    private fun chooseCacheClearOlder() {
        if (!ownsDrawer() || cacheOperationBusy) return
        val days = ReplyAnalysisCacheOptions.days
        cacheDialog = AppDialog.builder(activity).setTitle("清除早于…")
            .setItems(days.map { if (it == 0) "全部" else "$it 天" }.toTypedArray()) { _, which ->
                val selected = days[which]
                val target = if (selected == 0) "全部分析缓存" else "早于 $selected 天的分析缓存"
                confirmCacheClear("清除${target}？",
                    "将删除${target}。清空不影响聊天记忆、口吻、档案或话术库。没有有效创建时间的旧记录只参与全部清除。",
                    "analysis_cache_clear_older", Bundle().apply { putInt("days", selected) })
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseCacheKeepNewest() {
        if (!ownsDrawer() || cacheOperationBusy) return
        val counts = ReplyAnalysisCacheOptions.keepCounts
        val labels = counts.map { String.format(Locale.US, "%,d 条", it) }
        cacheDialog = AppDialog.builder(activity).setTitle("只保留最近…")
            .setItems(labels.toTypedArray()) { _, which ->
                confirmCacheClear("只保留最近 ${labels[which]}？",
                    "按最近使用时间保留 ${labels[which]}分析缓存，清除其余分析缓存；不影响聊天记忆、口吻、档案或话术库。",
                    "analysis_cache_clear_keep_newest", Bundle().apply { putInt("keep", counts[which]) })
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseCacheClearNewest() {
        if (!ownsDrawer() || cacheOperationBusy) return
        val counts = ReplyAnalysisCacheOptions.clearCounts
        val labels = counts.map { String.format(Locale.US, "%,d 条", it) } + "自定义…"
        cacheDialog = AppDialog.builder(activity).setTitle("清除最近多少条")
            .setItems(labels.toTypedArray()) { _, which ->
                val count = counts.getOrNull(which)
                if (count == null) chooseCustomCacheClearCount() else confirmCacheClearNewest(count)
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseCustomCacheClearCount() {
        if (!ownsDrawer() || cacheOperationBusy) return
        val input = EditText(activity).apply {
            hint = "要清除的条数"
            contentDescription = hint
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            isSaveEnabled = false
            style.input(this)
        }
        val dialog = AppDialog.builder(activity).setTitle("清除最近多少条").setView(input)
            .setNegativeButton("取消", null).setPositiveButton("继续", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val count = ReplyAnalysisCacheOptions.clearCount(input.text.toString())
                if (count == null) {
                    input.error = "请输入 1～1,000,000 的整数"
                    toast("请输入 1～1,000,000 的整数")
                } else {
                    dialog.dismiss()
                    confirmCacheClearNewest(count)
                }
            }
        }
        cacheDialog = dialog
        dialog.show()
    }

    private fun confirmCacheClearNewest(count: Int) {
        confirmCacheClear("清除最近 $count 条分析缓存？",
            "按最近使用时间删除最近的 $count 条分析缓存，其余保留；不影响聊天记忆、口吻、档案或话术库。",
            "analysis_cache_clear_newest", Bundle().apply { putInt("count", count) })
    }

    private fun confirmCacheClear(title: String, message: String, method: String, extras: Bundle? = null) {
        if (!ownsDrawer() || cacheOperationBusy) return
        cacheDialog = AppDialog.builder(activity, destructive = true).setTitle(title).setMessage(message)
            .setNegativeButton("取消", null).setPositiveButton("清除") { _, _ ->
                requestAnalysisCache(method, extras)
            }.show()
    }

    private fun confirmClearAnalysisCache() {
        confirmCacheClear("清空分析缓存？", "只清空分析结果缓存和当前分析结果，不影响聊天记忆、口吻、档案或话术库。",
            "analysis_cache_clear")
    }

    private fun requestAnalysisCache(method: String, extras: Bundle? = null) {
        if (!ownsDrawer() || cacheOperationBusy) return
        cacheOperationBusy = true
        enableCacheActions(false)
        val clearing = method.startsWith("analysis_cache_clear")
        val saving = method == "analysis_cache_settings_put"
        if (saving) drawer.cacheCapacityButton.text = "容量上限：保存中…"
        drawerScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val response = requireNotNull(SettingsTransport.call(activity, method, null, extras))
                        if (clearing) check(response.getBoolean("cleared") && response.getInt("deleted", -1) >= 0)
                        if (saving) check(response.getBoolean("saved"))
                        if (clearing || saving) {
                            dev.jev.wechatmood.core.AnalysisResultCache.clearMemory()
                            dev.jev.wechatmood.core.MoodStore.clear()
                        }
                        if (clearing && (!response.containsKey("count") || !response.containsKey("bytes"))) {
                            runCatching { SettingsTransport.call(activity, "analysis_cache_stats", null, null) }
                                .getOrNull()?.let(response::putAll)
                        }
                        response
                    }
                }
                if (!ownsDrawer()) return@launch
                result.mapCatching { response ->
                    val hasStats = response.containsKey("count") && response.containsKey("bytes")
                    if (hasStats) renderAnalysisCache(response)
                    else {
                        check(clearing)
                        showAnalysisCacheReadFailure()
                    }
                    if (clearing) {
                        MessageSniffer.refresh()
                        val current = if (hasStats) currentCache(response) else "当前统计读取失败，点击刷新"
                        val deleted = response.getInt("deleted")
                        if (method == "analysis_cache_clear_conversation") toast("已清空本对话 $deleted 条缓存")
                        else toast("已清除 $deleted 条 · $current")
                    } else if (saving) toast("已保存，缓存上限：${cacheLimits.summary}")
                }.onFailure {
                    MoodLog.e("ANALYSIS_CACHE_MANAGEMENT_FAILED method=$method", it)
                    showAnalysisCacheReadFailure()
                    toast(if (clearing) "清理失败，请重试" else if (saving) "保存失败，请重试" else "读取缓存失败，请点击刷新")
                }
            } finally {
                cacheOperationBusy = false
                if (ownsDrawer()) drawer.cacheCapacityButton.text = drawer.pickerLabel("容量上限：${cacheLimits.summary}")
                if (ownsDrawer()) enableCacheActions(true)
            }
        }
    }

    private fun showAnalysisCacheReadFailure() {
        drawer.cacheStats.text = "当前缓存：读取失败，点击刷新重试"
        drawer.cacheStats.contentDescription = drawer.cacheStats.text
    }

    private fun renderAnalysisCache(response: Bundle) {
        check(response.getInt("count", -1) >= 0 && response.getLong("bytes", -1L) >= 0L)
        cacheLimits = AnalysisCacheLimits(response.getInt("capacity", cacheLimits.capacity),
            requireNotNull(RetentionSizes.readMaxMb(response.get("max_mb"))) { "缓存容量不完整" })
        drawer.cacheStats.text = "当前缓存：${currentCache(response).removePrefix("当前 ")}"
        drawer.cacheStats.contentDescription = "${drawer.cacheStats.text}，点击刷新统计"
        drawer.cacheCapacityButton.text = drawer.pickerLabel("容量上限：${cacheLimits.summary}")
    }

    private fun currentCache(response: Bundle): String = String.format(Locale.US, "当前 %d 条 / %.1f MB",
        response.getInt("count"), response.getLong("bytes") / (1024.0 * 1024.0))

    private fun enableCacheActions(enabled: Boolean) = with(drawer) {
        listOf(cacheStats, cacheCapacityButton, historyCapacityButton, cacheClearOlderButton, cacheKeepNewestButton,
            cacheClearNewestButton, clearAnalysisCacheButton, clearConversationAnalysisCacheButton)
            .forEach { it.isEnabled = enabled }
    }

    private fun confirmClearConversationAnalysisCache() {
        if (!ownsDrawer() || momentsOnly || cacheOperationBusy) return
        val account = owner.account?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        if (account == null) { toast("当前聊天账号尚未核对，请稍后重试"); return }
        // Reply ownership is verified from the same EnMicroMsg.db path hash as analysis accountScope.
        val conversation = AnalysisCacheKey.conversationKey(account, selectedTalker)
        drawerScope.launch {
            val name = withContext(Dispatchers.IO) {
                runCatching { ReplyDatabaseHistory.contactName(selectedTalker) }.getOrNull() ?: selectedTalker
            }
            if (!ownsDrawer()) return@launch
            cacheDialog = AppDialog.builder(activity, destructive = true).setTitle("清空「$name」的分析缓存？")
                .setMessage("只清空当前聊天的分析结果缓存（保留其它聊天）；不影响聊天记忆、口吻、档案或话术库。旧版未标记对话的缓存无法按对话清理。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清除") { _, _ ->
                    drawerScope.launch {
                        if (!verifyAccount()) { toast("当前聊天或账号已变化，请重新打开面板"); return@launch }
                        requestAnalysisCache("analysis_cache_clear_conversation",
                            Bundle().apply { putString("conversation", conversation) })
                    }
                }.show()
        }
    }

    private fun copyDiagnostics() {
        drawerScope.launch {
            val report = withContext(Dispatchers.IO) {
                runCatching {
                    SettingsTransport.call(activity, "diag_text_get", null, null)?.getString("text")
                }.getOrNull()
            }
            if (!ownsDrawer()) return@launch
            if (report.isNullOrBlank()) {
                toast("读取诊断日志失败，请重试")
                return@launch
            }
            runCatching {
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("言外运行诊断", report))
            }.onSuccess { toast("已复制诊断日志") }.onFailure { toast("复制诊断日志失败，请重试") }
        }
    }

    private fun exportDiagnostics() {
        drawerScope.launch {
            val path = withContext(Dispatchers.IO) {
                runCatching {
                    SettingsTransport.call(activity, "diag_export", null, null)?.getString("path")
                }.getOrNull()
            }
            if (!ownsDrawer()) return@launch
            if (path.isNullOrBlank()) toast("导出运行日志失败，请重试") else toast("已导出到 $path")
        }
    }

    private fun bindEffortButton(button: TextView, control: dev.jev.wechatmood.core.ThinkingEffortControl,
        update: () -> Unit, failure: String) {
        button.setOnClickListener {
            if (!ownsDrawer() || control.saving) return@setOnClickListener
            val current = control.effort
            PopupMenu(activity, button).apply {
                ThinkingEffort.entries.forEach { effort ->
                    menu.add(0, effort.ordinal, effort.ordinal, effort.label).isChecked = effort == current
                }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { item ->
                    val picked = ThinkingEffort.entries.getOrNull(item.itemId)
                        ?: return@setOnMenuItemClickListener false
                    if (!ownsDrawer() || control.saving) return@setOnMenuItemClickListener true
                    drawerScope.launch {
                        val saved = control.select(picked) { if (ownsDrawer()) update() }
                        if (ownsDrawer() && !saved) toast(failure)
                    }
                    true
                }
                show()
            }
        }
    }
    // Broadcasts and module-page saves update the mounted drawer from the same adopted state.
    private fun ReplyDrawerView.loadKnowledge(picked: ReplyKnowledgeMode? = null) {
        knowledgePicker.button.isEnabled = false
        drawerScope.launch {
            try {
                val mode = withContext(Dispatchers.IO) {
                    if (picked == null) KnowledgeModeProvider.getGlobal(activity)
                    else KnowledgeModeProvider.putGlobal(activity, picked)
                }
                if (!ownsDrawer()) return@launch
                knowledgeMode = mode
                knowledgePicker.showMode(mode)
                if (picked != null) toast("知识库已设为${mode.label}，所有聊天生效")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (ownsDrawer()) { knowledgePicker.showMode(knowledgeMode); toast("知识库档位读取或保存失败，请重试") }
            }
        }
    }
    private fun ReplyDrawerView.registerCandidates(result: RememberedReply?) = runCatching {
        if (momentsOnly) return@runCatching null
        val account = owner.account ?: return@runCatching null
        if (result == null) return@runCatching null
        val texts = result.topics?.items?.flatMap { it.parts } ?: result.suggestion.parts
        FilledReplyEvidence.Candidates(texts) { candidate, filledAt, finalText ->
            // Paste and send happen after the drawer closes. Verify the original chat at both events.
            if (learning.isCapturing(LearningTrack.STYLE) && ModulePrefs.conversationLearning &&
                owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), ownerTalker())) {
                VisibleChatCapture.recordDraft(activity, account, owner.talker, candidate, filledAt, finalText)
            }
        }
    }.getOrNull()
    private fun ReplyDrawerView.hasUnsavedIdentityBackground() = !group && composition.relationship != ReplyRelationship.UNSPECIFIED &&
        (identityBackground.text.toString() != composition.background.text ||
            composition.relationship != selectedIdentity.relationship ||
            composition.activeCustomRelationship != selectedIdentity.relationship.customValue(selectedIdentity.customText))
    private fun ReplyDrawerView.topicKey(current: ReplyContext, draft: String, date: String) = TopicKey(current.fingerprint, current.requestedMessages,
        composition.relationship, instruction.text.toString(), draft, date, composition.activeCustomRelationship,
        AnalysisCacheKey.digest(profileFingerprint, topicStyleFingerprint,
            ModulePrefs.styleUsage.wire, ModulePrefs.profileUsage.wire), owner.historyScope)
    private fun ReplyDrawerView.preview(text: CharSequence, empty: String) = text.toString().trim().replace(Regex("\\s+"), " ").take(22).ifBlank { empty }
    private fun ReplyDrawerView.collapseEditors() {
        roleExpanded = false; instructionExpanded = false
        if (customRole.hasFocus() || identityBackground.hasFocus() || instruction.hasFocus()) {
            body.requestFocus()
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(body.windowToken, 0)
        }
    }
    private fun ReplyDrawerView.controls(generatingRequest: Boolean) {
        val generating = generatingRequest || applyingRole || identitySaving || instructionAction != null
        val reading = reference.loading
        val ready = reference.context
        busy = generating
        progress.showLoading(when {
            instructionAction != null -> "正在${instructionAction}本次补充…"
            identitySaving -> "正在保存角色…"
            applyingRole -> "正在应用角色…"
            generating && findingTopics -> "正在准备 5 个新话题…"
            generating -> "正在根据 ${ready?.messages?.size ?: 0} 条消息生成回复…"
            reading -> if (focusWindow == null) "正在读取最近 ${composition.historyLimit} 条消息…"
                else "正在读取选中消息前 ${focusWindow!!.beforeCount} 条、后 ${focusWindow!!.afterCount} 条…"
            else -> null
        })
        generateButton.isEnabled = !generating && !reading && composition.hasValidRelationship && !hasUnsavedIdentityBackground()
        generateButton.text = when {
            hasUnsavedIdentityBackground() && !generating -> "先保存"
            generating -> if (findingTopics) "生成回复" else "生成中…"
            reading -> "读取中…"
            !composition.hasValidRelationship -> "先填身份"
            ready == null -> "重新读取"
            failed -> "重试生成"
            ready.source == ReplyContextSource.LOADED_PAGE -> if (momentsOnly) "生成评论" else "生成回复"
            composition.result == null || composition.result?.topics != null -> if (momentsOnly) "生成评论" else "生成回复"
            !composition.canUse -> "重新生成"
            else -> "重新生成"
        }
        shorter.isEnabled = !generating && !reading && ready != null && composition.canUse && !hasUnsavedIdentityBackground()
        shorter.visibility = if (composition.result == null || composition.result?.topics != null) View.GONE else View.VISIBLE
        val batch = composition.result?.topics
        val currentTopicKey = ready?.let { topicKey(it.copy(background = composition.background), editor()?.text?.toString().orEmpty(), java.time.LocalDate.now().toString()) }
        val sameTopicInputs = composition.canUse && batch != null && batch.key == currentTopicKey
        topicButton.isEnabled = !generating && !reading && composition.hasValidRelationship && !hasUnsavedIdentityBackground()
        topicButton.text = when {
            generating && findingTopics -> "寻找中…"
            sameTopicInputs -> "换个话题"
            else -> "找找话题"
        }
        topicHint.visibility = if (momentsOnly || batch == null) View.GONE else View.VISIBLE
        topicButton.visibility = if (momentsOnly) View.GONE else View.VISIBLE
        topicHint.text = when {
            !sameTopicInputs -> "参考内容、对方背景或本次要求已变化，请生成新的一组"
            batch?.hasNext == true -> "本组还有 ${batch.items.size - batch.shownCount} 个，点「换个话题」立即切换"
            else -> "本组已看完，再点「换个话题」生成新的一组"
        }
        instruction.isEnabled = !generating; rolePicker.isEnabled = !generating; stale.isEnabled = !generating
        setMomentsControlsEnabled(!generating && !reading)
        customRole.isEnabled = !generating
        customRole.visibility = if (composition.relationship == ReplyRelationship.OTHER) View.VISIBLE else View.GONE
        val editingIdentity = composition.relationship != ReplyRelationship.UNSPECIFIED && !group
        val hasRoleDetails = editingIdentity || composition.relationship == ReplyRelationship.OTHER
        roleToggle.visibility = if (momentsOnly || hasRoleDetails) View.VISIBLE else View.GONE
        roleEditor.visibility = if ((momentsOnly || hasRoleDetails) && roleExpanded) View.VISIBLE else View.GONE
        instructionEditor.visibility = if (instructionExpanded) View.VISIBLE else View.GONE
        saveInstructionButton.isEnabled = !generating && instructionDraft.hasChanges
        clearInstructionButton.isEnabled = !generating
        saveInstructionButton.text = if (instructionAction == "保存") "保存中…" else "保存"
        clearInstructionButton.text = if (instructionAction == "清空") "清空中…" else "清空"
        roleToggle.isEnabled = !generating; instructionToggle.isEnabled = !generating
        val roleSectionTitle = if (group) "角色名称" else "角色背景"
        roleToggle.text = pickerLabel(roleSectionTitle + if (hasUnsavedIdentityBackground()) " · 未保存" else "", roleExpanded) + "\n" +
            preview(if (group) customRole.text else identityBackground.text, "未填写，点此编辑")
        instructionToggle.text = pickerLabel("本次补充", instructionExpanded) + "\n" + preview(instruction.text, "可选，点此填写")
        roleToggle.contentDescription = "$roleSectionTitle，${if (roleExpanded) "已展开，点击收起" else "已收起，点击展开"}"
        instructionToggle.contentDescription = "本次补充，${if (instructionExpanded) "已展开，点击收起" else "已收起，点击展开"}"
        generateButton.contentDescription = "${generateButton.text}，已读取 ${ready?.messages?.size ?: 0} 条消息"
        identityBackground.visibility = if (editingIdentity || momentsOnly) View.VISIBLE else View.GONE
        saveIdentityButton.visibility = if (!group && (composition.relationship != ReplyRelationship.UNSPECIFIED || momentsOnly)) View.VISIBLE else View.GONE
        identityBackground.isEnabled = !generating
        saveIdentityButton.isEnabled = !generating && composition.hasValidRelationship
        saveIdentityButton.text = if (identitySaving) "保存中…" else "保存角色"
        rolePicker.text = pickerLabel(roleLabel())
        rolePicker.contentDescription = "选择对方身份，当前${composition.relationship.displayLabel(composition.customRelationship)}"
        historyPicker.isEnabled = !generating
        historyPicker.visibility = if (momentsOnly) View.GONE else View.VISIBLE
        if (focusId != null) historyPicker.visibility = View.GONE
        historyPicker.text = pickerLabel(historyLabel())
        historyPicker.contentDescription = "选择参考聊天消息条数，当前最近 ${composition.historyLimit} 条"
        focusHistorySection.visibility = if (!momentsOnly && focusId != null) View.VISIBLE else View.GONE
        focusBeforePicker.isEnabled = !generating
        focusAfterPicker.isEnabled = !generating
        focusBeforePicker.text = pickerLabel(focusBeforeLabel())
        focusAfterPicker.text = pickerLabel(focusAfterLabel())
        focusBeforePicker.contentDescription = "选择长按消息前面的上下文条数，当前向上 ${composition.focusRange.beforeCount} 条"
        focusAfterPicker.contentDescription = "选择长按消息后面的上下文条数，当前向下 ${composition.focusRange.afterCount} 条"
        copy.isEnabled = !generating && !reading && composition.canUse
        clearResults.isEnabled = !applyingRole && !identitySaving
        copy.text = "复制这条"
        setSendState(
            canSendReply(generating, reading, composition.canUse, composition.selectedText, sendingReply),
            sendingReply
        )
        footerActions.visibility = if (composition.result == null) View.GONE else View.VISIBLE
        footerHint.visibility = footerActions.visibility
        footerHint.text = if (!composition.canUse) "身份、背景或参考范围已改变，请重新生成"
            else if (momentsOnly) "朋友圈评论请复制后发送"
            else "已选中的那条可一键发送，或复制后自行粘贴发送"
        state.visibility = if (state.text.isBlank()) View.GONE else View.VISIBLE
        refreshUsageEstimate()
        body.requestLayout()
        if (window.isShowing) {
            val reason = contentFitReason
            contentFitReason = ReplyDrawerHeightReason.CONTENT
            openingFit.contentChanged(SystemClock.uptimeMillis())
            requestWindowFit(reason = reason)
        }
    }
    private fun ReplyDrawerView.revealReply() {
        collapseEditors(); controls(false)
        scroll.post { if (ownsDrawer() && composition.result != null) scroll.smoothScrollTo(0, resultHeader.top) }
    }
    private fun ReplyDrawerView.renderParts() {
        if (lastContentResult !== composition.result) {
            lastContentResult = composition.result
            contentFitReason = ReplyDrawerHeightReason.RESULT
        }
        renderParts { index -> composition.select(index); renderParts(); controls(busy) }
    }
    private fun ReplyDrawerView.saveIdentity() {
        if (group || !ownsDrawer()) return
        if (owner.key == null) { toast("账号或联系人尚未确认，本次身份不会保存"); return }
        val revision = ++saveRevision
        val value = ReplyIdentitySetting(composition.relationship, composition.customRelationship)
        // The immutable owner and original verified page remain attached even after closing/switching.
        ReplyIdentityBridge.save(activity, owner, value, ::ownerAccountNow) { saved ->
            activity.runOnUiThread {
                if (ownsDrawer() && revision == saveRevision && !saved) toast("身份保存失败，请重新选择后重试")
            }
        }
    }
    private fun ReplyDrawerView.persistInstruction(clear: Boolean) {
        if (!ownsDrawer() || busy) return
        instructionAction = if (clear) "清空" else "保存"
        controls(false)
        scope.launch {
            try {
                check(verifyAccount()) { "当前聊天或账号已变化" }
                withContext(Dispatchers.IO) {
                    if (clear) instructionDraft.clear() else instructionDraft.save()
                }
                if (ownsDrawer()) {
                    if (clear) instruction.setText(instructionDraft.text) else collapseEditors()
                    toast(if (clear) "已清空" else "本次补充已保存")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (ownsDrawer()) toast("本次补充${if (clear) "清空" else "保存"}失败：" + (e.message ?: "请重试"))
            } finally {
                instructionAction = null
                if (ownsDrawer()) controls(false)
            }
        }
    }

    private fun phraseLibrary() = ReplyPhraseLibrary(owner.account, { key ->
        activity.getSharedPreferences("yanwai_reply_phrases", Context.MODE_PRIVATE).getString(key, null)
    }, { key, value ->
        val edit = activity.getSharedPreferences("yanwai_reply_phrases", Context.MODE_PRIVATE).edit()
        if (value == null) edit.remove(key) else edit.putString(key, value)
        edit.commit()
    })

    private fun ReplyDrawerView.savePhraseDialog() {
        if (!ownsDrawer() || !composition.canUse) return
        if (owner.account == null || !phraseLibrary().available) { toast("微信账号尚未确认，话术不会保存"); return }
        val result = composition.result ?: return
        val currentText = composition.selectedText ?: return
        val coach = result.suggestion.coaching.getOrNull(result.selectedPart)
        val sources = mutableListOf<Pair<String, String>>("当前建议 · 第 ${result.selectedPart + 1} 条" to currentText)
        runCatching {
            FilledReplyEvidence.snapshot(activity.applicationContext, owner.account!!).confirmedEdits(selectedTalker)
        }.getOrDefault(emptyList()).forEachIndexed { index, edit ->
            val time = if (edit.sentAt > 0) ReplyProtocol.formatTime(edit.sentAt) else "时间未知"
            sources += "我修改后已发送 · $time · ${edit.sentText.replace(Regex("\\s+"), " ").take(24)}" to edit.sentText
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(drawer.dp(20), drawer.dp(8), drawer.dp(20), drawer.dp(8))
        }
        root.addView(drawer.theme.label("选择保存内容（只读本机已确认发送的修改记录）", 12f, drawer.theme.muted))
        val sourcePicker = drawer.theme.spinner().apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, sources.map { it.first })
        }
        root.addView(sourcePicker, LinearLayout.LayoutParams(-1, drawer.dp(48)))
        root.addView(drawer.theme.label("场景", 12f, drawer.theme.muted))
        val scenePicker = drawer.theme.spinner().apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, ReplyScene.entries.map { it.label })
            setSelection(ReplyScene.entries.indexOf(coach?.scene ?: ReplyScene.CONNECT).coerceAtLeast(0))
        }
        root.addView(scenePicker, LinearLayout.LayoutParams(-1, drawer.dp(48)))
        val title = EditText(activity).apply {
            hint = "话术名称，如：婉拒临时邀约"
            setSingleLine(true); filters = arrayOf(InputFilter.LengthFilter(ReplyPhraseLibrary.MAX_TITLE_LENGTH))
            setText("${(coach?.scene ?: ReplyScene.CONNECT).label}话术")
            style.input(this)
        }
        root.addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = drawer.dp(8) })
        val phrase = EditText(activity).apply {
            hint = "可编辑要保存的说法"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 3; maxLines = 7; filters = arrayOf(InputFilter.LengthFilter(ReplyPhraseLibrary.MAX_TEXT_LENGTH))
            setText(currentText); style.input(this)
        }
        root.addView(phrase, LinearLayout.LayoutParams(-1, -2).apply { topMargin = drawer.dp(8) })
        root.addView(drawer.theme.label("话术与解释默认保存在本机；保存后可复制或作为本次补充使用。", 12f,
            drawer.theme.muted).apply { setPadding(0, drawer.dp(8), 0, 0) })
        sourcePicker.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                sources.getOrNull(position)?.second?.let(phrase::setText)
            }
        }
        // Do not let the initial selection callback overwrite edits made before choosing another source.
        sourcePicker.setSelection(0, false)
        val dialog = AppDialog.builder(activity).setTitle("保存为场景话术").setView(root)
            .setNegativeButton("取消", null).setPositiveButton("保存", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (busy || !ownsDrawer()) return@setOnClickListener
                val savedText = phrase.text.toString().trim()
                val savedTitle = title.text.toString()
                val scene = ReplyScene.entries.getOrNull(scenePicker.selectedItemPosition) ?: ReplyScene.CONNECT
                val savedCoach = coach.takeIf { sourcePicker.selectedItemPosition == 0 }
                if (savedTitle.trim().isEmpty() || savedText.isEmpty()) { toast("请填写话术名称和内容"); return@setOnClickListener }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                scope.launch {
                    try {
                        check(verifyAccount()) { "微信账号或当前会话未能核对" }
                        withContext(Dispatchers.IO) {
                            phraseLibrary().save(savedTitle, scene, savedText, savedCoach)
                        }
                        if (ownsDrawer()) { dialog.dismiss(); toast("已保存在本机话术库") }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (ownsDrawer()) {
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            toast(e.message ?: "话术保存失败，请重试")
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun ReplyDrawerView.openPhraseLibrary() {
        if (!ownsDrawer()) return
        if (owner.account == null || !phraseLibrary().available) { toast("微信账号尚未确认，无法读取账号话术库"); return }
        scope.launch {
            try {
                check(verifyAccount()) { "微信账号或当前会话未能核对" }
                val phrases = withContext(Dispatchers.IO) { phraseLibrary().list() }
                if (!ownsDrawer()) return@launch
                if (phrases.isEmpty()) { toast("话术库还是空的，先保存一条回复或发送后的修改"); return@launch }
                AppDialog.builder(activity).setTitle("我的话术库 · 仅本机")
                    .setItems(phrases.map { "${it.scene.label} · ${it.title}\n${it.text.replace(Regex("\\s+"), " ").take(54)}" }.toTypedArray()) { _, index ->
                        phrases.getOrNull(index)?.let { showPhrase(phrases, it) }
                    }.setNegativeButton("关闭", null).show()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (ownsDrawer()) toast(e.message ?: "话术库读取失败，请重试") }
        }
    }

    private fun ReplyDrawerView.showPhrase(phrases: List<SavedReplyPhrase>, phrase: SavedReplyPhrase) {
        val message = buildString {
            append(phrase.text)
            phrase.coaching?.let { append("\n\n").append(it.display()) }
        }
        val dialog = AppDialog.builder(activity, destructive = true).setTitle("${phrase.scene.label} · ${phrase.title}")
            .setMessage(message).setNeutralButton("复制") { _, _ ->
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("言外场景话术", phrase.text))
                toast("话术已复制，请自行检查和发送")
            }.setNegativeButton("用于本次补充") { _, _ ->
                if (phrase.text.length > ReplyInstructionDraft.MAX_LENGTH) {
                    toast("这条超过本次补充的长度上限，可复制后自行编辑")
                } else if (ownsDrawer()) {
                    instructionDraft.text = "参考这条话术的表达方向，并按当前聊天事实改写，不照搬不适用的内容：\n${phrase.text}"
                    instruction.setText(instructionDraft.text)
                    instructionExpanded = true
                    controls(false)
                    toast("已作为本次补充；点生成才会调用模型")
                }
            }.setPositiveButton("删除") { _, _ ->
                AppDialog.builder(activity, destructive = true).setTitle("删除这条话术？")
                    .setMessage("删除后无法从本机话术库恢复。")
                    .setNegativeButton("保留", null).setPositiveButton("删除") { _, _ ->
                        scope.launch {
                            try {
                                check(verifyAccount()) { "微信账号或当前会话未能核对" }
                                withContext(Dispatchers.IO) { phraseLibrary().delete(phrase.id) }
                                if (ownsDrawer()) {
                                    toast("话术已删除")
                                    if (phrases.size > 1) openPhraseLibrary()
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { if (ownsDrawer()) toast(e.message ?: "话术删除失败，请重试") }
                        }
                    }.show()
            }.show()
    }
    private fun ReplyDrawerView.showRoleMenu(savedRoles: List<ReplyRole>, libraryAvailable: Boolean = true) {
        PopupMenu(activity, rolePicker).apply {
            // Persisted presets and custom roles share the app's catalog; never resurrect deleted presets.
            val choices = if (libraryAvailable) listOf(ReplyRelationship.UNSPECIFIED, ReplyRelationship.OTHER)
                else ReplyRelationship.entries
            choices.forEach { relationship ->
                menu.add(0, relationship.ordinal, relationship.ordinal, relationship.label).isChecked = relationship == composition.relationship
            }
            savedRoles.forEachIndexed { index, role -> menu.add(1, 1000 + index, 1000 + index, "角色库 · " + role.name) }
            menu.setGroupCheckable(0, true, true)
            setOnMenuItemClickListener { item ->
                if (item.groupId == 1) {
                    if (!busy && ownsDrawer() && !group) {
                        val selected = savedRoles[item.itemId - 1000]
                        applyingRole = true
                        job?.cancel(); session.cancel(); controls(true)
                        scope.launch {
                            try {
                                if (!verifyAccount()) return@launch
                                val applied = ReplyIdentityBridge.applyRole(activity, owner, selected, ::ownerAccountNow)
                                if (!ownsDrawer()) return@launch
                                selectedIdentity = applied.identity
                                composition.relationship = applied.identity.relationship
                                composition.customRelationship = applied.identity.customText
                                composition.background = applied.background
                                identityBackground.setText(applied.background.text)
                                customRole.setText(applied.identity.customText)
                                failed = false; renderParts()
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { if (ownsDrawer()) toast("角色应用失败，请重新选择") }
                            finally { applyingRole = false; if (ownsDrawer()) controls(false) }
                        }
                    }
                    return@setOnMenuItemClickListener true
                }
                if (!busy && ownsDrawer()) {
                    val wasEditingCustomRole = customRole.hasFocus()
                    composition.relationship = ReplyRelationship.entries[item.itemId]
                    selectedIdentity = ReplyIdentitySetting(composition.relationship)
                    composition.customRelationship = ""
                    composition.background = ContactBackground()
                    customRole.setText("")
                    identityBackground.setText("")
                    roleExpanded = composition.relationship == ReplyRelationship.OTHER
                    instructionExpanded = false
                    saveIdentity()
                    failed = false
                    renderParts(); controls(false)
                    val keyboard = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    if (composition.relationship == ReplyRelationship.OTHER) {
                        customRole.requestFocus(); customRole.setSelection(customRole.text.length)
                        customRole.post { if (current() === this@ReplyDrawerController && customRole.isShown && customRole.hasFocus())
                            keyboard?.showSoftInput(customRole, InputMethodManager.SHOW_IMPLICIT) }
                    } else if (wasEditingCustomRole) {
                        customRole.clearFocus(); body.requestFocus(); keyboard?.hideSoftInputFromWindow(customRole.windowToken, 0)
                    }
                }
                true
            }
        }.show()
    }
    fun invalidate() = with(drawer) { job?.cancel(); historyJob?.cancel(); session.cancel(); reference.cancel(); state.text = "请重新配置回复模型"; failed = true; controls(false) }
    private fun ReplyDrawerView.remember() {
        if (ownsDrawer() && !momentsOnly) composition.result?.let { history.remember(it, owner.historyScope) }
    }
    private fun ReplyDrawerView.prepareHistory(limit: Int) {
        if (busy) return
        if (!ownsDrawer()) { window.dismiss(); return }
        if (!canGenerate()) { configure(); return }
        if (externalContext) {
            historyJob?.cancel()
            composition.historyLimit = limit
            val ticket = reference.begin(limit)
            val frozen = live.copy(requestedMessages = limit, targetImage = targetImage)
            if (!reference.complete(ticket, frozen, owner.talker)) {
                reference.fail(ticket)
                toast("朋友圈上下文已失效，请重新打开操作卡")
                return
            }
            snapshot = frozen
            failed = false
            state.text = when {
                frozen.momentsMode && frozen.momentsImageUnavailable && targetImage == null ->
                    "朋友圈配图未能读取，本次只依据朋友圈文字和可见评论生成。"
                frozen.momentsMode && frozen.momentsImageUnavailable ->
                    "部分朋友圈配图未能读取；将结合可读取图片、文字和可见评论生成。"
                else -> "本次使用所选朋友圈正文${if (targetImage != null) "与配图" else ""}；没有额外聊天历史。"
            }
            renderParts(); controls(false)
            return
        }
        historyJob?.cancel()
        NativeVoiceBridge.retryFailures()
        composition.historyLimit = limit
        val selectedWindow = focusWindow
        val requested = selectedWindow?.requestedMessages ?: limit
        val ticket = reference.begin(requested, selectedWindow)
        snapshot = null; stale.visibility = View.GONE
        failed = false
        state.text = ""; state.setTextColor(theme.muted)
        renderParts(); controls(false)
        val loaded = runCatching {
            MessageSniffer.replyContext(requireBottom = false, targetImage = targetImage)
                .copy(focusAnchor = live.focusAnchor)
        }.getOrElse {
            reference.fail(ticket); state.text = it.message ?: "读取聊天失败，请重试"; controls(false); return
        }
        if (loaded.talker != selectedTalker) { reference.cancel(); window.dismiss(); return }
        historyJob = drawerScope.launch {
            try {
                if (!verifyAccount()) { window.dismiss(); return@launch }
                val pending = ReplyDatabaseHistory.load(loaded, limit, selectedWindow, ModulePrefs.analysisLocationEnabled)
                val voiceCount = pending.messages.count { it.voice != null }
                var voiceIndex = 0
                val current = VoicePreparation.reply(pending) { source ->
                    ensureActive()
                    state.text = "正在转写语音 ${++voiceIndex}/$voiceCount…"
                    NativeVoiceBridge.transcribe(source) {
                        ownsDrawer() && ModulePrefs.canGenerateReply && reference.isCurrent(ticket)
                    }
                }.enforceFocusCharacterBudget()
                ensureActive()
                if (!ownsDrawer() || !ModulePrefs.canGenerateReply) return@launch
                if (!verifyAccount()) { window.dismiss(); return@launch }
                if (selectedWindow != null && current.historyFailure != null) {
                    reference.fail(ticket)
                    state.text = current.historyFailure
                    return@launch
                }
                if (current.targetImage == null && current.messages.all { it.voiceState == VoiceState.FAILED }) {
                    reference.fail(ticket)
                    state.text = "尚无可用正文，语音可能未能转写，请在条数菜单中重试"
                    return@launch
                }
                if (!reference.complete(ticket, current, ownerTalker())) return@launch
                snapshot = current
                state.text = when {
                    current.focusWindow != null && current.trimmed ->
                        "上下文超出字符额度，已优先保留选中消息及周围最近的内容。"
                    current.focusWindow != null && current.messages.size <
                        current.focusWindow.requestedMessages -
                            (if (current.targetImage?.messageId == current.focusWindow.focusMessageId) 1 else 0) ->
                        "会话边界处消息不足，实际读取到周围 ${current.messages.size} 条可用文字或语音。"
                    current.targetImage != null -> "已附上所选消息的图片" +
                        if (current.messages.isEmpty()) "。" else "，参考上下文含 ${current.messages.size} 条文字或语音。"
                    current.messages.any { it.voiceState == VoiceState.FAILED } ->
                        "${current.messages.count { it.voiceState == VoiceState.FAILED }} 条语音未能转写，将明确标注缺失；可在条数菜单中重试。"
                    current.historyFailure != null -> "仅读取到页面 ${current.messages.size} 条。历史暂不可用，可切换条数重试。"
                    current.messages.size < limit -> "本次读取到 ${current.messages.size} 条消息（含语音转写），将按实际内容回复。"
                    else -> ""
                }
                updateNotice()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (reference.isCurrent(ticket) && ownsDrawer()) state.text = "历史读取失败，请重试"
            } finally {
                if (reference.isCurrent(ticket) && ownsDrawer()) { reference.fail(ticket); controls(busy) }
            }
        }
    }
    private fun ReplyDrawerView.selectHistory(limit: Int) {
        if (busy || !ownsDrawer()) return
        composition.historyLimit = limit
        historyJob?.cancel()
        reference.cancel(); snapshot = null; stale.visibility = View.GONE
        failed = false; state.text = ""; renderParts(); controls(false)
        val revision = ++limitSaveRevision
        if (owner.account == null) {
            if (!externalContext) toast("账号尚未确认，本次条数不会保存")
        } else ReplyLimitBridge.save(activity, owner, limit, ::ownerAccountNow) { saved ->
            activity.runOnUiThread {
                if (ownsDrawer() && revision == limitSaveRevision && !saved) toast("条数保存失败，请重新选择后重试")
            }
        }
        prepareHistory(limit)
    }
    private fun ReplyDrawerView.selectFocusRange(range: ReplyFocusRange) {
        if (busy || focusId == null || !range.valid() || !ownsDrawer()) return
        composition.focusRange = range
        historyJob?.cancel()
        reference.cancel(); snapshot = null; stale.visibility = View.GONE
        failed = false; state.text = ""; renderParts(); controls(false)
        val revision = ++limitSaveRevision
        if (owner.account == null) toast("账号尚未确认，本次上下文范围不会保存")
        else ReplyLimitBridge.saveFocusRange(activity, owner, range, ::ownerAccountNow) { saved ->
            activity.runOnUiThread {
                if (ownsDrawer() && revision == limitSaveRevision && !saved)
                    toast("上下文范围保存失败，请重新选择后重试")
            }
        }
        prepareHistory(composition.historyLimit)
    }
    private fun ReplyDrawerView.showFocusRangeMenu(button: TextView, before: Boolean) {
        if (focusId == null || busy || !ownsDrawer()) return
        val currentRange = composition.focusRange
        val current = if (before) currentRange.beforeCount else currentRange.afterCount
        val other = if (before) currentRange.afterCount else currentRange.beforeCount
        val maximum = (ReplyContext.MAX_MESSAGES - 1 - other).coerceAtLeast(0)
        val sideLabel = if (before) "向上" else "向下"
        PopupMenu(activity, button).apply {
            ReplyFocusRange.OPTIONS.filter { it <= maximum }.forEach { count ->
                menu.add(0, count, count, "$sideLabel $count 条").isChecked = count == current
            }
            menu.add(0, -1, 101, "自定义…").isChecked = current !in ReplyFocusRange.OPTIONS
            menu.setGroupCheckable(0, true, true)
            setOnMenuItemClickListener { item ->
                if (!ownsDrawer() || busy) return@setOnMenuItemClickListener true
                val choose: (Int) -> Unit = { count ->
                    val selected = if (before) currentRange.copy(beforeCount = count) else currentRange.copy(afterCount = count)
                    if (selected.valid()) selectFocusRange(selected)
                }
                if (item.itemId == -1) {
                    limitDialog?.dismiss()
                    limitDialog = messageCountDialog(activity, "自定义${sideLabel}上下文条数", maximum, current,
                        minimum = 0) { if (ownsDrawer()) choose(it) }
                } else choose(item.itemId)
                true
            }
        }.show()
    }
    private fun ReplyDrawerView.generate(direction: String = "", findTopics: Boolean = false) {
        if (effortControl.saving) { toast("思考强度正在保存，请稍候"); return }
        if (busy || reference.loading) return
        if (hasUnsavedIdentityBackground()) { toast("请先保存身份和背景"); return }
        if (!composition.hasValidRelationship) { customRole.requestFocus(); toast("请先填写对方身份"); return }
        if (!ownsDrawer()) { window.dismiss(); return }
        if (!canGenerate()) { configure(); return }
                val includeLocation = ModulePrefs.momentsLocationEnabled
        val base = reference.context?.copy(background = composition.background,
            momentsTargetComment = if (momentsOnly) selectedMomentsComment else null)
            ?: run { prepareHistory(composition.historyLimit); return }
        val visibleBase = if (includeLocation) base else base.withoutLocationEvidence()
        val current = if (momentsOnly) {
            runCatching { MomentsReplyScope.apply(visibleBase, selectedMomentsScope, includeLocation) }.getOrElse {
                toast("请至少选择正文、评论或一张图片")
                return
            }
        } else visibleBase
        val latest = if (externalContext) null else MessageSniffer.replyBoundary()
        if (latest != null && latest != current.latestLoadedId && current.messages.none { it.id == latest }) {
            prepareHistory(composition.historyLimit); toast("聊天有更新，读取完成后再点生成"); return
        }
        val input = if (momentsOnly) null else editor()
        if (input == null && current.targetImage == null && !externalContext) { toast("请先切换到文字输入"); return }
        // Read existing draft for context only. Never write to the host's chat editor.
        val baselineDraft = input?.text?.toString().orEmpty()
        val relationship = composition.relationship
        val customRelationship = composition.activeCustomRelationship
        val notes = instruction.text.toString()
        val requestDirection = if (momentsOnly)
            MomentsReplyOptions.direction(direction, selectedMomentsTone, selectedMomentsLength) else direction
        val time = if (findTopics) TopicCalendar.current() else null
        job?.cancel()
        val config = ModulePrefs.replySettings()
        val styleUsage = ModulePrefs.styleUsage
        val profileUsage = ModulePrefs.profileUsage
        val ticket = session.begin(current.talker, current.fingerprint)
        val previous = if (composition.result?.topics == null) composition.previousText else ""
        val previousTopics = composition.result?.takeIf { composition.canUse }?.topics?.items.orEmpty()
        state.text = ""; state.setTextColor(theme.muted)
        failed = false; findingTopics = findTopics
        collapseEditors()
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(instruction.windowToken, 0)
        body.requestFocus()
        controls(true)
        job = drawerScope.launch {
            try {
                if (!verifyAccount()) { window.dismiss(); return@launch }
                val knowledge = withContext(Dispatchers.IO) { ReplyKnowledge.forChat(activity, current) }
                // Upload only the prepared evidence, after rechecking configuration, conversation and settings.
                ensureActive()
                if (!session.accepts(ticket, ownerTalker()) || !ownsDrawer() || !ModulePrefs.canGenerateReply || current.background != composition.background) return@launch
                val beforeSend = ModulePrefs.replySettings()
                if (beforeSend.endpoint != config.endpoint || beforeSend.model != config.model || beforeSend.apiKey != config.apiKey || beforeSend.effort != config.effort) {
                    state.text = "配置已改变，请重试"; return@launch
                }
                // 口吻只在这里接一次：没有数据时 personalStyle 为空串，请求体与本改动之前逐字节相同。
                // 通用口吻（面板手写）作为兜底一起读；联系人专属口吻非空时它不参与请求。
                // 用量记账同样只接数据：动作名区分「生成」与「找话题」，联系人标签在微信进程里解析。
                // 这三件事都要读设置，统一放到 IO 线程，避免生成前的最后一次主线程读盘。
                val replyScope = ReplyContextScope.forReply(momentsOnly)
                val profileData = withContext(Dispatchers.IO) {
                    val useStyle = styleUsage.includes(replyScope)
                    val useProfile = profileUsage.includes(replyScope)
                    Triple(
                        current.copy(personalStyle = if (useStyle) dev.jev.wechatmood.memory.HostVoiceStyle.read(activity,
                            owner.account, current.talker) else ""),
                        if (useStyle) dev.jev.wechatmood.memory.HostVoiceStyle.readGeneral(activity) else "",
                        dev.jev.wechatmood.usage.UsageScope.host(owner.account, current.talker,
                            if (findTopics) "找话题" else "帮我回").recorder()) to
                        if (useProfile) dev.jev.wechatmood.memory.HostMemory.reply(activity, owner.account, current,
                            includeStyle = useStyle)?.turn else null
                }
                val (readStyled, readGeneralStyle, usageRecorder) = profileData.first
                val routedContext = ReplyContextSwitches.routeReply(styleUsage, profileUsage, replyScope,
                    readStyled.personalStyle, readGeneralStyle, profileData.second)
                val styled = readStyled.copy(personalStyle = routedContext.personalStyle)
                val generalStyle = routedContext.generalStyle
                val profileTurn = routedContext.profile
                val activeMemory = profileTurn?.forReply()
                val memoryFingerprint = activeMemory?.takeIf { it.hasContext }?.fingerprint().orEmpty()
                profileFingerprint = memoryFingerprint
                topicStyleFingerprint = AnalysisCacheKey.digest(styleUsage.wire, profileUsage.wire,
                    styled.personalStyle, generalStyle)
                MoodLog.i("REPLY_CONTEXT scope=${replyScope.wire} styleScopes=${styleUsage.wire} " +
                    "profileScopes=${profileUsage.wire} " +
                    "usedVoiceStyle=${styled.personalStyle.isNotBlank() || generalStyle.isNotBlank()} " +
                    "usedProfile=${activeMemory?.known?.isNotEmpty() == true}")
                if (ModulePrefs.styleUsage != styleUsage || ModulePrefs.profileUsage != profileUsage) {
                    state.text = "用途设置已改变，请重新生成"
                    return@launch
                }
                if (ModulePrefs.momentsLocationEnabled != includeLocation) {
                    state.text = "位置分析设置已改变，请重新生成"
                    return@launch
                }
                if (findTopics && time != null) {
                    val currentTopicKey = topicKey(current, baselineDraft, time.date)
                    if (composition.nextTopic(currentTopicKey)) {
                        failed = false; state.text = ""; reason.visibility = View.GONE
                        renderParts(); revealReply(); remember(); updateNotice(); return@launch
                    }
                }
                val client = ReplyHttpClient(recordUsage = usageRecorder)
                val topics = if (findTopics) client.findTopics(config, styled, baselineDraft, notes, knowledge, relationship,
                    requireNotNull(time), previousTopics, customRelationship, profileTurn) else null
                val suggestion = if (findTopics) null else client.generate(config, styled, baselineDraft, requestDirection, knowledge,
                    previous, focusId, relationship, customRelationship, generalStyle, profileTurn, owner.historyScope)
                val latestProfile = if (profileUsage.includes(replyScope)) withContext(Dispatchers.IO) {
                    dev.jev.wechatmood.memory.HostMemory.reply(activity, owner.account, current,
                        includeStyle = styleUsage.includes(replyScope))?.turn?.forReply()
                        ?.takeIf { it.hasContext }?.fingerprint().orEmpty()
                } else ""
                if (latestProfile != memoryFingerprint) {
                    profileFingerprint = latestProfile
                    failed = true
                    state.text = "联系人档案已更新，请重新生成"
                    return@launch
                }
                val activeConfig = ModulePrefs.replySettings()
                if (!session.accepts(ticket, ownerTalker()) || !ownsDrawer() || !ModulePrefs.canGenerateReply) return@launch
                if (!verifyAccount()) { window.dismiss(); return@launch }
                if (activeConfig.endpoint != config.endpoint || activeConfig.model != config.model || activeConfig.apiKey != config.apiKey || activeConfig.effort != config.effort) {
                    state.text = "配置已改变，请重试"; return@launch
                }
                val accepted = if (topics != null) composition.acceptTopics(current, topics,
                    topicKey(current, baselineDraft, requireNotNull(time).date), focusId)
                    else composition.accept(current, requireNotNull(suggestion), notes, focusId, relationship, customRelationship)
                if (!accepted) return@launch
                candidates = registerCandidates(composition.result)
                snapshot = current
                if (momentsOnly) state.text = ""
                reason.visibility = View.GONE; renderParts()
                state.text = when {
                    suggestion?.imageFallback == true -> "模型不支持图片，已改用朋友圈文字和可见评论生成。"
                    current.momentsMode && current.momentsImageUnavailable -> "部分朋友圈配图未能读取，已使用可读取图片和文字生成评论。"
                    else -> ""
                }
                revealReply()
                remember(); updateNotice()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (session.accepts(ticket, ownerTalker()) && ownsDrawer()) {
                    failed = true
                    state.text = "${if (findTopics) "找话题" else "生成"}失败${if (composition.result == null) "" else " · 保留上次建议"}"
                    state.setTextColor(theme.error)
                    toast(e.message ?: "暂时无法生成，请重试")
                }
            } finally {
                if (session.accepts(ticket, owner.talker) && ownsDrawer()) controls(false)
            }
        }
    }
    fun open(): Boolean {
        if (captured.talker != selectedTalker) return false
        val initialEditor = editor()
        if (!externalContext && remembered == null && initialEditor == null && targetImage == null) { toast("请先切换到文字输入"); return true }
        initialEditor?.let { (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(it.windowToken, 0) }
        snapshot = reference.context
        with(drawer) {
            pageBack = {
                if (reportFullscreen.onBackPressed()) true
                else if (pageHost.navigation.current == ReplyPage.HOME) false
                else if (pageHost.navigation.current == ReplyPage.DETAIL) { showPage(ReplyPage.HISTORY); true }
                else { showPage(ReplyPage.HOME); true }
            }
            window.setOnKeyListener { _, keyCode, event -> reportFullscreen.onBackKey(keyCode, event) }
            drawerScope.launch { ModulePrefs.settingsSnapshots.collect { if (ownsDrawer()) {
                showEffort(); renderAnalysisSettings()
                learning.renderUsageSnapshot()
            } } }
            pageHost.addPage(ReplyPage.HOME, home)
            if (!momentsOnly) {
                pageHost.addPage(ReplyPage.SEARCH, secondaryPage("对话搜索", searchView.root))
                pageHost.addPage(ReplyPage.GROUP_ROLES, secondaryPage("群聊分工图", groupRolesView.root))
                pageHost.addPage(ReplyPage.DATA_TOOLS, secondaryPage("微信数据工具", dataToolsView.root, scrolling = false))
            }
            pageHost.addPage(ReplyPage.MORE, secondaryPage("更多", moreResults))
            reports.mountPages(drawer, prefs)
            if (momentsOnly) reportHeading.setMomentsOnly(true)
            mountHeading(reportHeading)
            onMomentsOptionsChanged = {
                if (ownsDrawer() && !busy) {
                    composition.clearResult()
                    candidates = null
                    failed = false
                    state.text = "评论选项已更新，请重新生成。"
                    state.setTextColor(theme.muted)
                    renderParts(); controls(false)
                }
            }
            momentsTargetPicker.setOnClickListener {
                if (!ownsDrawer() || busy) return@setOnClickListener
                val thumbnails = live.targetImages.map { image ->
                    MomentsScopeDialog.decodeThumbnail(image.dataUri, drawer.dp(108))
                }
                MomentsScopeDialog.show(
                    activity = activity,
                    title = "回复范围",
                    positive = "确定",
                    thumbnails = thumbnails,
                    imageCount = live.momentsImageCount,
                    postImageCount = live.momentsPostImageCount,
                    initialScope = selectedMomentsScope,
                    comments = live.momentsVisibleComments,
                    commentEntries = live.momentsCommentEntries,
                    selectedComment = selectedMomentsComment,
                    showComments = true,
                    showSupplement = false,
                ) { chosenScope, chosenComment, _ ->
                    if (ownsDrawer() && !busy) {
                        setMomentsScope(chosenScope)
                        setMomentsComment(chosenComment)
                    }
                }
            }
            fun bindMomentsLength(button: TextView) {
                button.setOnClickListener {
                    if (!ownsDrawer() || busy) return@setOnClickListener
                    PopupMenu(activity, button).apply {
                    MomentsReplyLength.entries.forEachIndexed { index, length ->
                        menu.add(0, index, index, length.label).isChecked = length == selectedMomentsLength
                    }
                    menu.setGroupCheckable(0, true, true)
                    setOnMenuItemClickListener { item ->
                        MomentsReplyLength.entries.getOrNull(item.itemId)?.let { setMomentsLength(it) }
                        true
                    }
                    }.show()
                }
            }
            bindMomentsLength(momentsLengthPicker)
            bindMomentsLength(moreMomentsLengthPicker)
            fun bindMomentsDensity(button: TextView) {
                button.setOnClickListener {
                    if (!ownsDrawer() || busy) return@setOnClickListener
                    PopupMenu(activity, button).apply {
                    MomentsCandidateDensity.entries.forEachIndexed { index, density ->
                        menu.add(0, index, index, density.label).isChecked = density == momentsDensity
                    }
                    menu.setGroupCheckable(0, true, true)
                    setOnMenuItemClickListener { item ->
                        MomentsCandidateDensity.entries.getOrNull(item.itemId)?.let {
                            setMomentsDensity(it); renderParts(); controls(false)
                        }
                        true
                    }
                    }.show()
                }
            }
            bindMomentsDensity(momentsDensityButton)
            bindMomentsDensity(moreMomentsDensityButton)
            resetMoreButton.setOnClickListener { confirmResetMoreSettings() }
            clearAnalysisCacheButton.setOnClickListener { confirmClearAnalysisCache() }
            clearConversationAnalysisCacheButton.setOnClickListener { confirmClearConversationAnalysisCache() }
            cacheStats.setOnClickListener { refreshAnalysisCache() }
            cacheCapacityButton.setOnClickListener { chooseCacheCapacity() }
            historyCapacityButton.setOnClickListener { chooseHistoryCapacity() }
            cacheClearOlderButton.setOnClickListener { chooseCacheClearOlder() }
            cacheKeepNewestButton.setOnClickListener { chooseCacheKeepNewest() }
            cacheClearNewestButton.setOnClickListener { chooseCacheClearNewest() }
            copyDiagnosticsButton.setOnClickListener { copyDiagnostics() }
            exportDiagnosticsButton.setOnClickListener { exportDiagnostics() }
            conversationSearch.setOnClickListener {
                if (ownsDrawer() && !busy) showPage(ReplyPage.SEARCH)
            }
            dataToolsEntry.setOnClickListener {
                if (ownsDrawer() && !busy && !momentsOnly) showPage(ReplyPage.DATA_TOOLS)
            }
            bindAnalysisSettings()
            groupRolesView.setReader { range, topics ->
                if (ownsDrawer() && pageHost.navigation.current == ReplyPage.GROUP_ROLES)
                    readGroupRoles(range, topics)
            }
            groupRolesEntry.visibility = if (group) View.VISIBLE else View.GONE
            groupRolesEntry.setOnClickListener {
                if (group && ownsDrawer() && !busy) {
                    showPage(ReplyPage.GROUP_ROLES)
                    readGroupRoles(groupRolesView.selectedRange(), groupRolesView.includesTopics())
                }
            }
            memoryTimeline.setOnClickListener {
                if (ownsDrawer() && !busy) dev.jev.wechatmood.timeline.MemoryTimelineDialog(
                    activity, owner, drawerScope, ::ownsDrawer).show()
            }
            knowledgePicker.button.setOnClickListener {
                if (!ownsDrawer()) return@setOnClickListener
                if (knowledgeMode == null) { loadKnowledge(); return@setOnClickListener }
                PopupMenu(activity, knowledgePicker.button).apply {
                    ReplyKnowledgeMode.entries.forEach { mode ->
                        menu.add(0, mode.id, mode.id, mode.option).isChecked = mode == knowledgeMode
                    }
                    menu.setGroupCheckable(0, true, true)
                    setOnMenuItemClickListener { item ->
                        if (ownsDrawer()) ReplyKnowledgeMode.parse(item.itemId)?.let { loadKnowledge(it) }
                        true
                    }
                }.show()
            }
    
            bindEffortButton(effortButton, effortControl, { showEffort() }, "思考强度保存失败，请重新选择后重试")
            bindEffortButton(moreReplyEffortButton, moreEffortControl, { showEffort() }, "思考强度保存失败，请重新选择后重试")
            bindEffortButton(analysisEffortButton, analysisEffortControl, { showEffort() }, "分析档位保存失败，请重新选择后重试")
            bindEffortButton(memoryEffortButton, memoryEffortControl, { showEffort() }, "整理档位保存失败，请重新选择后重试")
            variantButton.setOnClickListener {
                PopupMenu(activity, variantButton).apply {
                    listOf(1, 2, 3, 5).forEach { count ->
                        menu.add(0, count, count, count.toString() + " 条").isChecked = count == variantCount()
                    }
                    menu.setGroupCheckable(0, true, true)
                    setOnMenuItemClickListener { item ->
                        prefs.edit().putInt(ReplySettings.KEY_VARIANT_COUNT, item.itemId).apply()
                        dev.jev.wechatmood.core.ModulePrefs.reload(force = true)
                        variantButton.text = pickerLabel(variantsLabel())
                        refreshUsageEstimate()
                        true
                    }
                    show()
                }
            }
            onCopy {
                composition.selectedText?.let { text ->
                    (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("言外回复建议", text))
                    runCatching {
                        clearDraftWatcher()
                        if (!learning.isCapturing(LearningTrack.STYLE) || !ModulePrefs.conversationLearning || !ownsDrawer()) return@runCatching
                        val watcher = candidates?.watchCopy(text) ?: return@runCatching
                        val input = editor() ?: return@runCatching
                        input.addTextChangedListener(watcher)
                        watchDraft { input.removeTextChangedListener(watcher) }
                    }
                    toast(if (momentsOnly) "已复制第 ${composition.selectedPart + 1} 条，请粘贴到朋友圈评论框发送"
                        else "已复制第 ${composition.selectedPart + 1} 条，请自行粘贴发送")
                }
            }
            phraseLibraryButton.setOnClickListener { openPhraseLibrary() }
            savePhraseButton.setOnClickListener { savePhraseDialog() }
            roleToggle.setOnClickListener {
                if (!ownsDrawer() || busy) return@setOnClickListener
                val expand = !roleExpanded
                collapseEditors(); roleExpanded = expand; controls(false)
            }
            instructionToggle.setOnClickListener {
                if (!ownsDrawer() || busy) return@setOnClickListener
                val expand = !instructionExpanded
                collapseEditors(); instructionExpanded = expand; controls(false)
            }
            clearResults.setOnClickListener {
                if (!ownsDrawer() || applyingRole || identitySaving) return@setOnClickListener
                session.cancel()
                job?.cancel()
                composition.clearResult()
                candidates = null
                if (!momentsOnly) history.forget(selectedTalker, owner.historyScope)
                failed = false
                findingTopics = false
                state.text = ""
                state.setTextColor(theme.muted)
                renderParts()
                controls(false)
                scroll.smoothScrollTo(0, 0)
            }
            saveIdentityButton.setOnClickListener {
                if (!ownsDrawer() || busy || group) return@setOnClickListener
                if (!composition.hasValidRelationship) { customRole.requestFocus(); toast("请先填写对方身份"); return@setOnClickListener }
                if (owner.key == null) { toast("账号或联系人尚未确认，请重新打开后保存"); return@setOnClickListener }
                val identityValue = ReplyIdentitySetting(composition.relationship, composition.customRelationship,
                    selectedIdentity.roleId, selectedIdentity.roleRevision)
                val backgroundText = identityBackground.text.toString()
                ++saveRevision
                savingRole = true
                identitySaving = true; controls(false)
                scope.launch {
                    try {
                        check(verifyAccount()) { "当前聊天或账号已变化" }
                        val saved = ReplyIdentityBridge.saveRole(activity, owner, identityValue, backgroundText,
                            ::ownerAccountNow)
                        if (current() === this@ReplyDrawerController && generation == ModulePrefs.analysisSettings()?.generation &&
                            owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), ownerTalker())) {
                            rolesRevision = saved.catalogRevision
                        }
                        if (ownsDrawer()) {
                            selectedIdentity = saved.identity
                            composition.background = saved.background
                            collapseEditors()
                            renderParts(); toast("角色和背景已保存")
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { if (ownsDrawer()) toast("身份或背景保存失败，请重试") }
                    finally {
                        savingRole = false
                        identitySaving = false
                        if (ownsDrawer()) controls(false) else if (current() === this@ReplyDrawerController) onInvalidated()
                    }
                }
            }
            saveInstructionButton.setOnClickListener { persistInstruction(clear = false) }
            clearInstructionButton.setOnClickListener {
                if (!ownsDrawer() || busy || instructionClearDialog?.isShowing == true) return@setOnClickListener
                if (instructionDraft.hasContent) {
                    instructionClearDialog = AppDialog.builder(activity, destructive = true)
                        .setTitle("清空本次补充？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("清空") { _, _ -> persistInstruction(clear = true) }
                        .show()
                } else persistInstruction(clear = true)
            }
            identityBackground.doAfterTextChanged { if (ownsDrawer()) controls(busy) }
            customRole.doAfterTextChanged { text ->
                if (applyingRole || !ownsDrawer()) return@doAfterTextChanged
                composition.customRelationship = text?.toString().orEmpty()
                failed = false; renderParts(); controls(busy)
            }
            rolePicker.setOnClickListener {
                if (!roleMenuLoading && !busy && ownsDrawer()) {
                    roleMenuLoading = true
                    scope.launch {
                        try {
                            val saved = if (group || owner.key == null) emptyList() else ReplyIdentityBridge.roles(activity)
                            if (ownsDrawer() && !busy) showRoleMenu(saved, libraryAvailable = !group && owner.key != null)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { if (ownsDrawer()) { toast("角色库暂时不可用，请稍后重试"); showRoleMenu(emptyList()) } }
                        finally { roleMenuLoading = false }
                    }
                }
            }
            historyPicker.setOnClickListener {
                PopupMenu(activity, historyPicker).apply {
                    ReplyHistorySelection.OPTIONS.forEach { limit ->
                        menu.add(0, limit, limit, "最近 $limit 条消息").isChecked = limit == composition.historyLimit
                    }
                    menu.add(0, -1, 101, "自定义…").isChecked = composition.historyLimit !in ReplyHistorySelection.OPTIONS
                    menu.setGroupCheckable(0, true, true)
                    reference.context?.let { menu.add(1, 1, 102, "查看已读取的 ${it.messages.size} 条消息") }
                    menu.add(1, 2, 103, "重新读取")
                    setOnMenuItemClickListener { item ->
                        if (ownsDrawer() && !busy) when {
                            item.groupId == 1 && item.itemId == 1 -> reference.context?.let(showEvidence)
                            item.groupId == 1 && item.itemId == 2 -> prepareHistory(composition.historyLimit)
                            item.itemId == -1 -> {
                                limitDialog?.dismiss()
                                limitDialog = messageCountDialog(activity, "自定义参考条数", ReplyContext.MAX_MESSAGES,
                                    composition.historyLimit) { if (ownsDrawer()) selectHistory(it) }
                            }
                            else -> selectHistory(item.itemId)
                        }
                        true
                    }
                }.show()
            }
            focusBeforePicker.setOnClickListener { showFocusRangeMenu(focusBeforePicker, before = true) }
            focusAfterPicker.setOnClickListener { showFocusRangeMenu(focusAfterPicker, before = false) }
            generateButton.setOnClickListener {
                generate(instruction.text.toString().ifBlank { if (composition.canUse) "换一种自然表达，不要重复上一组建议" else "" })
            }
            topicButton.setOnClickListener { generate(findTopics = true) }
            instruction.doAfterTextChanged { s ->
                instructionDraft.text = s?.toString().orEmpty()
                controls(busy)
            }
            shorter.setOnClickListener { generate(instruction.text.toString() + "\n保持原意，更简短一点") }
            stale.setOnClickListener { prepareHistory(composition.historyLimit) }
            renderParts(); controls(false)
            window.setContentView(windowContent, ViewGroup.LayoutParams(-1, -1))
            window.setOnDismissListener { close() }
            window.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent); setGravity(Gravity.BOTTOM)
                decorView.setPadding(0, 0, 0, 0)
                WindowCompat.setDecorFitsSystemWindows(this, false)
                clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
                }
                @Suppress("DEPRECATION")
                navigationBarColor = Color.TRANSPARENT
                if (Build.VERSION.SDK_INT >= 29) isNavigationBarContrastEnforced = false
                WindowCompat.getInsetsController(this, decorView).show(WindowInsetsCompat.Type.systemBars())
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            }
            ViewCompat.setOnApplyWindowInsetsListener(body) { _, insets ->
                val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
                val reason = if (lastImeVisible != null && lastImeVisible != imeVisible) ReplyDrawerHeightReason.IME
                    else if (window.isShowing) ReplyDrawerHeightReason.OTHER else ReplyDrawerHeightReason.OPEN
                lastImeVisible = imeVisible
                if (reason == ReplyDrawerHeightReason.IME) homePager.cancelPageTransition()
                if (window.isShowing) requestWindowFit(insets, reason, animate = reason != ReplyDrawerHeightReason.IME)
                else logOpenFitAfterInsets(fitWindow(insets, reason = reason, allowAnimation = false))
                WindowInsetsCompat.CONSUMED
            }
            activity.window.decorView.addOnLayoutChangeListener(hostLayoutListener)
            body.addOnLayoutChangeListener(bodyLayoutListener)
            loadKnowledge()
            body.requestFocus()
            updateNotice()
            if (reference.context == null && canGenerate()) prepareHistory(composition.historyLimit)
            val attrsBeforeOpen = window.window?.attributes?.height ?: 0
            val openFit = fitWindow(reason = ReplyDrawerHeightReason.OPEN)
            if (openFit != null) pendingOpenFitDiagnostic = PendingOpenFitDiagnostic(attrsBeforeOpen, openFit)
            openingFit.begin(SystemClock.uptimeMillis())
            window.show()
            window.window?.let(drawer::bindPanelWindow)
            openingPreDraw = androidx.core.view.OneShotPreDrawListener.add(drawer.body) {
                openingPreDraw = null
                openingFit.firstLayout()
                scheduleOpeningFitCheck()
            }
            ViewCompat.requestApplyInsets(body)
            reports.watch(reportHeading)
            requestWindowFit(reason = ReplyDrawerHeightReason.OPEN, animate = false)
            learning.bind()
        }
        return true
    }
    fun dismiss() {
        if (window.isShowing) window.dismiss() else close()
    }
    private fun canGenerate() = ModulePrefs.canGenerateReply
    private fun searchMessages(form: SearchForm, cursor: SearchCursor?) {
        if (!ownsDrawer()) { window.dismiss(); return }
        if (searchAnswerJob?.isActive == true) { Toast.makeText(activity, "模型问答正在使用这组证据", Toast.LENGTH_SHORT).show(); return }
        val loaded = runCatching { MessageSniffer.replyContext(requireBottom = false) }.getOrElse {
            searchView.fail(it.message ?: "无法读取当前会话"); return
        }
        if (loaded.talker != selectedTalker) { window.dismiss(); return }
        searchJob?.cancel()
        searchView.setSearchStatus("正在核对当前账号并搜索…")
        searchJob = drawerScope.launch {
            try {
                if (!verifyAccount()) { window.dismiss(); return@launch }
                val page = withContext(Dispatchers.IO) {
                    val reader = if (cursor == null) ReplyDatabaseHistory.conversationSearchReader(loaded)
                        ?: error("微信数据库未能与当前会话核对，请重新进入聊天后重试")
                    else searchReader ?: error("搜索会话已结束，请重新搜索")
                    if (cursor == null) searchReader = reader
                    check(reader.scope.account == owner.account && reader.scope.talker == selectedTalker) { "账号或会话已变化，请重新搜索" }
                    val request = form.request(reader.scope)
                    val prior = searchRequest
                    if (cursor != null) check(prior == request) { "搜索条件已变化，请重新搜索" }
                    request to reader.search(request, cursor) { coroutineContext.ensureActive() }
                }
                if (!ownsDrawer() || !verifyAccount()) { window.dismiss(); return@launch }
                searchRequest = page.first
                searchView.showPage(page.second, cursor != null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (ownsDrawer()) searchView.fail(e.message ?: "聊天搜索失败，请重试") }
        }
    }

    private fun readGroupRoles(range: ReportRange, includeTopics: Boolean) {
        if (!group || busy || !ownsDrawer() || drawer.pageHost.navigation.current != ReplyPage.GROUP_ROLES) return
        val anchor = runCatching { MessageSniffer.reportAnchor(selectedTalker) }.getOrElse {
            groupRolesView.fail(it.message ?: "无法确认当前群聊")
            return
        }
        groupRolesJob?.cancel()
        groupRolesView.loading()
        groupRolesJob = drawerScope.launch {
            try {
                if (!verifyAccount()) { window.dismiss(); return@launch }
                val history = withContext(Dispatchers.IO) { ReplyDatabaseHistory.reportHistory(anchor) }
                check(history.account == owner.account && history.talker == selectedTalker) {
                    "账号或群聊已变化，请重新打开分工图"
                }
                val active = coroutineContext
                val roles = withContext(Dispatchers.IO) {
                    history.groupRoles(range, includeTopics) { active.ensureActive() }
                }
                if (!ownsDrawer() || !verifyAccount()) { window.dismiss(); return@launch }
                groupRolesView.show(roles)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (ownsDrawer()) groupRolesView.fail(e.message ?: "读取群聊记录失败，请重试")
            }
        }
    }

    private fun confirmSearchAnswer(form: SearchForm, hits: List<SearchHit>) {
        if (!ownsDrawer()) { window.dismiss(); return }
        val request = searchRequest
        if (request == null || request.text != form.text || request.scope.account != owner.account ||
            request.scope.talker != selectedTalker || hits.any { it.scope != request.scope }) {
            searchView.showMessage("搜索结果已过期，请重新搜索"); return
        }
        val bundle = runCatching { ConversationSearchQa.bundle(request.text, hits) }.getOrElse {
            searchView.showMessage(it.message ?: "没有可供问答的消息"); return
        }
        val config = ModulePrefs.replySettings()
        if (!config.isConfigured) { configure(); return }
        val confirmation = AppDialog.builder(activity).setTitle("将发送少量聊天证据给模型")
            .setMessage("模型：${config.model}\n问题：${bundle.question}\n片段数：${bundle.snippets.size} · 共 ${bundle.characterCount} 字\n\n" +
                "以下片段和时间、发言人标签会发送给已配置的回复模型；不会发送整库或其它会话。请核对内容：\n\n${bundle.preview()}")
            .setNegativeButton("取消", null)
            .setPositiveButton("发送这些片段") { _, _ -> askSearchAnswer(config, bundle) }
            .create()
        confirmation.show()
    }

    private fun askSearchAnswer(config: ReplySettings, bundle: SearchEvidenceBundle) {
        if (!ownsDrawer() || searchAnswerJob?.isActive == true) return
        searchView.setModelBusy(true)
        searchAnswerJob = drawerScope.launch {
            try {
                if (!verifyAccount()) { window.dismiss(); return@launch }
                val current = ModulePrefs.replySettings()
                check(current.endpoint == config.endpoint && current.model == config.model && current.apiKey == config.apiKey) {
                    "模型配置已改变，请重新核对后发送"
                }
                val recorder = withContext(Dispatchers.IO) { ConversationSearchQa.usageRecorder(bundle.snippets.first().hit) }
                val answer = ConversationSearchQa.ask(config, bundle, recorder)
                ensureActive()
                if (!ownsDrawer() || !verifyAccount()) { window.dismiss(); return@launch }
                searchView.showAnswer(answer)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (ownsDrawer()) searchView.fail(e.message ?: "证据问答失败，请重试") }
            finally { if (ownsDrawer()) searchView.setModelBusy(false) }
        }
    }

    private fun showSearchOriginal(request: SearchRequest, hit: SearchHit) {
        if (!ownsDrawer() || request != searchRequest || hit.scope != request.scope) {
            searchView.showMessage("该消息已过期，请重新搜索"); return
        }
        val reader = searchReader ?: run { searchView.showMessage("搜索会话已结束，请重新搜索"); return }
        drawerScope.launch {
            try {
                if (!verifyAccount()) { window.dismiss(); return@launch }
                val evidence = withContext(Dispatchers.IO) { reader.original(request, hit) { coroutineContext.ensureActive() } }
                if (!ownsDrawer() || !verifyAccount()) { window.dismiss(); return@launch }
                val text = evidence.messages.joinToString("\n\n────────\n\n") { item ->
                    val marker = if (item.message.id == hit.message.id) "【命中原文】\n" else ""
                    "$marker${item.message.speaker} · ${ReplyProtocol.formatTime(item.message.time)} · #${item.message.id}\n" +
                        item.message.text.take(1200) + if (item.message.text.length > 1200) "…（显示前 1,200 字）" else ""
                }
                AppDialog.builder(activity).setTitle("微信原文 · #${hit.message.id}")
                    .setMessage(text.ifBlank { hit.message.text.take(1200) })
                    .setNegativeButton("关闭", null)
                    .setPositiveButton("定位到微信") { _, _ -> jumpToSearchHit(hit) }
                    .show()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (ownsDrawer()) searchView.showMessage(e.message ?: "原消息暂不可读，请重新搜索") }
        }
    }

    private fun jumpToSearchHit(hit: SearchHit) {
        if (!ownsDrawer() || hit.scope.account != owner.account || hit.scope.talker != selectedTalker) {
            searchView.showMessage("当前账号或会话已变化，无法定位"); return
        }
        drawerScope.launch {
            if (!verifyAccount()) { searchView.showMessage("当前会话核对失败，无法定位"); return@launch }
            MessageSniffer.jumpToSearchHit(hit) { found ->
                if (ownsDrawer()) searchView.showMessage(if (found) "已定位到微信原消息" else
                    "微信列表暂未加载该条位置。原文时间：${ReplyProtocol.formatTime(hit.message.time)} · 消息 #${hit.message.id}")
            }
        }
    }

    private fun sendSelectedReply() {
        if (momentsOnly || sendingReply || !ownsDrawer() || generating || reference.loading || !composition.canUse) return
        val text = composition.selectedText?.takeIf(String::isNotBlank) ?: return
        val target = ownerTalker().takeIf { it == selectedTalker } ?: run {
            toast("当前会话已变化，请关闭抽屉后重试")
            return
        }
        sendingReply = true
        drawer.controls(false)
        drawerScope.launch {
            val result = if (ownsDrawer() && ownerTalker() == target && window.isShowing) {
                writeActions.sendText(target, text)
            } else {
                return@launch
            }
            if (!ownsDrawer() || ownerTalker() != target || !window.isShowing) return@launch
            sendingReply = false
            drawer.controls(false)
            toast(if (result.ok) "已发送" else "发送失败：${result.message}")
        }
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    private fun close() = with(drawer) {
        if (tasks.closed) return
        releasePanelBackdrop()
        openingFit.end()
        openingPreDraw?.removeListener()
        openingPreDraw = null
        drawer.body.removeCallbacks(finishOpeningFit)
        cancelHomeTransitionPreparation()
        reportFullscreen.close()
        fullscreenWindow?.restore()
        cancelWindowHeightAnimation()
        activity.window.decorView.removeOnLayoutChangeListener(hostLayoutListener)
        drawer.body.removeOnLayoutChangeListener(bodyLayoutListener)
        drawer.body.removeCallbacks(fitAfterContentLayout)
        drawer.homePager.onTransitionSettled = null
        drawer.homePager.onTransitionFrame = null
        drawer.homePager.onTransitionPreparing = null
        drawer.homePager.onTransitionPreparationCancelled = null
        drawer.homePager.onTransitionCancelled = null
        drawer.onUserInteraction = null
        drawer.onContentHeightChanged = null
        contentFitPosted = false
        fitRequests.clear()
        pendingFitInsets = null
        ViewCompat.setOnApplyWindowInsetsListener(body, null)
        remember()
        tasks.close()
        searchReader = null
        searchRequest = null
        searchJob = null
        searchAnswerJob = null
        groupRolesJob?.cancel(); groupRolesJob = null
        if (dataToolsViewLazy.isInitialized()) dataToolsView.dispose()
        job?.cancel(); historyJob?.cancel(); reference.cancel(); session.cancel()
        reports.close()
        cacheDialog?.dismiss(); cacheDialog = null
        limitDialog?.dismiss(); instructionClearDialog?.dismiss(); learning.close()
        progress.showLoading(null)
        onDismiss(this@ReplyDrawerController)
    }
    fun updateNotice() {
        if (externalContext) return
        val captured = snapshot ?: return
        val latest = MessageSniffer.replyBoundary() ?: return
        drawer.stale.visibility = if (latest != captured.latestLoadedId && captured.messages.none { it.id == latest }) View.VISIBLE else View.GONE
    }
}

/** Child cancellation never cancels explicit saves owned by the host scope. */
internal class ReplyDrawerTasks(parent: CoroutineScope) {
    val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    var closed = false
        private set
    fun active(owns: () -> Boolean) = !closed && owns()
    fun close() { closed = true; scope.cancel() }
}
