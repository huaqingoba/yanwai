package dev.jev.wechatmood.report

import android.webkit.WebView

/** Keep system-bar space inside the document so the WebView paints right up to the window edges. */
internal class ReportWebSafeArea(private val web: () -> WebView?) {
    private var top = 0
    private var bottom = 0
    private var wrapped = false

    fun applyInsets(top: Int, bottom: Int) {
        val nextTop = top.coerceAtLeast(0)
        val nextBottom = bottom.coerceAtLeast(0)
        if (this.top == nextTop && this.bottom == nextBottom) return
        this.top = nextTop
        this.bottom = nextBottom
        onPageFinished()
    }

    /** Install before the first paint, including reloads/skin changes during fullscreen. */
    fun prepare(html: String): String {
        wrapped = html.contains("data-report-skin=\"wrapped\"") ||
            (html.contains("<header class=\"hero\">") && !html.contains("data-report-skin=\"classic\""))
        val head = Regex("</head>", RegexOption.IGNORE_CASE).find(html) ?: return html
        return html.substring(0, head.range.first) +
            "<style>$css</style><script>${script()}</script>" + html.substring(head.range.first)
    }

    /** Insets may arrive while the old document is being replaced; apply the current state again. */
    fun onPageFinished() { web()?.evaluateJavascript(script(), null) }

    internal fun script(): String = """
        (function () {
          var root = document.documentElement;
          if (!root) return;
          var scale = window.devicePixelRatio || 1;
          root.style.setProperty('--report-safe-top', ($top / scale) + 'px');
          root.style.setProperty('--report-safe-bottom', ($bottom / scale) + 'px');
          if ($top || $bottom) root.setAttribute('data-report-safe-area', '${if (wrapped) "wrapped" else "classic"}');
          else root.removeAttribute('data-report-safe-area');
        }());
    """.trimIndent()

    private companion object {
        // Wrapped's gradient belongs to .hero::before: body padding would leave a solid strip above it.
        const val css = """
            html[data-report-safe-area="classic"] body {
              padding-top: var(--report-safe-top); padding-bottom: var(--report-safe-bottom);
            }
            html[data-report-safe-area="wrapped"] .hero { padding-top: calc(80px + var(--report-safe-top)); }
            html[data-report-safe-area="wrapped"] .footer { padding-bottom: calc(32px + var(--report-safe-bottom)); }
        """
    }
}
