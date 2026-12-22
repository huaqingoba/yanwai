package dev.jev.wechatmood.hook

import android.content.ContentValues
import android.content.ContentUris
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import dev.jev.wechatmood.core.MoodLog
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

internal object MomentsExporter {
    private const val MAX_MEDIA_BYTES = 100L * 1024L * 1024L
    private const val ROOT = "/storage/emulated/0/Download/言外"
    private const val CANCELLED_MESSAGE = "MOMENTS_EXPORT_CANCELLED"

    private data class Destination(val direct: File?, val relativePath: String)
    private data class MediaFile(val file: File, val extension: String, val kind: MediaKind)
    private val retryGate = MomentsExportRetryGate()

    fun exportOne(
        context: Context,
        moment: SavedMoment,
        cancelled: () -> Boolean,
        history: MomentsExportHistory? = null,
        selectedImageIds: Set<String>? = null,
    ): MomentsExportResult {
        if (cancelled()) return MomentsExportResult(moment, MomentsExportStatus.CANCELLED)
        val root = File(ROOT)
        val authorName = MomentsExportNaming.authorDirectoryName(moment.author.name, moment.author.id)
        val identity = MomentsExportNaming.exportIdentity(moment)
        return try {
            val authorDir = resolveAuthorDirectory(root, authorName, moment.author.id)
            val baseName = MomentsExportNaming.momentDirectoryName(moment)
            val existing = authorDir.listFiles().orEmpty().filter(File::isDirectory)
            val previous = existing.firstOrNull { hasSnsId(it, identity) }
            val incomplete = existing.firstOrNull { it.name.equals(baseName, true) && storedIdentity(it) == null }
            val baseRelativePath = "${Environment.DIRECTORY_DOWNLOADS}/言外/${authorDir.name}/$baseName/"
            val mediaStoreExisting = previous == null && hasMediaStoreSnsId(context, baseRelativePath, identity)
            val directoryName = if (incomplete == null && !mediaStoreExisting && existing.any { it.name.equals(baseName, true) })
                MomentsExportNaming.uniqueDirectoryName(baseName, existing.map(File::getName)) else baseName
            val recordedDirectory = history?.get(identity)?.directory?.let { safeRecordedDirectory(root, it) }
            val postDir = recordedDirectory ?: previous ?: incomplete ?: File(authorDir, directoryName)
            val destination = destination(context, postDir)
            val resources = resources(moment, selectedImageIds)
            if (resources.any { it.mediaId != null }) MomentsSnsMediaCache.ensureIndex(context)
            val saved = ArrayList<MomentsExportMediaFile>()
            val savedPaths = ArrayList<String>()
            val failed = ArrayList<MomentsExportFailure>()
            resources.forEach { resource ->
                if (cancelled()) return MomentsExportResult(moment, MomentsExportStatus.CANCELLED, saved.size, postDir.absolutePath)
                val existingMedia = findExistingMedia(context, destination, resource)
                if (existingMedia != null) {
                    saved += MomentsExportMediaFile(resource, existingMedia)
                    retryGate.recordSuccess(resource.url)
                    return@forEach
                }
                if (!retryGate.shouldAttempt(resource.url)) {
                    failed += MomentsExportFailure(resource, "3 秒内已失败，暂不重试")
                    return@forEach
                }
                var downloaded: MediaFile? = null
                try {
                    val media = acquireMedia(context, resource, cancelled)
                    downloaded = media
                    val fileName = "${resource.fileStem}.${media.extension}"
                    val outputPath = writeFile(context, destination, fileName, { output ->
                        media.file.inputStream().use { input ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                if (cancelled()) throw IOException(CANCELLED_MESSAGE)
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                        }
                    }, cancelled)
                    savedPaths += outputPath
                    saved += MomentsExportMediaFile(resource, fileName)
                    retryGate.recordSuccess(resource.url)
                } catch (error: Throwable) {
                    if (error.message == CANCELLED_MESSAGE || cancelled()) {
                        return MomentsExportResult(moment, MomentsExportStatus.CANCELLED, saved.size, postDir.absolutePath)
                    }
                    retryGate.recordFailure(resource.url)
                    val reason = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName
                    failed += MomentsExportFailure(resource, reason)
                    MoodLog.w("MOMENTS_EXPORT_MEDIA_FAIL snsId=${moment.snsId} kind=${resource.kind} url=${resource.url.take(180)} reason=$reason")
                } finally {
                    downloaded?.file?.delete()
                }
            }
            if (cancelled()) return MomentsExportResult(moment, MomentsExportStatus.CANCELLED, saved.size, postDir.absolutePath)
            val documents = MomentsExportDocumentsBuilder.build(moment, identity, resources, saved, failed)
            val textPath = writeFile(context, destination, "朋友圈.txt", { it.write(documents.text.toByteArray(Charsets.UTF_8)) }, cancelled)
            val markdownPath = writeFile(context, destination, "朋友圈.md", { it.write(documents.markdown.toByteArray(Charsets.UTF_8)) }, cancelled)
            val markerPath = writeFile(context, destination, "snsId.txt", { it.write(identity.toByteArray(Charsets.UTF_8)) }, cancelled)
            val paths = savedPaths + textPath + markdownPath + markerPath
            runCatching { MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null) }
            if (failed.isNotEmpty()) {
                val reason = failed.joinToString("；") { "${it.resource.url.take(100)}：${it.reason}" }
                MoodLog.i("MOMENTS_EXPORT_ITEM snsId=${moment.snsId} canonical=$identity ok=0 media=${saved.size} fail=${failed.size} text=1 dir=${postDir.absolutePath}")
                return MomentsExportResult(moment, MomentsExportStatus.FAILED, saved.size, postDir.absolutePath,
                    message = "${failed.size} 个媒体下载失败：${failed.first().reason}", failureReason = reason)
            }
            MoodLog.i("MOMENTS_EXPORT_ITEM snsId=${moment.snsId} canonical=$identity ok=1 media=${saved.size} text=1 markdown=1 dir=${postDir.absolutePath}")
            MomentsExportResult(moment, MomentsExportStatus.SUCCESS, saved.size, postDir.absolutePath, "已保存")
        } catch (error: Throwable) {
            MoodLog.e("MOMENTS_EXPORT_ITEM snsId=${moment.snsId} canonical=$identity ok=0 media=0 text=0 dir=$ROOT", error)
            MoodLog.e("MOMENTS_EXPORT_ITEM_FAIL snsId=${moment.snsId}", error)
            if (error.message == CANCELLED_MESSAGE || cancelled()) {
                MomentsExportResult(moment, MomentsExportStatus.CANCELLED, directory = ROOT)
            } else {
                val reason = error.message ?: error.javaClass.simpleName
                MomentsExportResult(moment, MomentsExportStatus.FAILED, message = reason, failureReason = reason)
            }
        }
    }

    private fun resources(moment: SavedMoment, selectedImageIds: Set<String>?): List<MomentsExportResource> {
        val content = MomentsDatabaseHistory.loadSnsContentBySnsId(MomentsSnsId.canonical(moment.snsId))
        return MomentsExportResources.forMoment(moment, MomentsContentDecoder.decodeMedia(content), selectedImageIds)
    }

    private fun safeRecordedDirectory(root: File, path: String): File? = runCatching {
        val recorded = File(path).canonicalFile
        if (recorded.path.startsWith(root.canonicalPath + File.separator)) recorded else null
    }.getOrNull()

    private fun resolveAuthorDirectory(root: File, desired: String, authorId: String): File {
        val idPart = MomentsExportNaming.safeSegment(authorId.ifBlank { desired }, 42, "未知作者")
        val match = root.listFiles().orEmpty().firstOrNull { it.isDirectory && it.name.endsWith("_$idPart", true) }
        return match ?: File(root, desired)
    }

    private fun hasSnsId(directory: File, snsId: String): Boolean {
        val identity = MomentsSnsId.canonical(snsId)
        if (identity.isBlank()) return false
        return storedIdentity(directory) == identity
    }

    private fun storedIdentity(directory: File): String? = listOf("snsId.txt", "朋友圈.txt").firstNotNullOfOrNull { name ->
        val file = File(directory, name)
        runCatching {
            if (!file.isFile) null else file.useLines { lines ->
                lines.take(2).firstNotNullOfOrNull { line ->
                    when {
                        line.startsWith("snsId：") -> line.removePrefix("snsId：")
                        line.startsWith("导出标识：") -> line.removePrefix("导出标识：")
                        name == "snsId.txt" -> line
                        else -> null
                    }?.let(MomentsSnsId::canonical)?.takeIf(String::isNotBlank)
                }
            }
        }.getOrNull()
    }

    private fun hasMediaStoreSnsId(context: Context, relativePath: String, snsId: String): Boolean {
        if (Build.VERSION.SDK_INT < 29 || snsId.isBlank()) return false
        return runCatching {
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val columns = arrayOf(MediaStore.MediaColumns._ID)
            context.contentResolver.query(collection, columns,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(relativePath, "snsId.txt"), null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                    val value = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    if (value != null && MomentsSnsId.canonical(value) == MomentsSnsId.canonical(snsId)) return@runCatching true
                }
                false
            } ?: false
        }.getOrDefault(false)
    }

    private fun destination(context: Context, postDirectory: File): Destination {
        val direct = runCatching {
            postDirectory.mkdirs() || postDirectory.isDirectory && postDirectory.canWrite()
        }.getOrDefault(false)
        val relative = "${Environment.DIRECTORY_DOWNLOADS}/言外/${postDirectory.parentFile?.name.orEmpty()}/${postDirectory.name}/"
        if (direct) return Destination(postDirectory, relative)
        MoodLog.w("MOMENTS_EXPORT_WRITE_FAILED dir=${postDirectory.absolutePath} reason=direct_denied")
        if (Build.VERSION.SDK_INT >= 29) return Destination(null, relative)
        throw IOException("无法写入下载目录：${postDirectory.absolutePath}")
    }

    private fun findExistingMedia(context: Context, destination: Destination, resource: MomentsExportResource): String? {
        val prefix = "${resource.fileStem}."
        destination.direct?.listFiles().orEmpty().filter { file -> file.isFile && file.name.startsWith(prefix) }
            .forEach { file ->
                if (file.length() !in 1..MAX_MEDIA_BYTES) return@forEach
                val failure = mediaFailure(readProbe(file), file.length(), resource.kind)
                if (failure == null) return file.name
                if (failure == MomentsMediaValidation.PLACEHOLDER_120 || failure == MomentsMediaValidation.SMALL_ICON) {
                    file.delete()
                }
            }
        if (Build.VERSION.SDK_INT < 29) return null
        return runCatching {
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
            context.contentResolver.query(collection, columns,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
                arrayOf(destination.relativePath), null)?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameColumn) ?: continue
                    if (!name.startsWith(prefix) || cursor.getLong(sizeColumn) !in 1..MAX_MEDIA_BYTES) continue
                    val uri = ContentUris.withAppendedId(collection, cursor.getLong(idColumn))
                    val mediaSize = cursor.getLong(sizeColumn)
                    val probe = context.contentResolver.openInputStream(uri)?.use(::readProbe) ?: continue
                    val failure = mediaFailure(probe, mediaSize, resource.kind)
                    if (failure == null) return@runCatching name
                    if (failure == MomentsMediaValidation.PLACEHOLDER_120 || failure == MomentsMediaValidation.SMALL_ICON) {
                        runCatching { context.contentResolver.delete(uri, null, null) }
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun mediaKind(header: ByteArray): MediaKind? = MomentsExportNaming.mediaExtension(header)?.let {
        if (it == "mp4") MediaKind.VIDEO else MediaKind.IMAGE
    }

    private fun readHeader(input: java.io.InputStream): ByteArray {
        val bytes = ByteArray(32)
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) break
            offset += count
        }
        return bytes.copyOf(offset)
    }

    private fun readProbe(file: File): ByteArray = file.inputStream().use(::readProbe)

    private fun readProbe(input: java.io.InputStream): ByteArray {
        val bytes = ByteArray(64 * 1024)
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) break
            offset += count
        }
        return bytes.copyOf(offset)
    }

    private fun mediaFailure(bytes: ByteArray, size: Long, expectedKind: MediaKind): String? {
        val extension = MomentsMediaKindDetector.kindOf(bytes) ?: return "媒体格式无法识别"
        val actualKind = if (extension == "mp4") MediaKind.VIDEO else MediaKind.IMAGE
        if (actualKind != expectedKind) return "媒体类型与链接不符"
        return MomentsMediaValidation.failureReason(bytes, size)
    }

    private fun acquireMedia(
        context: Context,
        resource: MomentsExportResource,
        cancelled: () -> Boolean,
    ): MediaFile {
        resource.mediaId?.let { id ->
            MomentsSnsMediaCache.find(context, id)?.let { file ->
                copyCachedMedia(context, file, resource.kind, cancelled)?.let { media ->
                    MoodLog.i("MOMENTS_EXPORT_MEDIA_SOURCE source=cache id=$id kind=${resource.kind}")
                    return media
                }
            }
        }
        var lastFailure: Exception? = null
        var placeholderSeen = false
        for (url in resource.allUrls()) {
            for (candidate in MomentsMediaUrlCandidates.forUrl(url)) {
                try {
                    return findCachedMedia(context, candidate, resource.kind)
                        ?: downloadMedia(context, candidate, resource.kind, cancelled)
                } catch (error: Exception) {
                    if (error.message == CANCELLED_MESSAGE || cancelled()) throw error
                    if (error.message == MomentsMediaValidation.PLACEHOLDER_120) placeholderSeen = true
                    lastFailure = error
                }
            }
        }
        if (placeholderSeen) throw IOException(MomentsMediaValidation.PLACEHOLDER_120)
        throw IOException(lastFailure?.message?.takeIf(String::isNotBlank) ?: "媒体地址均不可用")
    }

    private fun copyCachedMedia(context: Context, file: File, expectedKind: MediaKind, cancelled: () -> Boolean): MediaFile? {
        var copy: File? = null
        return try {
            if (cancelled()) throw IOException(CANCELLED_MESSAGE)
            if (file.length() !in 1..MAX_MEDIA_BYTES) return null
            val probe = readProbe(file)
            if (mediaFailure(probe, file.length(), expectedKind) != null) return null
            val extension = MomentsExportNaming.mediaExtension(probe) ?: return null
            val temporary = File.createTempFile("yanwai-sns-", ".$extension", context.cacheDir)
            copy = temporary
            file.inputStream().use { input -> temporary.outputStream().use { output ->
                val buffer = ByteArray(32 * 1024)
                var total = 0L
                while (true) {
                    if (cancelled()) throw IOException(CANCELLED_MESSAGE)
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_MEDIA_BYTES) throw IOException("媒体超过 100 MB")
                    output.write(buffer, 0, count)
                }
            } }
            // The cache can be replaced by WeChat while being read; validate the completed copy too.
            if (mediaFailure(readProbe(temporary), temporary.length(), expectedKind) != null) {
                temporary.delete()
                null
            } else MediaFile(temporary, extension, expectedKind)
        } catch (error: Exception) {
            copy?.delete()
            if (error.message == CANCELLED_MESSAGE || cancelled()) throw error
            null
        }
    }

    private fun writeFile(
        context: Context,
        destination: Destination,
        name: String,
        write: (OutputStream) -> Unit,
        cancelled: (() -> Boolean)? = null,
    ): String {
        destination.direct?.let { directory ->
            val target = File(directory, name)
            val temporary = File(directory, ".$name.part")
            try {
                temporary.outputStream().use(write)
                if (cancelled?.invoke() == true) throw IOException(CANCELLED_MESSAGE)
                if (target.exists()) {
                    val backup = File(directory, ".$name.backup")
                    backup.delete()
                    if (!target.renameTo(backup)) throw IOException("无法暂存旧文件 ${target.name}")
                    if (!temporary.renameTo(target)) {
                        backup.renameTo(target)
                        throw IOException("无法完成 ${target.name}")
                    }
                    backup.delete()
                    return target.absolutePath
                }
                if (!temporary.renameTo(target)) throw IOException("无法完成 ${target.name}")
                return target.absolutePath
            } catch (error: Throwable) {
                temporary.delete()
                if (error.message == CANCELLED_MESSAGE || cancelled?.invoke() == true) throw error
                MoodLog.e("MOMENTS_EXPORT_WRITE_FAILED file=${target.absolutePath}", error)
            }
        }
        if (Build.VERSION.SDK_INT >= 29) return writeMediaStore(context, destination.relativePath, name, write, cancelled)
        throw IOException("下载目录写入失败：$name")
    }

    @androidx.annotation.RequiresApi(29)
    private fun writeMediaStore(
        context: Context,
        relativePath: String,
        name: String,
        write: (OutputStream) -> Unit,
        cancelled: (() -> Boolean)?,
    ): String {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val previous = ArrayList<android.net.Uri>()
        context.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
            arrayOf(relativePath, name), null)?.use { cursor ->
            while (cursor.moveToNext()) previous += ContentUris.withAppendedId(collection, cursor.getLong(0))
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(collection, values)
            ?: throw IOException("MediaStore 无法创建 $name")
        try {
            val output = context.contentResolver.openOutputStream(uri) ?: throw IOException("MediaStore 无法写入 $name")
            output.use(write)
            if (cancelled?.invoke() == true) throw IOException(CANCELLED_MESSAGE)
            val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(context.contentResolver.update(uri, published, null, null) == 1) { "MediaStore 未完成发布：$name" }
            previous.forEach { old -> runCatching { context.contentResolver.delete(old, null, null) } }
            return File(Environment.getExternalStorageDirectory(), relativePath).resolve(name).absolutePath
        } catch (error: Throwable) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            MoodLog.e("MOMENTS_EXPORT_WRITE_FAILED mediaStore=$relativePath/$name", error)
            throw error
        }
    }

    private fun mimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "txt" -> "text/plain"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "avif" -> "image/avif"
        "mp4" -> "video/mp4"
        else -> "application/octet-stream"
    }

    private fun findCachedMedia(context: Context, mediaUrl: String, expectedKind: MediaKind): MediaFile? {
        val tokens = cacheTokens(mediaUrl)
        if (tokens.isEmpty()) return null
        val cache = context.cacheDir
        val roots = buildList {
            if (cache.name == "sns") add(cache)
            cache.listFiles().orEmpty().take(32).filter(File::isDirectory).forEach { account ->
                val sns = File(account, "sns")
                if (sns.isDirectory) add(sns)
            }
        }
        var inspected = 0
        for (root in roots) {
            for (file in root.walkTopDown().maxDepth(8)) {
                if (++inspected > 30_000) return null
                if (!file.isFile || file.length() !in 1..MAX_MEDIA_BYTES) continue
                val name = file.name.lowercase(Locale.ROOT)
                val cacheId = name.removePrefix("snsu_").removePrefix("snst_").substringBeforeLast('.', name)
                if (cacheId !in tokens) continue
                val extension = MomentsExportNaming.mediaExtension(readHeader(file)) ?: continue
                val actualKind = if (extension == "mp4") MediaKind.VIDEO else MediaKind.IMAGE
                if (actualKind != expectedKind) continue
                if (mediaFailure(readProbe(file), file.length(), expectedKind) != null) continue
                val copy = File.createTempFile("yanwai-sns-", ".$extension", context.cacheDir)
                runCatching { file.inputStream().use { input -> copy.outputStream().use(input::copyTo) } }
                    .onSuccess { return MediaFile(copy, extension, actualKind) }
                    .onFailure { copy.delete() }
            }
        }
        return null
    }

    private fun readHeader(file: File): ByteArray = file.inputStream().use { input ->
        val bytes = ByteArray(32)
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) break
            offset += count
        }
        bytes.copyOf(offset)
    }

    private fun cacheTokens(mediaUrl: String): Set<String> {
        val values = LinkedHashSet<String>()
        runCatching {
            val uri = URI(mediaUrl)
            uri.path?.let { path ->
                values += path
                values += path.split('/').filter { it.length >= 8 }
            }
            values += mediaUrl
            uri.rawQuery.orEmpty().split('&').mapNotNull { part ->
                val raw = part.substringAfter('=', "")
                val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                decoded.takeIf { it.length >= 8 }
            }
                .forEach(values::add)
        }
        val tokens = LinkedHashSet<String>()
        values.filter { it.length >= 8 }.forEach { value ->
            tokens += value.lowercase(Locale.ROOT)
            listOf("MD5", "SHA-1", "SHA-256").forEach { algorithm ->
                tokens += MessageDigest.getInstance(algorithm).digest(value.toByteArray(Charsets.UTF_8))
                    .joinToString("") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and 0xff) }
            }
        }
        return tokens
    }

    private fun downloadMedia(context: Context, mediaUrl: String, expectedKind: MediaKind, cancelled: () -> Boolean): MediaFile {
        val connection = URL(mediaUrl).openConnection() as? HttpURLConnection ?: throw IOException("不支持的媒体协议")
        val temporary = File.createTempFile("yanwai-download-", ".tmp", context.cacheDir)
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) MicroMessenger/8.0")
            connection.setRequestProperty("Referer", "https://mmsns.qpic.cn/")
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("HTTP $status")
            if (connection.contentLengthLong > MAX_MEDIA_BYTES) throw IOException("媒体超过 100 MB")
            var total = 0L
            connection.inputStream.use { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        if (cancelled()) throw IOException("MOMENTS_EXPORT_CANCELLED")
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_MEDIA_BYTES) throw IOException("媒体超过 100 MB")
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (total == 0L) throw IOException("媒体内容为空")
            val probe = readProbe(temporary)
            val extension = MomentsExportNaming.mediaExtension(probe) ?: throw IOException("媒体格式无法识别")
            val kind = if (extension == "mp4") MediaKind.VIDEO else MediaKind.IMAGE
            if (kind != expectedKind) throw IOException("媒体类型与链接不符")
            MomentsMediaValidation.failureReason(probe, total)?.let { throw IOException(it) }
            return MediaFile(temporary, extension, kind)
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        } finally {
            connection.disconnect()
        }
    }
}
