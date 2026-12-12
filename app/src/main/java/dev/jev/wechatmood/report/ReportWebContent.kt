package dev.jev.wechatmood.report

import android.content.Context
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.MoodLog
import java.io.ByteArrayInputStream
import java.util.concurrent.CancellationException

/** Both readers load a self-contained document prepared by the module, without a host asset origin. */
internal object ReportWebContent {
    val BASE_URL: String? = null

    fun isAllowedMainFrame(url: String): Boolean = url == "about:blank" || url.startsWith(DATA_DOCUMENT_PREFIX)

    fun isAllowed(url: String, mainFrame: Boolean): Boolean = mainFrame && isAllowedMainFrame(url)

    /**
     * A null base becomes about:blank. Chromium may expose the internal HTML data URL to
     * interception instead (with the body supplied separately and only this prefix in the URL).
     * Neither form fetches a base document. Do not depend on interception being called for it;
     * when it is called, returning a synthetic 403 would reject our own document.
     * All scripts/styles are inline, all navigations are blocked, and no subresource is allowed.
     */
    private const val DATA_DOCUMENT_PREFIX = "data:text/html;charset=utf-8;base64,"

    fun intercept(url: String, mainFrame: Boolean): WebResourceResponse? =
        if (isAllowed(url, mainFrame)) null else rejected(403, "Forbidden")

    fun load(view: WebView, html: String, safeArea: ReportWebSafeArea) {
        MoodLog.i("REPORT_WEB_LOAD chars=${html.length} base=about:blank")
        view.loadDataWithBaseURL(BASE_URL, safeArea.prepare(html), "text/html", "UTF-8", null)
    }

    fun client(onFinished: (WebView) -> Unit, onFailure: (WebView) -> Unit): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (request.isForMainFrame) MoodLog.i("REPORT_WEB_MAIN_REQUEST scheme=${request.url.scheme} " +
                "allowed=${isAllowedMainFrame(request.url.toString())}")
            return intercept(request.url.toString(), request.isForMainFrame)
        }

        override fun onPageFinished(view: WebView, url: String?) = onFinished(view)

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            fail(view, request, "load", error.errorCode)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            fail(view, request, "http", response.statusCode)
        }

        private fun fail(view: WebView, request: WebResourceRequest, stage: String, code: Int) {
            if (!request.isForMainFrame) return
            // Never log a data URL: it can contain the entire private report.
            MoodLog.w("REPORT_WEB_FAILED stage=$stage code=$code scheme=${request.url.scheme} " +
                "allowed=${isAllowedMainFrame(request.url.toString())}")
            onFailure(view)
        }
    }

    /** The Activity and Provider call this in the module before either reader loads the page. */
    fun forEmbeddedDisplay(context: Context, html: String): String = embedChart(html) { path ->
        val module = if (context.packageName == BuildConfig.APPLICATION_ID) context else
            context.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
        module.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    /** Android bypasses interception for android_asset URLs, which otherwise resolve in WeChat's APK. */
    internal fun embedChart(html: String, readAsset: (String) -> String): String {
        val document = html.replace("script-src 'unsafe-inline' file:", "script-src 'unsafe-inline'")
        val reference = """<script src="${ReportCharts.SCRIPT_URL}"></script>"""
        if (!document.contains(reference)) return document
        val inline = try {
            val source = readAsset(ReportCharts.ASSET_PATH)
                .replace(Regex("""(?m)^[ \t]*\*[ \t]+https?://[^\r\n]*"""), " * Bundled offline")
                .replace(Regex("""(?m)^//# sourceMappingURL=[^\r\n]*"""), "")
            require(source.isNotBlank() && !Regex("""https?://""", RegexOption.IGNORE_CASE).containsMatchIn(source))
            val script = source.replace("</script", "<\\/script", ignoreCase = true)
            """<script data-asset="${ReportCharts.ASSET_PATH}">$script</script>"""
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { "" }
        // Failure removes the asset request too: it must never resolve against the host's APK.
        return document.replace(reference, inline)
    }

    private fun rejected(code: Int, reason: String) = WebResourceResponse("text/plain", "UTF-8",
        code, reason, emptyMap(), ByteArrayInputStream(byteArrayOf()))
}
