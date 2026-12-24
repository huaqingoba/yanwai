package dev.jev.wechatmood.report

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object ReportDownloads {
    private val date = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT)
    private val unsafe = Regex("""[\\/:*?"<>|\p{Cntrl}\u202a-\u202e\u2066-\u2069]""")

    internal fun safeContact(contact: String): String = contact.replace(unsafe, "_").trim(' ', '.').take(56)
        .trimEnd { it.isHighSurrogate() }.ifBlank { "联系人" }

    fun filename(report: StoredReport): String {
        val contact = safeContact(report.contact)
        val time = date.format(Instant.ofEpochMilli(report.id.stamp).atZone(ZoneId.systemDefault()))
        return "yanwai-report-$contact-$time.html"
    }

    @Suppress("DEPRECATION")
    fun save(context: Context, report: StoredReport, skin: ReportSkin = ReportSkinSettings.load(context)): String {
        val name = filename(report)
        // 导出的 HTML 必须自带图表库：外部浏览器打不开 file:///android_asset/，原样复制会只剩表格。
        val html = ReportWebContent.forEmbeddedDisplay(context,
            ReportStore.forDisplay(context.filesDir, report.id, dark = null, skin = skin).second)
        if (Build.VERSION.SDK_INT >= 29) return publish(context, html, name)
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return copyToDirectory(html, downloads, name).absolutePath
    }

    @RequiresApi(29)
    internal fun publish(context: Context, html: String, name: String): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/html")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(downloads, values) ?: throw IOException("下载目录无法创建文件")
        try {
            html.toByteArray(Charsets.UTF_8).inputStream().use { source ->
                val output = resolver.openOutputStream(uri) ?: throw IOException("无法写入下载目录")
                output.use { source.copyTo(it) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1) { "下载文件未完成发布" }
            // MediaStore may assign a suffix on repeated saves. Read the final name after publishing.
            val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME)
            return resolver.query(uri, columns, null, null, null).use { cursor ->
                check(cursor != null && cursor.moveToFirst()) { "无法取得已保存文件的路径" }
                File(Environment.getExternalStorageDirectory(), cursor.getString(0)).resolve(cursor.getString(1)).absolutePath
            }
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    @Synchronized fun copyToDirectory(html: String, downloads: File, name: String): File {
        Files.createDirectories(downloads.toPath())
        val draft = File.createTempFile(".yanwai-report-", ".tmp", downloads)
        try {
            draft.outputStream().use { it.write(html.toByteArray(Charsets.UTF_8)) }
            var suffix = 0
            while (true) {
                val candidate = if (suffix == 0) name else "${name.removeSuffix(".html")} ($suffix).html"
                val target = File(downloads, candidate)
                try {
                    Files.move(draft.toPath(), target.toPath())
                    return target
                } catch (_: FileAlreadyExistsException) {
                    suffix++
                }
            }
        } finally {
            draft.delete()
        }
    }
}
