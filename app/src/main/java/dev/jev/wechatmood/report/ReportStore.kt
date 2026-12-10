package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisCacheKey
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

internal object ReportStore {
    /** Readers can open a report as soon as its .json exists. Both final files are complete then. */
    @Synchronized fun save(filesDir: File, report: ReportResult): File {
        val root = File(filesDir, "reports")
        val dir = File(root, AnalysisCacheKey.digest(report.talker))
        Files.createDirectories(dir.toPath())
        RandomAccessFile(File(root, ".write.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                val marker = File(dir, ".pending")
                val htmlDraft = File(dir, ".html.tmp")
                val jsonDraft = File(dir, ".json.tmp")
                fun cleanup() {
                    if (!marker.exists()) return
                    marker.readText().toLongOrNull()?.let { stamp ->
                        if (!File(dir, "$stamp.json").exists()) Files.deleteIfExists(File(dir, "$stamp.html").toPath())
                    }
                    for (file in listOf(htmlDraft, jsonDraft, marker)) Files.deleteIfExists(file.toPath())
                }
                cleanup() // Recover a previous writer interrupted between the two atomic moves.
                var stamp = report.createdAt
                while (File(dir, "$stamp.html").exists() || File(dir, "$stamp.json").exists()) stamp++
                val saved = report.copy(createdAt = stamp)
                val html = File(dir, "$stamp.html")
                marker.writeText(stamp.toString())
                try {
                    htmlDraft.writeText(ReportHtml.render(saved))
                    jsonDraft.writeText(saved.toJson().toString(2))
                    Files.move(htmlDraft.toPath(), html.toPath(), ATOMIC_MOVE)
                    Files.move(jsonDraft.toPath(), File(dir, "$stamp.json").toPath(), ATOMIC_MOVE)
                    return html
                } finally {
                    cleanup()
                }
            }
        }
    }
}
