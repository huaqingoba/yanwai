package dev.jev.wechatmood.report

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

/** Private, content-addressed image files. No URI grants, network reads, or host media paths. */
object AnalysisExportMediaStore {
    const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 12 * 1024 * 1024
    private const val DIRECTORY = "yanwai_export_media"
    private const val MAX_ENCODED = ((MAX_IMAGE_BYTES + 2) / 3) * 4
    private val header = Regex("^data:image/(jpeg|jpg|png|webp);base64,", RegexOption.IGNORE_CASE)
    private val base64 = Regex("[A-Za-z0-9+/]+={0,2}")
    private val filename = Regex("[a-f0-9]{64}\\.(?:jpg|png|webp)")

    /** Strict alphabet and bounded decoding also protect HTML attribute insertion. */
    fun validImageDataUri(uri: String?): Boolean = dataUriBytes(uri) != null

    fun dataUriBytes(dataUri: String?): ByteArray? {
        if (dataUri == null || dataUri.length > MAX_ENCODED + 40) return null
        val prefix = header.find(dataUri)?.value ?: return null
        val encoded = dataUri.substring(prefix.length)
        if (encoded.isEmpty() || encoded.length > MAX_ENCODED || !base64.matches(encoded)) return null
        val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
            ?.takeIf { it.isNotEmpty() && it.size <= MAX_IMAGE_BYTES } ?: return null
        val mime = prefix.substringAfter("image/").substringBefore(';').lowercase()
        val signatureMatches = when (mime) {
            "png" -> bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
            "jpeg", "jpg" -> bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
            "webp" -> bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
            else -> false
        }
        return bytes.takeIf { signatureMatches }
    }

    fun persist(context: Context, content: AnalysisExportContent): AnalysisExportContent = runCatching {
        persist(File(context.filesDir, DIRECTORY), content)
    }.getOrElse { withoutData(content) }

    /** File overloads keep IO, path validation and lifecycle testable on the JVM. */
    @Synchronized internal fun persist(directory: File, content: AnalysisExportContent): AnalysisExportContent {
        var total = 0L
        return content.copy(media = content.media.take(AnalysisExportContent.MAX_MEDIA).map { media ->
            val uri = media.dataUri ?: return@map media
            val bytes = dataUriBytes(uri) ?: return@map missing(media)
            if (total + bytes.size > MAX_TOTAL_BYTES) return@map missing(media)
            total += bytes.size
            runCatching {
                check(directory.isDirectory || directory.mkdirs())
                val extension = header.find(uri)!!.groupValues[1].lowercase().let { if (it == "jpeg") "jpg" else it }
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                val name = "$hash.$extension"
                val target = safeFile(directory, name) ?: error("无效媒体路径")
                // Repair a truncated file left by an interrupted older write before reusing it.
                if (!target.isFile || target.length() != bytes.size.toLong()) {
                    val draft = File.createTempFile(".image-", ".tmp", directory)
                    try {
                        draft.outputStream().use { it.write(bytes) }
                        if (target.exists()) Files.move(draft.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        else try { Files.move(draft.toPath(), target.toPath()) } catch (_: FileAlreadyExistsException) { }
                    } finally { draft.delete() }
                }
                media.copy(dataUri = null, file = name)
            }.getOrElse { missing(media) }
        })
    }

    fun resolve(context: Context, content: AnalysisExportContent): AnalysisExportContent = runCatching {
        resolve(File(context.filesDir, DIRECTORY), content)
    }.getOrElse { content.copy(media = content.media.map(::missing)) }

    @Synchronized internal fun resolve(directory: File, content: AnalysisExportContent): AnalysisExportContent {
        var total = 0L
        return content.copy(media = content.media.take(AnalysisExportContent.MAX_MEDIA).map { media ->
            runCatching {
                val bytes: ByteArray
                val uri: String
                if (media.dataUri != null) {
                    bytes = dataUriBytes(media.dataUri) ?: return@map missing(media)
                    uri = media.dataUri
                } else {
                    val file = safeFile(directory, media.file) ?: return@map missing(media)
                    if (!file.isFile || file.length() !in 1..MAX_IMAGE_BYTES.toLong()) return@map missing(media)
                    bytes = file.readBytes().takeIf { it.size in 1..MAX_IMAGE_BYTES } ?: return@map missing(media)
                    val mime = if (file.extension == "jpg") "jpeg" else file.extension
                    uri = "data:image/$mime;base64,${Base64.getEncoder().encodeToString(bytes)}"
                }
                if (total + bytes.size > MAX_TOTAL_BYTES) return@map missing(media)
                total += bytes.size
                media.copy(dataUri = uri)
            }.getOrElse { missing(media) }
        })
    }

    fun deleteFiles(context: Context, content: AnalysisExportContent) {
        runCatching {
            // Identical images can be shared by multiple records, even across chat and Moments.
            // apply() updates the preference snapshot before onDropped runs. Never delete a live reference.
            val retained = mutableSetOf<String>()
            listOf("yanwai_chat_analysis_history", "yanwai_moments_analysis_history").forEach { name ->
                val raw = context.getSharedPreferences(name, Context.MODE_PRIVATE).getString("records_v1", null)
                if (!raw.isNullOrBlank()) retained += referencedFiles(JSONObject(raw))
            }
            deleteFiles(File(context.filesDir, DIRECTORY), content, retained)
        }
    }

    @Synchronized internal fun deleteFiles(directory: File, content: AnalysisExportContent,
        retained: Set<String> = emptySet()) {
        content.media.mapNotNull { it.file }.distinct().filterNot { it in retained }.forEach { name ->
            runCatching { safeFile(directory, name)?.delete() }
        }
    }

    internal fun referencedFiles(root: JSONObject): Set<String> = buildSet {
        val posts = root.optJSONObject("posts") ?: return@buildSet
        posts.keys().forEach { key ->
            val entries = posts.optJSONArray(key) ?: return@forEach
            for (index in 0 until entries.length()) {
                AnalysisExportContent.fromJson(entries.optJSONObject(index)?.optString("origin"))
                    ?.media?.mapNotNull { it.file }?.let(::addAll)
            }
        }
    }

    private fun safeFile(directory: File, name: String?): File? {
        if (name == null || !filename.matches(name) || ".." in name || '/' in name || '\\' in name) return null
        return File(directory, name).takeIf { it.canonicalFile.parentFile == directory.canonicalFile }
    }
    private fun missing(media: ExportMedia) = media.copy(kind = "missing", dataUri = null, file = null)
    private fun withoutData(content: AnalysisExportContent) = content.copy(media = content.media.map {
        if (it.dataUri != null) missing(it) else it
    })
}
