package dev.jev.wechatmood.report

import android.app.Activity
import android.app.AlertDialog
import android.database.ContentObserver
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.Insets
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.xposed.WebViewPackageIdHook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * List and detail remain drawer children; the drawer owns its collapsible shared heading.
 * @param onBackToList returns from normal or failed detail to the retained history list.
 * @param onBackHome returns from the history list to the drawer home.
 */
internal class ReportHistoryDialog(private val activity: Activity, private val talker: String,
    parent: CoroutineScope, private val onDetail: () -> Unit,
    private val latestId: () -> ReportId? = { null }, private val onRegenerate: (String) -> Unit = {},
    private val onBackToList: () -> Unit,
    private val onBackHome: () -> Unit,
    private val onDetailWidth: (Boolean) -> Unit = {},
    private val onFullscreenAction: (TextView) -> Unit = {},
    private val onDetailToolbar: (View) -> Unit = {},
    private val onDetailPresentation: (ReportSkin, Int) -> Unit = { _, _ -> },
    private val onReleaseDetail: () -> Unit = {},
    private val visible: () -> Boolean) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val style = AppDialog(activity)
    private val theme = style.theme
    private val rows = Rows()
    var onContentHeightChanged: (() -> Unit)? = null
    private var confirmation: AlertDialog? = null
    private var skinPicker: AlertDialog? = null
    private var savePicker: AlertDialog? = null
    private var refresh: Job? = null
    private var pageJob: Job? = null
    private var web: WebView? = null
    private val htmlSafeArea = ReportWebSafeArea { web }
    fun setSafeInsets(safe: Insets) { htmlSafeArea.applyInsets(safe.top, safe.bottom) }
    private var imageCapture: ReportImageCapture? = null
    private var pageId: ReportId? = null
    private var markLoadedPage: () -> Unit = {}
    private var refreshPage: () -> Unit = {}
    private var all = false
    private var registered = false
    private val status = theme.label("正在读取报告…", 14f)
    val detail = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val local = theme.action("本对话") { selectScope(false) }
    private val everyone = theme.action("全部") { selectScope(true) }
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { scope.launch { reload() } }
    }

    private val listContent = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val filters = LinearLayout(activity)
        listOf(local, everyone, theme.action("刷新") { reload() }).forEachIndexed { index, button ->
            button.textSize = 13f
            button.minHeight = theme.dp(38)
            filters.addView(button, LinearLayout.LayoutParams(0, theme.dp(38), 1f).apply {
                if (index > 0) marginStart = theme.dp(4)
            })
        }
        addView(filters)
        val list = object : ListView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val height = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.heightPixels.coerceAtLeast(1),
                        View.MeasureSpec.AT_MOST) else heightMeasureSpec
                super.onMeasure(widthMeasureSpec, height)
            }
        }.apply {
            adapter = rows
            dividerHeight = theme.dp(6)
            setOnItemClickListener { _, _, position, _ ->
                runCatching { open(rows.getItem(position), all) }.onFailure(::showReadFailure)
            }
            setOnItemLongClickListener { _, _, position, _ ->
                runCatching { confirmDelete(rows.getItem(position), all) }.onFailure { showError("删除操作暂时不可用，请重试") }
                true
            }
        }
        val area = FrameLayout(activity).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(status, FrameLayout.LayoutParams(-1, -2))
        }
        list.emptyView = status
        addView(area, LinearLayout.LayoutParams(-1, -2, 1f).apply { topMargin = theme.dp(6) })
    }

    val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(theme.action("‹ 返回", quiet = true, onClick = onBackHome).apply {
                textSize = 13f; minHeight = theme.dp(38); contentDescription = "返回主页"
            }, LinearLayout.LayoutParams(-2, theme.dp(38)))
            addView(theme.label("历史", 14f, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = theme.dp(6) })
        })
        addView(listContent, LinearLayout.LayoutParams(-1, -2, 1f).apply { topMargin = theme.dp(6) })
    }

    fun show() {
        if (!registered) registered = runCatching {
            activity.contentResolver.registerContentObserver(ReportJobBridge.changes, false, observer)
        }.isSuccess
        selectScope(all)
    }

    private fun selectScope(value: Boolean) {
        all = value
        local.isSelected = !all
        everyone.isSelected = all
        local.setTextColor(if (!all) theme.accent else theme.muted)
        everyone.setTextColor(if (all) theme.accent else theme.muted)
        rows.replace(emptyList())
        status.text = "正在读取报告…"
        reload()
    }

    private fun reload() {
        refresh?.cancel()
        val requestedAll = all
        refresh = scope.launch {
            try {
                val reports = withContext(Dispatchers.IO) { ReportHistoryBridge.list(activity, talker, requestedAll) }
                if (!visible() || requestedAll != all) return@launch
                rows.replace(reports)
                status.text = if (all) "还没有保存的报告。" else "这个对话还没有生成过报告。可在报告页生成。"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status.text = "历史报告读取失败，可点「刷新」重试。" }
        }
    }

    fun openLatest() {
        scope.launch {
            try {
                val id = latestId()
                val latest = withContext(Dispatchers.IO) {
                    if (id == null) ReportHistoryBridge.list(activity, talker).firstOrNull()
                    else ReportHistoryBridge.entry(activity, talker, id)
                }
                if (!visible()) return@launch
                if (latest == null) showReadFailure(ReportReadException(ReportReadProblem.MISSING)) else open(latest, false)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (visible()) showReadFailure(e) }
        }
    }

    private fun showReadFailure(error: Throwable) {
        MoodLog.e("REPORT_READ_FAILED stage=viewer", error)
        if (!visible()) return
        releasePage()
        addFailureHeading()
        val message = ReportReading.message(error)
        detail.addView(theme.label(message, 14f))
        detail.addView(theme.action("重新生成") { onRegenerate(message) })
        onDetail()
    }

    @Suppress("DEPRECATION")
    private fun open(report: ReportHistoryEntry, fromAll: Boolean) {
        if (!visible()) return
        if (pageId == report.id && web != null) {
            onDetail()
            refreshPage()
            detail.post { markLoadedPage() }
            return
        }
        releasePage()
        pageId = report.id
        if (!WebViewPackageIdHook.webViewHookReady) {
            MoodLog.i("REPORT_WEBVIEW_CREATE stage=deferred host=wechat ready=false id=${report.id.stamp}")
            showWebViewFailure(report, fromAll, IllegalStateException("Report WebView hook is not ready"))
            return
        }
        MoodLog.i("REPORT_WEBVIEW_CREATE stage=before host=wechat id=${report.id.stamp}")
        val currentWeb = runCatching {
            WebViewPackageIdHook.creatingReportWebView {
                ReportImageCapture.prepareWebView()
                WebView(activity).also { web = it }.apply {
                    setBackgroundColor(theme.dialogSurface)
                    setPadding(0, 0, 0, 0)
                    scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
                    settings.apply {
                        javaScriptEnabled = true
                        allowContentAccess = false
                        allowFileAccess = false
                        allowFileAccessFromFileURLs = false
                        allowUniversalAccessFromFileURLs = false
                        blockNetworkLoads = true
                        if (android.os.Build.VERSION.SDK_INT >= 33) isAlgorithmicDarkeningAllowed = false
                        else if (android.os.Build.VERSION.SDK_INT >= 29) forceDark = android.webkit.WebSettings.FORCE_DARK_OFF
                    }
                }
            }
        }.getOrElse { error ->
            MoodLog.i("REPORT_WEBVIEW_CREATE stage=after host=wechat result=failed id=${report.id.stamp}")
            showWebViewFailure(report, fromAll, error)
            return
        }
        MoodLog.i("REPORT_WEBVIEW_CREATE stage=after host=wechat result=ok id=${report.id.stamp}")
        val loading = theme.label("正在打开报告…", 14f)
        val regenerate = detailAction("重新生成") { onRegenerate(loading.text.toString()) }.apply { visibility = View.GONE }
        val back = detailAction("‹ 返回", click = ::backToList)
        val title = theme.label(report.title, 13f).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            isAccessibilityHeading = true
        }
        val save = detailAction("保存", primary = true) {}.apply { isEnabled = false }
        val skin = detailAction("样式") {}.apply {
            isEnabled = false
            if (report.wrapped) visibility = View.GONE
        }
        val fullscreen = detailAction("全屏") {}
        onFullscreenAction(fullscreen)
        var selectedSkin: ReportSkin? = null
        var pageRevision = 0
        var saving = false
        var loadingPage = false
        var imageBackground = theme.dialogSurface
        fun updateSaveActions() {
            if (web !== currentWeb) return
            save.isEnabled = selectedSkin != null && imageCapture?.isReady == true && !loadingPage && !saving
            skin.isEnabled = selectedSkin != null && !loadingPage && !saving
        }
        val capture = ReportImageCapture(currentWeb, ::updateSaveActions)
        imageCapture = capture
        val heading = ReportDetailToolbar(activity, theme, back, title, skin, save, fullscreen)
        onDetailToolbar(heading)
        detail.addView(heading, LinearLayout.LayoutParams(-1, -2))
        val area = FrameLayout(activity).apply {
            addView(currentWeb, FrameLayout.LayoutParams(-1, -1))
            addView(loading, FrameLayout.LayoutParams(-1, -2))
        }
        detail.addView(area, LinearLayout.LayoutParams(-1, 0, 1f))
        detail.addView(regenerate)
        val readState = ReportPageReadState()
        markLoadedPage = {
            if (web === currentWeb && visible() && readState.markIfVisible(currentWeb.isShown)) {
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching { ReportHistoryBridge.markRead(activity, talker, report.id, fromAll) }.isSuccess
                    }
                    if (!saved) readState.retry()
                }
            }
        }
        currentWeb.webViewClient = ReportWebContent.client(
            onFinished = {
                if (web === currentWeb) {
                    htmlSafeArea.onPageFinished()
                    capture.onPageFinished()
                    readState.finish(success = true)
                    markLoadedPage()
                }
            },
            onFailure = {
                if (web === currentWeb) {
                    capture.invalidate()
                    readState.finish(success = false)
                    pageId = null
                    currentWeb.visibility = View.GONE
                    loading.text = "报告显示失败，请从历史列表重新打开。"
                    loading.visibility = View.VISIBLE
                    regenerate.visibility = View.VISIBLE
                }
            }
        )
        fun saveSelected(format: ReportSaveFormat, exportedSkin: ReportSkin) {
            if (web !== currentWeb || !capture.isReady || loadingPage || saving) return
            saving = true
            updateSaveActions()
            scope.launch {
                try {
                    val path = when (format) {
                        ReportSaveFormat.HTML -> withContext(Dispatchers.IO) {
                            ReportHistoryBridge.export(activity, talker, report.id, fromAll, exportedSkin)
                        }
                        ReportSaveFormat.IMAGE -> {
                            ReportImages.requirePermission(activity)
                            check(web === currentWeb && capture.isReady && visible()) { "报告页面已关闭，请重新打开后保存" }
                            val bitmap = capture.capture(imageBackground)
                            try {
                                withContext(Dispatchers.IO) {
                                    ReportImages.save(activity, bitmap, report.contact, report.id.stamp)
                                }
                            } finally { bitmap.recycle() }
                        }
                    }
                    if (visible()) showSavedPath(path)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (visible()) showError("保存失败：${e.localizedMessage ?: e.javaClass.simpleName}") }
                finally {
                    saving = false
                    updateSaveActions()
                }
            }
        }
        save.setOnClickListener {
            if (savePicker?.isShowing == true || saving) return@setOnClickListener
            savePicker = style.builder().setTitle("保存报告")
                .setItems(ReportSaveFormat.entries.map { it.label }.toTypedArray()) { dialog, index ->
                    dialog.dismiss()
                    val exportedSkin = selectedSkin ?: return@setItems
                    if (web !== currentWeb || !capture.isReady || loadingPage || saving) return@setItems
                    val format = ReportSaveFormat.entries[index]
                    if (report.wrapped) style.builder().setTitle("保存年度 Wrapped")
                        .setMessage("导出的 HTML 或图片可能包含联系人姓名和你选择的聊天原文。文件会保存到下载目录或相册，请先检查后再分享。")
                        .setNegativeButton("取消", null).setPositiveButton("继续保存") { _, _ -> saveSelected(format, exportedSkin) }.show()
                    else saveSelected(format, exportedSkin)
                }.show()
        }
        // Only fetch/render the committed report. Switching does not submit a generation request.
        fun loadPage(requested: ReportSkin? = null, onlyIfChanged: Boolean = false) {
            val revision = ++pageRevision
            pageJob?.cancel()
            loadingPage = true
            skin.isEnabled = false
            save.isEnabled = false
            pageJob = scope.launch {
                try {
                    val selected = if (report.wrapped) ReportSkin.WRAPPED else requested
                        ?: withContext(Dispatchers.IO) { ReportHistoryBridge.skin(activity, talker) }
                    if (onlyIfChanged && selectedSkin == selected) return@launch
                    val html = withContext(Dispatchers.IO) {
                        // Bridge 在模块 UID 下已内联图表；微信进程不再跨 UID 读模块 assets。
                        ReportHistoryBridge.page(activity, talker, report.id, theme.dark, fromAll, selected)
                    }
                    if (!visible() || web !== currentWeb) return@launch
                    selectedSkin = selected
                    val wrapped = selected == ReportSkin.WRAPPED
                    onDetailWidth(wrapped)
                    val background = if (wrapped) 0xff0a0a0f.toInt() else theme.dialogSurface
                    imageBackground = background
                    area.setBackgroundColor(background)
                    currentWeb.setBackgroundColor(background)
                    onDetailPresentation(selected, background)
                    loading.setTextColor(if (wrapped) 0xfff5f5fa.toInt() else theme.ink)
                    loading.visibility = View.GONE
                    regenerate.visibility = View.GONE
                    currentWeb.visibility = View.VISIBLE
                    capture.beginLoad()
                    ReportWebContent.load(currentWeb, html, htmlSafeArea)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    MoodLog.e("REPORT_READ_FAILED stage=page id=${report.id.stamp}", e)
                    if (web === currentWeb && revision == pageRevision) {
                        capture.invalidate()
                        pageId = null
                        loading.text = ReportReading.message(e)
                        loading.visibility = View.VISIBLE
                        currentWeb.visibility = View.GONE
                        regenerate.visibility = View.VISIBLE
                    }
                } finally {
                    if (web === currentWeb && revision == pageRevision) {
                        loadingPage = false
                        updateSaveActions()
                    }
                }
            }
        }
        refreshPage = { loadPage(onlyIfChanged = true) }
        skin.setOnClickListener {
            if (skinPicker?.isShowing == true) return@setOnClickListener
            val selected = selectedSkin ?: return@setOnClickListener
            skinPicker = style.builder().setTitle("报告样式")
                .setSingleChoiceItems(ReportSkin.entries.map { it.label }.toTypedArray(), selected.ordinal) { dialog, index ->
                    dialog.dismiss()
                    val picked = ReportSkin.entries[index]
                    if (picked != selected) {
                        skin.isEnabled = false
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { ReportHistoryBridge.selectSkin(activity, talker, picked) }
                                if (web === currentWeb) loadPage(picked)
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                if (web === currentWeb) skin.isEnabled = true
                                if (visible()) showError(e.localizedMessage ?: "报告样式未能保存，请重试")
                            }
                        }
                    }
                }.setNegativeButton("取消", null).show()
        }
        onDetail()
        loadPage()
    }

    private fun showWebViewFailure(report: ReportHistoryEntry, fromAll: Boolean, error: Throwable) {
        MoodLog.e("REPORT_READ_FAILED stage=viewer", error)
        releasePage()
        if (!visible()) return
        addFailureHeading()
        detail.addView(theme.label(ReportViewerFallback.MESSAGE, 14f))
        val openInApp = theme.action(ReportViewerFallback.ACTION) {}
        openInApp.setOnClickListener {
            openInApp.isEnabled = false
            scope.launch {
                try { ReportViewerFallback.open(activity, talker, report.id, fromAll, visible) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    MoodLog.e("REPORT_APP_OPEN_FAILED id=${report.id.stamp}", e)
                    if (visible()) showError(ReportViewerFallback.OPEN_FAILED)
                } finally { openInApp.isEnabled = true }
            }
        }
        detail.addView(openInApp)
        onDetail()
    }

    private fun confirmDelete(report: ReportHistoryEntry, fromAll: Boolean) {
        if (!visible() || confirmation?.isShowing == true) return
        confirmation = style.builder(destructive = true).setTitle("删除这份关系报告？").setMessage(report.title)
            .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { ReportHistoryBridge.delete(activity, talker, report.id, fromAll) }
                        if (pageId == report.id) releasePage()
                        reload()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { if (visible()) showError("删除失败，请重试") }
                }
            }.show()
    }

    private fun releasePage() {
        onReleaseDetail()
        onDetailWidth(false)
        pageJob?.cancel()
        skinPicker?.dismiss()
        skinPicker = null
        savePicker?.dismiss()
        savePicker = null
        imageCapture?.invalidate()
        imageCapture = null
        web?.let { (it.parent as? ViewGroup)?.removeView(it); it.destroy() }
        web = null
        pageId = null
        markLoadedPage = {}
        refreshPage = {}
        detail.removeAllViews()
    }

    fun dismiss() {
        onContentHeightChanged = null
        scope.cancel()
        confirmation?.dismiss()
        releasePage()
        if (registered) activity.contentResolver.unregisterContentObserver(observer)
        registered = false
    }

    private fun backToList() {
        onBackToList()
    }

    private fun detailAction(label: String, primary: Boolean = false, click: () -> Unit) =
        theme.action(label, primary = primary, onClick = click).apply {
            minimumWidth = theme.dp(48)
            setSingleLine(true)
        }

    private fun addFailureHeading() {
        detail.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(detailAction("‹ 返回", click = ::backToList), LinearLayout.LayoutParams(-2, -2))
            addView(theme.label("报告详情", 14f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    private fun showError(message: String) { Toast.makeText(activity, message, Toast.LENGTH_LONG).show() }

    @Suppress("DEPRECATION")
    private fun showSavedPath(path: String) {
        val label = theme.label("已保存到 $path", 14f).apply {
            maxWidth = activity.resources.displayMetrics.widthPixels - theme.dp(24)
            setPadding(theme.dp(12), theme.dp(12), theme.dp(12), theme.dp(12))
            background = theme.shape(theme.dialogSurface, 12, theme.border)
        }
        Toast(activity).apply { duration = Toast.LENGTH_LONG; view = label }.show()
    }

    private inner class Rows : BaseAdapter() {
        private var reports = emptyList<ReportHistoryEntry>()
        fun replace(values: List<ReportHistoryEntry>) {
            reports = values
            notifyDataSetChanged()
            onContentHeightChanged?.invoke()
        }
        override fun getCount() = reports.size
        override fun getItem(position: Int) = reports[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            (convertView as? android.widget.TextView ?: theme.label("", 14f)).apply {
                val report = getItem(position)
                text = "${report.title}\n${report.range} · 实际 ${report.count} 条\n${report.summary}"
                setPadding(theme.dp(10), theme.dp(12), theme.dp(10), theme.dp(12))
                background = theme.shape(theme.card, 12, theme.border)
            }
    }
}

/** Loading in a hidden page is not a read. Only a successfully displayed document may clear the dot. */
internal class ReportPageReadState {
    private var rendered = false
    private var failed = false
    private var marked = false
    fun finish(success: Boolean) { if (success) rendered = true else failed = true }
    fun retry() { marked = false }
    fun markIfVisible(visible: Boolean): Boolean {
        if (!rendered || failed || marked || !visible) return false
        marked = true
        return true
    }
}
