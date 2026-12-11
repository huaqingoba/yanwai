package dev.jev.wechatmood.report

import android.content.Context
import android.webkit.WebResourceResponse
import dev.jev.wechatmood.BuildConfig
import java.io.ByteArrayInputStream
import java.util.concurrent.CancellationException

/** The app uses its assets URL; the injected host inlines the same module asset into its document. */
internal object ReportWebContent {
    const val DOCUMENT_URL = "file:///android_asset/report/index.html"

    fun isAllowed(url: String, mainFrame: Boolean, documentUrl: String): Boolean =
        if (mainFrame) url == documentUrl || url.startsWith(DATA_DOCUMENT_PREFIX) else url == ReportCharts.SCRIPT_URL

    /**
     * loadDataWithBaseURL 在 WebView 内部把 HTML 转成
     * `data:text/html;charset=utf-8;base64,<base64>` 发起主帧请求（AwContents.s / WV.ea1.a），
     * 正文可能另传、URL 只带前缀。曾因主帧只认 documentUrl，把自己的主文档判成 403，
     * 页面报 ERR_HTTP_RESPONSE_CODE_FAILURE。
     * 只放行 WebView 生成的确切形态：`data:text/htmlx`、`data:text/html-evil`、`text/html,`（非 base64）都不放行。
     * 主帧内容只来自我们注入的 HTML（跳转已被 shouldOverrideUrlLoading 全拦）。
     */
    private const val DATA_DOCUMENT_PREFIX = "data:text/html;charset=utf-8;base64,"

    fun intercept(context: Context, url: String, mainFrame: Boolean, documentUrl: String): WebResourceResponse? {
        if (!isAllowed(url, mainFrame, documentUrl)) return rejected(403, "Forbidden")
        if (mainFrame) return null
        return try {
            val module = if (context.packageName == BuildConfig.APPLICATION_ID) context else
                context.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
            WebResourceResponse("application/javascript", "UTF-8", module.assets.open(ReportCharts.ASSET_PATH))
        } catch (_: Exception) {
            // HTML already contains summaries; a missing asset must never hide the report body.
            rejected(404, "Not Found")
        }
    }

    fun forEmbeddedDisplay(context: Context, html: String): String = embedChart(html) { path ->
        val module = context.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
        module.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    /** Android bypasses interception for android_asset URLs, which otherwise resolve in WeChat's APK. */
    internal fun embedChart(html: String, readAsset: (String) -> String): String {
        val reference = """<script src="${ReportCharts.SCRIPT_URL}"></script>"""
        if (!html.contains(reference)) return html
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
        return html.replace(reference, inline)
    }

    private fun rejected(code: Int, reason: String) = WebResourceResponse("text/plain", "UTF-8",
        code, reason, emptyMap(), ByteArrayInputStream(byteArrayOf()))
}
