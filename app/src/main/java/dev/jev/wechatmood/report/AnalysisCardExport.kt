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
import dev.jev.wechatmood.hook.ChatAnalysisHistory
import dev.jev.wechatmood.hook.ContactIdentity
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import java.io.IOException
import java.util.concurrent.Executors

internal object AnalysisCardExport {
    // Serial exports bound peak memory even if several history buttons are tapped in succession.
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "yanwai-analysis-export").apply { isDaemon = true }
    }

    fun generate(view: View, input: AnalysisInput) = safely(view.context, image = false) {
        val mood = MoodStore.get(input.key)
        if (mood == null || mood.intentFailed) {
            toast(view.context, "还没有分析结果")
            return@safely
        }
        enqueue(view.context, mood, image = false, input = input) { chatContent(view.context, input) }
    }

    fun generate(view: View, mood: Mood, content: AnalysisExportContent? = null) {
        generateHtml(view.context, mood, content)
    }

    fun generateHtml(context: Context, mood: Mood, content: AnalysisExportContent? = null) = safely(context, image = false) {
        enqueue(context, mood, image = false) { content?.let { AnalysisExportMediaStore.resolve(context, it) } }
    }

    fun exportImage(view: View, input: AnalysisInput) = safely(view.context, image = true) {
        val mood = MoodStore.get(input.key)
        if (mood == null || mood.intentFailed) {
            toast(view.context, "还没有分析结果")
            return@safely
        }
        enqueue(view.context, mood, image = true, input = input) { chatContent(view.context, input) }
    }

    fun exportImage(view: View, mood: Mood, content: AnalysisExportContent? = null) {
        exportImage(view.context, mood, content)
    }

    fun exportImage(context: Context, mood: Mood, content: AnalysisExportContent? = null) = safely(context, image = true) {
        enqueue(context, mood, image = true) { content?.let { AnalysisExportMediaStore.resolve(context, it) } }
    }

    private fun chatContent(host: Context, input: AnalysisInput): AnalysisExportContent {
        val images = AnalysisOriginStash.get(input.key) ?: input.selectedImageDataUris
        val group = input.talker.endsWith("@chatroom")
        val identity = if (group) null else runCatching {
            ReplyDatabaseHistory.contactIdentity(input.talker, input.accountScope)
        }.getOrNull()
        val identities = if (group) ReplyDatabaseHistory.contactIdentities(
            AnalysisExportOrigin.groupUsernames(input), input.accountScope) else emptyMap()
        val groupName = if (group) ReplyDatabaseHistory.groupDisplayName(input.talker, input.accountScope).orEmpty() else ""
        val memberNames = if (group) memberGroupNames(input.accountScope, input.talker,
            AnalysisExportOrigin.groupUsernames(input), identities) else emptyMap()
        val speakerName = identity?.speakerName.orEmpty()
        val alias = identity?.alias.orEmpty()
        val fallback = AnalysisExportOrigin.fromChat(input, images, speakerName = speakerName, alias = alias,
            identities = identities, groupName = groupName, memberGroupNames = memberNames)
        if (images.isNotEmpty()) return fallback
        val saved = runCatching {
            ChatAnalysisHistory.store(host).load(input.key).firstNotNullOfOrNull { AnalysisExportContent.fromJson(it.origin) }
                ?.let { AnalysisExportMediaStore.resolve(host, it) }
        }.getOrNull()
        return saved?.let { AnalysisExportOrigin.enrichIdentity(it, speakerName, alias, identities,
            groupName, memberNames) } ?: fallback
    }

    /** Called only inside exports: unavailable room readers fall back to the already-read contact nickname. */
    private fun memberGroupNames(account: String, talker: String, usernames: Set<String>,
        identities: Map<String, ContactIdentity>): Map<String, String> {
        if (usernames.isEmpty()) return emptyMap()
        val names = ReplyDatabaseHistory.groupMemberNames(account, talker, usernames)
        return usernames.mapNotNull { id ->
            (names[id] ?: identities[id]?.speakerName)?.trim()?.takeIf(String::isNotEmpty)?.let { id to it }
        }.toMap()
    }

    private fun moduleContext(host: Context): Context {
        val module = if (host.packageName == BuildConfig.APPLICATION_ID) host
            else host.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
        return module.applicationContext ?: module
    }

    private fun enqueue(host: Context, mood: Mood, image: Boolean, input: AnalysisInput? = null,
        content: () -> AnalysisExportContent?) {
        if (mood.intentFailed) { toast(host, "还没有分析结果"); return }
        val context = moduleContext(host)
        worker.execute {
            runCatching {
                val origin = content()?.let { snapshot ->
                    val group = snapshot.kind == "chat" && snapshot.talker.endsWith("@chatroom")
                    val identity = if (group) null else runCatching {
                        ReplyDatabaseHistory.contactIdentity(snapshot.talker)
                    }.getOrNull()
                    val identities = if (group) ReplyDatabaseHistory.contactIdentities(
                        AnalysisExportOrigin.groupUsernames(snapshot)) else emptyMap()
                    val account = input?.accountScope.orEmpty()
                    val groupName = if (group && snapshot.groupName.isBlank())
                        ReplyDatabaseHistory.groupDisplayName(snapshot.talker, account).orEmpty() else ""
                    val missingNames = if (group) AnalysisExportOrigin.groupUsernames(snapshot).filter { id ->
                        snapshot.participants.none { it.id == id && it.groupName.isNotBlank() }
                    }.toSet() else emptySet()
                    val memberNames = if (group) memberGroupNames(account, snapshot.talker, missingNames, identities)
                        else emptyMap()
                    AnalysisExportOrigin.enrichIdentity(snapshot, identity?.speakerName.orEmpty(), identity?.alias.orEmpty(),
                        identities, groupName, memberNames)
                }
                if (image) {
                    ReportImages.requirePermission(context)
                    val bitmap = AnalysisCardImage.render(mood, origin)
                    try { ReportImages.saveAnalysis(context, bitmap, System.currentTimeMillis()) }
                    finally { bitmap.recycle() }
                } else save(context, AnalysisCardHtml.render(mood, input, content = origin))
            }.onSuccess { path ->
                MoodLog.i(if (image) "ANALYSIS_IMAGE_EXPORTED path=$path" else "ANALYSIS_HTML_EXPORTED path=$path")
                toast(context, if (image) "已导出图片：$path" else "已生成：$path")
            }.onFailure { error -> failed(host, image, error) }
        }
    }

    private fun safely(context: Context, image: Boolean, action: () -> Unit) {
        runCatching(action).onFailure { failed(context, image, it) }
    }

    private fun failed(context: Context, image: Boolean, error: Throwable) {
        runCatching { MoodLog.e(if (image) "ANALYSIS_IMAGE_EXPORT_FAILED 分析卡图片保存失败"
            else "ANALYSIS_HTML_EXPORT_FAILED 分析卡网页保存失败", error) }
        val reason = when (error) {
            is SecurityException -> "请在系统设置中允许「言外」的存储权限"
            is OutOfMemoryError -> "生成图片时内存不足，请稍后重试"
            else -> error.message?.take(160)?.takeIf(String::isNotBlank) ?: "无法保存分析卡"
        }
        toast(context, (if (image) "导出失败：" else "生成失败：") + reason)
    }

    private fun toast(context: Context, text: String) {
        runCatching { Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
        } }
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
