package dev.jev.wechatmood.report

import android.content.Context
import dev.jev.wechatmood.core.AnalysisCacheKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.text.BreakIterator
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class ReportId(val talkerHash: String, val stamp: Long) {
    init {
        require(hashPattern.matches(talkerHash) && stamp >= 0) { "报告编号无效" }
    }

    fun file(filesDir: File, extension: String): File {
        val file = File(filesDir.canonicalFile, "reports/$talkerHash/$stamp.$extension")
        require(!Files.isSymbolicLink(file.toPath()) && file.canonicalFile == file) { "报告路径无效" }
        return file
    }

    companion object {
        val hashPattern = Regex("[0-9a-f]{64}")

        fun parse(hash: String?, time: String?): ReportId? {
            val stamp = time?.toLongOrNull() ?: return null
            if (hash == null || !hashPattern.matches(hash) || stamp < 0 || time != stamp.toString()) return null
            return ReportId(hash, stamp)
        }
    }
}

internal data class StoredReport(val id: ReportId, val html: File, val contact: String, val range: String,
    val count: Int, val summary: String, val wrapped: Boolean = false, val temperature: Boolean = false) {
    val title: String get() = title(contact, id.stamp)

    companion object {
        private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        fun title(contact: String, stamp: Long) = "$contact · ${date.format(Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()))}"
    }
}

internal object ReportStore {
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()

    fun save(filesDir: File, report: ReportResult): File =
        write(filesDir, AnalysisCacheKey.digest(report.talker), report.toJson(), replayable = false).file(filesDir, "html")

    /** An identical delivery after a lost Binder reply must resolve to the same committed pair. */
    fun receive(filesDir: File, talkerHash: String, json: String): ReportId =
        write(filesDir, talkerHash, JSONObject(json), replayable = true)

    private fun write(filesDir: File, hash: String, data: JSONObject, replayable: Boolean): ReportId {
        var id = ReportId(hash, data.getLong("created_at"))
        require(data.getInt("schema_version") == 1) { "不支持的报告格式" }
        return locked(requireNotNull(id.file(filesDir, "json").parentFile)) { dir ->
            var json = id.file(filesDir, "json")
            var html = id.file(filesDir, "html")
            var encoded = data.toString(2)
            while (html.exists() || json.exists()) {
                if (replayable && html.isFile && json.isFile && json.readText() == encoded) {
                    readData(filesDir, id)
                    return@locked id
                }
                id = id.copy(stamp = Math.addExact(id.stamp, 1L))
                data.put("created_at", id.stamp)
                encoded = data.toString(2)
                json = id.file(filesDir, "json")
                html = id.file(filesDir, "html")
            }
            File(dir, ".pending").writeText(id.stamp.toString())
            val htmlDraft = File(dir, ".html.tmp")
            val jsonDraft = File(dir, ".json.tmp")
            writeClosed(htmlDraft, ReportRenderer.render(data))
            writeClosed(jsonDraft, encoded)
            Files.move(htmlDraft.toPath(), html.toPath(), ATOMIC_MOVE)
            Files.move(jsonDraft.toPath(), json.toPath(), ATOMIC_MOVE)
            readData(filesDir, id)
            revision.update { it + 1 }
            id
        }
    }

    private fun writeClosed(file: File, value: String) {
        FileOutputStream(file).use { stream ->
            stream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(value)
                writer.flush()
                stream.fd.sync()
            }
        }
    }

    private fun readData(filesDir: File, id: ReportId): JSONObject {
        val html = id.file(filesDir, "html")
        val json = id.file(filesDir, "json")
        ReportReading.read(html)
        val data = JSONObject(ReportReading.read(json))
        require(data.getLong("created_at") == id.stamp) { "报告时间与文件名不一致" }
        return data
    }

    /** Render saved reports with today's viewer styles, including pairs written by earlier versions. */
    fun forDisplay(context: Context, id: ReportId, dark: Boolean?): Pair<String, String> =
        forDisplay(context.filesDir, id, dark, ReportSkinSettings.load(context))

    fun forDisplay(filesDir: File, id: ReportId, dark: Boolean?, skin: ReportSkin = ReportSkin.CLASSIC): Pair<String, String> {
        val data = readData(filesDir, id)
        return StoredReport.title(data.getString("contact"), id.stamp) to ReportRenderer.render(data, dark, skin)
    }

    fun open(filesDir: File, id: ReportId): StoredReport {
        val data = readData(filesDir, id)
        val summary = (data.optJSONObject("summary")?.opt("text") as? String)
            ?: (data.opt("insufficient_reason") as? String)
            ?: (data.optJSONObject("insufficient_reasons")?.opt("summary") as? String)
            ?: "暂无小结"
        val text = summary.trim()
        val boundary = BreakIterator.getSentenceInstance(Locale.CHINA).apply { setText(text) }.next()
        return StoredReport(id, id.file(filesDir, "html"), data.getString("contact"), data.getString("range_label"), data.getInt("actual_count"),
            if (boundary == BreakIterator.DONE) text else text.substring(0, boundary).trimEnd(), WrappedReportData.isWrapped(data),
            TemperatureReport.isTemperature(data))
    }

    internal fun temperatureSnapshots(filesDir: File, talker: String, scope: String): List<TemperatureSnapshot> =
        list(filesDir, talker).mapNotNull { report ->
            runCatching { readData(filesDir, report.id).optJSONObject("temperature_snapshot") }
                .getOrNull()?.let { data -> runCatching { TemperatureSnapshot.read(data) }.getOrNull() }
        }.filter { it.scope == scope }

    fun list(filesDir: File, talker: String? = null): List<StoredReport> {
        val root = File(filesDir.canonicalFile, "reports")
        if (!root.exists()) return emptyList()
        require(root.canonicalFile == root) { "报告目录无效" }
        val reports = mutableListOf<StoredReport>()
        val directories = if (talker == null) root.listFiles() ?: throw IOException("无法读取报告目录")
            else arrayOf(File(root, AnalysisCacheKey.digest(talker)))
        for (dir in directories) {
            if (!ReportId.hashPattern.matches(dir.name) || !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) continue
            // A deleted report may be the last one for this contact. Recover even if nobody writes again.
            if (File(dir, ".pending").exists()) locked(dir) { Unit }
            for (json in dir.listFiles() ?: throw IOException("无法读取联系人报告目录")) {
                if (json.extension != "json" || !Files.isRegularFile(json.toPath(), NOFOLLOW_LINKS)) continue
                val id = ReportId.parse(dir.name, json.nameWithoutExtension) ?: continue
                // A damaged or concurrently removed pair must not hide the other reports.
                try { reports += open(filesDir, id) } catch (_: Exception) { continue }
            }
        }
        return reports.sortedWith(compareByDescending<StoredReport> { it.id.stamp }.thenBy { it.id.talkerHash })
    }

    fun delete(filesDir: File, id: ReportId) {
        val json = id.file(filesDir, "json")
        val dir = requireNotNull(json.parentFile)
        if (!dir.exists()) return
        locked(dir) {
            File(dir, ".pending").writeText(id.stamp.toString())
            // On leaving the lock, recovery also removes the HTML whose committed JSON is gone.
            Files.deleteIfExists(json.toPath())
        }
        revision.update { it + 1 }
    }

    @Synchronized private fun <T> locked(dir: File, action: (File) -> T): T {
        Files.createDirectories(dir.toPath())
        return RandomAccessFile(File(dir.parentFile, ".write.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                recover(dir)
                try { action(dir) } finally { recover(dir) }
            }
        }
    }

    private fun recover(dir: File) {
        val marker = File(dir, ".pending")
        if (!marker.exists()) return
        marker.readText().toLongOrNull()?.let { stamp ->
            if (!File(dir, "$stamp.json").exists()) Files.deleteIfExists(File(dir, "$stamp.html").toPath())
        }
        for (file in listOf(File(dir, ".html.tmp"), File(dir, ".json.tmp"), marker)) Files.deleteIfExists(file.toPath())
    }
}
