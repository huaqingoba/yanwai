package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.view.View
import android.widget.TextView
import dev.jev.wechatmood.reply.ReplyIdentityOwner
import dev.jev.wechatmood.report.ReportHistoryDialog
import dev.jev.wechatmood.report.ReportPanel
import dev.jev.wechatmood.report.ReportRange
import dev.jev.wechatmood.report.ReportRangeDialog
import dev.jev.wechatmood.report.ReportSkin
import kotlinx.coroutines.CoroutineScope

internal enum class ReplyDrawerReportEvent { REPORT, HISTORY, LATEST }
internal typealias ReplyDrawerReportsFactory = (CoroutineScope, () -> Boolean, () -> Boolean, (ReplyPage) -> Unit) -> ReplyDrawerReportNavigation

/** Activity boundary for the existing embedded report pages. Widgets only emit navigation events. */
internal class ReplyDrawerReportNavigation(private val activity: Activity, private val owner: ReplyIdentityOwner,
    private val drawerScope: CoroutineScope, private val ownsDrawer: () -> Boolean,
    visible: () -> Boolean, private val showPage: (ReplyPage) -> Unit) {
    private var reportDialog: AlertDialog? = null
    private var detailWidth: (Boolean) -> Unit = {}
    private var bindFullscreen: (TextView) -> Unit = {}
    private var bindToolbar: (View) -> Unit = {}
    private var detailPresentation: (ReportSkin, Int) -> Unit = { _, _ -> }
    private var releaseFullscreen: () -> Unit = {}
    private val reportPanel = ReportPanel(activity, owner.talker, owner.account, drawerScope, visible)
    private val temperature = dev.jev.wechatmood.report.TemperatureReportAction(activity, owner.talker, owner.account, drawerScope, visible)
    private val reportHistory = ReportHistoryDialog(activity, owner.talker, drawerScope,
        onDetail = { showPage(ReplyPage.DETAIL) }, latestId = { reportPanel.latestId },
        onRegenerate = ::regenerate, onBackToList = { showPage(ReplyPage.HISTORY) },
        onBackHome = { showPage(ReplyPage.HOME) }, onDetailWidth = { detailWidth(it) },
        onFullscreenAction = { bindFullscreen(it) }, onDetailToolbar = { bindToolbar(it) },
        onDetailPresentation = { skin, background -> detailPresentation(skin, background) },
        onReleaseDetail = { releaseFullscreen() }, visible = visible)
    private fun regenerate(message: String) {
        reportPanel.readFailed(message)
        showPage(ReplyPage.REPORT)
    }
    private fun reportRange(range: ReportRange, onSelected: (ReportRange) -> Unit) {
        if (!ownsDrawer() || reportDialog?.isShowing == true) return
        reportDialog = ReportRangeDialog(activity, owner.talker, drawerScope).show(range, onSelected)
    }
    fun mountPages(drawer: ReplyDrawerView, prefs: SharedPreferences) = with(drawer) {
        reportHistory.onContentHeightChanged = {
            if (pageHost.navigation.current == ReplyPage.HISTORY) onContentHeightChanged?.invoke()
        }
        detailWidth = ::setReportDetailWidth
        bindFullscreen = ::bindReportFullscreen
        bindToolbar = ::bindReportToolbar
        detailPresentation = ::setReportPresentation
        bindReportSafeInsets(reportHistory::setSafeInsets)
        releaseFullscreen = ::releaseReportFullscreen
        pageHost.addPage(ReplyPage.REPORT, secondaryPage("报告", reportPanel.content(
            ReportRangeDialog.savedRange(prefs), ::reportRange, { handle(ReplyDrawerReportEvent.LATEST) }, temperature::run)))
        pageHost.addPage(ReplyPage.HISTORY, reportHistory.content)
        pageHost.addPage(ReplyPage.DETAIL, reportHistory.detail)
    }
    fun handle(event: ReplyDrawerReportEvent) {
        when (event) {
            ReplyDrawerReportEvent.REPORT -> showPage(ReplyPage.REPORT)
            ReplyDrawerReportEvent.HISTORY -> openReportHistory()
            ReplyDrawerReportEvent.LATEST -> reportHistory.openLatest()
        }
    }
    fun watch(reportHeading: ReplyReportHeading) {
        reportPanel.watch(reportHeading) { reportHeading.showStatus(it.getString("phase"), it.getBoolean("unread"), it.getString("detail"), reportPanel.busy) }
    }
    private fun openReportHistory() {
        if (!ownsDrawer()) return
        reportHistory.show()
        showPage(ReplyPage.HISTORY)
    }
    fun close() { reportDialog?.dismiss(); reportHistory.dismiss(); reportPanel.dismiss(); temperature.close() }
}
