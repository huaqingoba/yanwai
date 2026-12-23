package dev.jev.wechatmood.datatools

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object WeChatDataExport {
    private val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.ROOT)
    private val unsafe = Regex("""[\\/:*?"<>|\p{Cntrl}\u202a-\u202e\u2066-\u2069]""")

    fun safeObject(value: String): String = value.replace(unsafe, "_").trim(' ', '.').take(64)
        .trimEnd { it.isHighSurrogate() }.ifBlank { "微信数据" }

    fun filename(subject: String, format: ExportFormat, timeMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault()): String = "yanwai-export-${safeObject(subject)}-${timestamp.format(Instant.ofEpochMilli(timeMillis).atZone(zone))}.${format.extension}"

    fun render(rows: List<MessageHit>, format: ExportFormat, subject: String = "聊天记录",
        startTimeSec: Long? = null, endTimeSec: Long? = null): ByteArray {
        val content = when (format) {
            ExportFormat.CSV -> csv(rows)
            ExportFormat.MARKDOWN -> markdown(rows, subject, startTimeSec, endTimeSec)
            ExportFormat.TXT -> plainText(rows, subject, startTimeSec, endTimeSec)
        }.toByteArray(Charsets.UTF_8)
        return if (format == ExportFormat.CSV) byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + content else content
    }

    private fun csv(rows: List<MessageHit>) = buildString {
        appendLine(listOf("消息ID", "会话", "发送人", "方向", "类型", "时间（秒）", "内容", "引用发送人", "引用内容", "语音转写", "媒体路径").joinToString(",", transform = ::csvCell))
        rows.forEach { row ->
            appendLine(listOf(row.msgId.toString(), row.talker, row.sender.orEmpty(),
                if (row.isSend == 1) "发送" else if (row.isSend == 0) "接收" else "未知方向", row.typeLabel,
                row.createTimeSec.toString(), row.text, row.quotedSender.orEmpty(), row.quotedText.orEmpty(),
                row.voiceTranscript.orEmpty(), row.mediaPath.orEmpty()).joinToString(",", transform = ::csvCell))
        }
    }

    private fun csvCell(value: String): String = if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' })
        "\"${value.replace("\"", "\"\"")}\"" else value

    private fun markdown(rows: List<MessageHit>, subject: String, start: Long?, end: Long?) = buildString {
        appendLine("# ${md(subject)}聊天记录")
        appendLine()
        appendLine("- 匹配消息：${rows.size} 条")
        if (start != null) appendLine("- 起始时间（秒）：$start")
        if (end != null) appendLine("- 结束时间（秒，不含）：$end")
        appendLine()
        rows.forEach { row ->
            appendLine("## ${row.createTimeSec} · ${md(row.sender ?: row.talker)} · ${md(row.typeLabel)} · #${row.msgId}")
            appendLine()
            appendLine(md(row.text))
            row.quotedText?.let { appendLine(); appendLine("> ${md(row.quotedSender.orEmpty())}: ${md(it).replace("\n", "\n> ")}") }
            row.voiceTranscript?.takeIf(String::isNotBlank)?.let { appendLine(); appendLine("语音转写：${md(it)}") }
            appendLine()
        }
    }

    private fun plainText(rows: List<MessageHit>, subject: String, start: Long?, end: Long?) = buildString {
        appendLine("${subject}聊天记录")
        appendLine("匹配消息：${rows.size} 条")
        if (start != null) appendLine("起始时间（秒）：$start")
        if (end != null) appendLine("结束时间（秒，不含）：$end")
        appendLine()
        rows.forEach { row ->
            appendLine("[${row.createTimeSec}] ${row.sender ?: row.talker} · ${row.typeLabel} · #${row.msgId}")
            appendLine(row.text)
            row.quotedText?.let { appendLine("引用 ${row.quotedSender.orEmpty()}：$it") }
            appendLine()
        }
    }

    private fun md(value: String) = value.replace("\\", "\\\\").replace("|", "\\|").replace("\r\n", "\n").replace('\r', '\n')

    suspend fun save(context: Context, rows: List<MessageHit>, format: ExportFormat, subject: String,
        startTimeSec: Long? = null, endTimeSec: Long? = null): ExportResult = withContext(Dispatchers.IO) {
        val name = filename(subject, format)
        val bytes = runCatching { render(rows, format, subject, startTimeSec, endTimeSec) }.getOrElse {
            WeChatDataLog.failure(WeChatDataLog.EXPORT, it)
            return@withContext ExportResult(format = format, error = "导出内容生成失败，请缩小查询范围后重试")
        }
        val app = context.applicationContext ?: context
        var mediaError: Throwable? = null
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching { publish(app, bytes, name, format) }.onSuccess { path ->
                MoodLogExport.success(format, rows.size, false)
                return@withContext ExportResult(path, format, bytes.size.toLong(), rows.size.toLong())
            }.onFailure { mediaError = it }
        }
        val candidates = listOfNotNull(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { File(it, "yanwai-export") },
            File(app.filesDir, "yanwai-export"))
        val fallback = runCatching { writeFallback(candidates, name, bytes) }
        fallback.onSuccess { (file, _) ->
            MoodLogExport.success(format, rows.size, true)
            return@withContext ExportResult(file.absolutePath, format, bytes.size.toLong(), rows.size.toLong(),
                usedFallback = true)
        }
        val lastError = fallback.exceptionOrNull() ?: mediaError ?: IOException("没有可写入目录")
        WeChatDataLog.failure(WeChatDataLog.EXPORT, lastError)
        ExportResult(format = format, error = "导出失败，下载目录和应用私有目录均无法写入")
    }

    @RequiresApi(29)
    private fun publish(context: Context, bytes: ByteArray, name: String, format: ExportFormat): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, format.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/yanwai-export/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IOException("下载目录无法创建文件")
        try {
            val output = resolver.openOutputStream(uri) ?: throw IOException("无法写入下载目录")
            output.use { it.write(bytes) }
            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(resolver.update(uri, publish, null, null) == 1) { "下载文件未能完成发布" }
            val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME)
            return resolver.query(uri, columns, null, null, null).use { cursor ->
                check(cursor != null && cursor.moveToFirst()) { "无法取得已保存文件路径" }
                File(Environment.getExternalStorageDirectory(), cursor.getString(0)).resolve(cursor.getString(1)).absolutePath
            }
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    internal fun writeFile(directory: File, name: String, bytes: ByteArray): File {
        directory.mkdirs().also { if (!it && !directory.isDirectory) throw IOException("目录创建失败") }
        val draft = File.createTempFile(".yanwai-export-", ".tmp", directory)
        try {
            draft.outputStream().use { it.write(bytes) }
            var suffix = 0
            while (true) {
                val candidateName = if (suffix == 0) name else
                    "${name.substringBeforeLast('.', name)} ($suffix).${name.substringAfterLast('.', "txt")}"
                val target = File(directory, candidateName)
                try {
                    Files.move(draft.toPath(), target.toPath())
                    return target
                } catch (_: FileAlreadyExistsException) { suffix++ }
            }
        } finally { draft.delete() }
    }

    internal fun writeFallback(candidates: List<File>, name: String, bytes: ByteArray): Pair<File, Boolean> {
        var failure: Throwable? = null
        candidates.forEachIndexed { index, directory ->
            runCatching { writeFile(directory, name, bytes) }.onSuccess { return it to (index > 0) }
                .onFailure { failure = it }
        }
        throw IOException("候选目录均不可写", failure)
    }

    private object MoodLogExport {
        fun success(format: ExportFormat, rows: Int, fallback: Boolean) =
            dev.jev.wechatmood.core.MoodLog.i("WECHAT_DATA_EXPORT format=${format.name} rows=$rows fallback=$fallback")
    }
}
