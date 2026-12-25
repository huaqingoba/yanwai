package dev.jev.wechatmood.report

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.MoodStore
import java.io.IOException
import kotlin.concurrent.thread

internal object AnalysisCardExport {
    fun generate(view: View, input: AnalysisInput) {
        val mood = MoodStore.get(input.key)
        if (mood == null || mood.intentFailed) {
            Toast.makeText(view.context, "还没有分析结果", Toast.LENGTH_SHORT).show()
            return
        }
        generate(view, mood, input)
    }

    fun generate(view: View, mood: Mood, input: AnalysisInput? = null) {
        if (mood.intentFailed) {
            Toast.makeText(view.context, "还没有分析结果", Toast.LENGTH_SHORT).show()
            return
        }
        val context = runCatching {
            val host = view.context
            val module = if (host.packageName == BuildConfig.APPLICATION_ID) host
                else host.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
            module.applicationContext ?: module
        }.getOrElse { error ->
            MoodLog.e("ANALYSIS_HTML_CONTEXT_FAILED 无法取得言外存储目录", error)
            Toast.makeText(view.context, "生成失败：无法访问言外存储目录", Toast.LENGTH_LONG).show()
            return
        }
        val main = Handler(Looper.getMainLooper())
        thread(name = "yanwai-analysis-html", isDaemon = true) {
            val result = runCatching { save(context, AnalysisCardHtml.render(mood, input)) }
            main.post {
                result.onSuccess { path ->
                    Toast.makeText(context, "已生成：$path", Toast.LENGTH_LONG).show()
                }.onFailure { error ->
                    MoodLog.e("ANALYSIS_HTML_EXPORT_FAILED 分析卡网页保存失败", error)
                    Toast.makeText(context, "生成失败：无法保存分析卡网页", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    internal fun filename(now: Long): String = "yanwai-analysis-$now.html"

    internal fun save(context: Context, html: String, now: Long = System.currentTimeMillis()): String {
        val name = filename(now)
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching { ReportDownloads.publish(context, html, name) }
                .onSuccess { return it }
                .onFailure { MoodLog.e("ANALYSIS_HTML_DOWNLOADS_FAILED 回退到应用下载目录", it) }
        }
        val directory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: throw IOException("应用下载目录不可用")
        return ReportDownloads.copyToDirectory(html, directory, name).absolutePath
    }
}
