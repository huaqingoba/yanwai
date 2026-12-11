package dev.jev.wechatmood.report

import android.app.Activity
import android.app.AlertDialog
import android.database.ContentObserver
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import dev.jev.wechatmood.hook.AppDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/** A child window in WeChat: opening history never pauses/disposes the original drawer. */
internal class ReportHistoryDialog(private val activity: Activity, private val talker: String,
    parent: CoroutineScope, private val visible: () -> Boolean) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val style = AppDialog(activity)
    private val rows = Rows()
    private var dialog: AlertDialog? = null
    private var page: AlertDialog? = null
    private var confirmation: AlertDialog? = null
    private var refresh: Job? = null
    private val status = style.theme.label("正在读取报告…", 14f)
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { scope.launch { reload() } }
    }
    private var registered = false

    fun show() {
        val list = ListView(activity).apply {
            adapter = rows
            dividerHeight = style.itemGap
            setOnItemClickListener { _, _, position, _ ->
                runCatching { open(rows.getItem(position)) }.onFailure { showError("报告暂时无法打开，请重试") }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                runCatching { confirmDelete(rows.getItem(position)) }.onFailure { showError("删除操作暂时不可用，请重试") }
                true
            }
        }
        val content = FrameLayout(activity).apply {
            minimumHeight = style.theme.dp(160)
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(status, FrameLayout.LayoutParams(-1, -2))
        }
        list.emptyView = status
        dialog = style.builder().setTitle("本对话历史报告")
            .setView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(content, LinearLayout.LayoutParams(-1, (activity.resources.displayMetrics.heightPixels * .55f).toInt()))
            }).setNegativeButton("返回面板", null).setNeutralButton("刷新", null).create().also { window ->
                window.setOnDismissListener {
                    scope.cancel()
                    page?.dismiss()
                    confirmation?.dismiss()
                    if (registered) activity.contentResolver.unregisterContentObserver(observer)
                    registered = false
                }
                window.show()
                window.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { reload() }
            }
        registered = runCatching {
            activity.contentResolver.registerContentObserver(ReportJobBridge.changes, false, observer)
        }.isSuccess
        reload()
    }

    private fun reload() {
        refresh?.cancel()
        refresh = scope.launch {
            try {
                val reports = withContext(Dispatchers.IO) { ReportHistoryBridge.list(activity, talker) }
                if (!visible() || dialog?.isShowing != true) return@launch
                rows.replace(reports)
                status.text = "这个对话还没有生成过报告。返回面板后点「生成报告」。"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status.text = "历史报告读取失败，可点「刷新」重试。" }
        }
    }

    @Suppress("DEPRECATION")
    private fun open(report: ReportHistoryEntry) {
        if (!visible() || page?.isShowing == true) return
        val web = WebView(activity).apply {
            setBackgroundColor(style.theme.dialogSurface)
            settings.apply {
                javaScriptEnabled = false
                allowContentAccess = false
                allowFileAccess = false
                blockNetworkLoads = true
                if (android.os.Build.VERSION.SDK_INT >= 33) isAlgorithmicDarkeningAllowed = false
                else if (android.os.Build.VERSION.SDK_INT >= 29) forceDark = android.webkit.WebSettings.FORCE_DARK_OFF
            }
        }
        val loading = style.theme.label("正在打开报告…", 14f)
        val content = FrameLayout(activity).apply {
            addView(web, FrameLayout.LayoutParams(-1, -1))
            addView(loading, FrameLayout.LayoutParams(-1, -2))
        }
        val window = style.builder().setTitle(report.title).setView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(content, LinearLayout.LayoutParams(-1, (activity.resources.displayMetrics.heightPixels * .65f).toInt()))
        }).setNegativeButton("返回列表", null).setPositiveButton("保存 HTML", null).create()
        page = window
        var pageRead = false
        var pageFailed = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (request.isForMainFrame) null else WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                    emptyMap(), ByteArrayInputStream(byteArrayOf()))
            override fun onPageFinished(view: WebView, url: String?) {
                if (pageRead || pageFailed || page !== window || !window.isShowing || !visible()) return
                pageRead = true
                scope.launch(Dispatchers.IO) { runCatching { ReportHistoryBridge.markRead(activity, talker, report.id) } }
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame || page !== window || !window.isShowing) return
                pageFailed = true
                web.visibility = View.GONE
                loading.text = "报告显示失败，请返回列表重试。"
                loading.visibility = View.VISIBLE
            }
        }
        val pageScope = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext[Job]))
        window.setOnDismissListener { pageScope.cancel(); content.removeView(web); web.destroy(); if (page === window) page = null }
        window.show()
        window.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = false
            setOnClickListener {
                isEnabled = false
                pageScope.launch {
                    try {
                        val path = withContext(Dispatchers.IO) { ReportHistoryBridge.export(activity, talker, report.id) }
                        Toast.makeText(activity, "已保存到 $path", Toast.LENGTH_LONG).show()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { Toast.makeText(activity, "保存失败，请重试", Toast.LENGTH_LONG).show() }
                    finally { isEnabled = true }
                }
            }
        }
        pageScope.launch {
            try {
                val html = withContext(Dispatchers.IO) { ReportHistoryBridge.page(activity, talker, report.id, style.theme.dark) }
                if (!visible()) return@launch
                loading.visibility = View.GONE
                web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                window.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { loading.text = "无法打开报告，报告可能已被删除。" }
        }
    }

    private fun confirmDelete(report: ReportHistoryEntry) {
        if (!visible() || confirmation?.isShowing == true) return
        confirmation = style.builder(destructive = true).setTitle("删除这份关系报告？").setMessage(report.title)
            .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { ReportHistoryBridge.delete(activity, talker, report.id) }
                        reload()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { Toast.makeText(activity, "删除失败，请重试", Toast.LENGTH_LONG).show() }
                }
            }.show()
    }

    fun dismiss() { dialog?.dismiss() }

    private fun showError(message: String) { Toast.makeText(activity, message, Toast.LENGTH_LONG).show() }

    private inner class Rows : BaseAdapter() {
        private var reports = emptyList<ReportHistoryEntry>()
        fun replace(values: List<ReportHistoryEntry>) { reports = values; notifyDataSetChanged() }
        override fun getCount() = reports.size
        override fun getItem(position: Int) = reports[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            (convertView as? TextView ?: style.theme.label("", 14f)).apply {
                val report = getItem(position)
                text = "${report.title}\n${report.range} · 实际 ${report.count} 条\n${report.summary}"
                setPadding(style.theme.dp(10), style.theme.dp(12), style.theme.dp(10), style.theme.dp(12))
                background = style.theme.shape(style.theme.card, 12, style.theme.border)
            }
    }
}
