package dev.jev.wechatmood.report

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object ReportImages {
    const val MIME_TYPE = "image/png"
    const val RELATIVE_PATH = "Pictures/Yanwai"
    private val date = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)

    fun filename(contact: String, stamp: Long): String {
        val time = date.format(Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()))
        return "yanwai-report-${ReportDownloads.safeContact(contact)}-$time.png"
    }

    fun analysisFilename(stamp: Long): String {
        val time = date.format(Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()))
        return "yanwai-analysis-$time.png"
    }

    fun saveAnalysis(context: Context, bitmap: Bitmap, stamp: Long): String =
        saveNamed(context, bitmap, analysisFilename(stamp))

    internal fun usesMediaStore(sdk: Int): Boolean = sdk >= 29

    fun requirePermission(context: Context) {
        if (!usesMediaStore(Build.VERSION.SDK_INT) &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            throw SecurityException("未获得写入相册的存储权限，请在系统设置中允许存储权限")
    }

    /** PNG compression and filesystem/MediaStore work run off the UI thread. The caller owns the bitmap. */
    fun save(context: Context, bitmap: Bitmap, contact: String, stamp: Long): String =
        saveNamed(context, bitmap, filename(contact, stamp))

    @Suppress("DEPRECATION")
    private fun saveNamed(context: Context, bitmap: Bitmap, name: String): String {
        requirePermission(context)
        val write: (OutputStream) -> Unit = { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("PNG 图片编码失败")
        }
        if (usesMediaStore(Build.VERSION.SDK_INT)) return publish(context, name, write)
        val pictures = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Yanwai")
        val file = copyToDirectory(pictures, name, write)
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(MIME_TYPE), null)
        return file.absolutePath
    }

    @RequiresApi(29)
    @Suppress("DEPRECATION")
    private fun publish(context: Context, name: String, write: (OutputStream) -> Unit): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_TYPE)
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(images, values) ?: throw IOException("相册无法创建图片")
        try {
            val output = resolver.openOutputStream(uri) ?: throw IOException("无法写入相册")
            output.use(write)
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1) {
                "相册图片未完成发布"
            }
            // Repeated saves may receive a MediaStore suffix; report the actual published filename.
            val columns = arrayOf(MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.DISPLAY_NAME)
            return resolver.query(uri, columns, null, null, null).use { cursor ->
                check(cursor != null && cursor.moveToFirst()) { "无法取得已保存图片的路径" }
                File(Environment.getExternalStorageDirectory(), cursor.getString(0)).resolve(cursor.getString(1)).absolutePath
            }
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            if (error is OutOfMemoryError) throw IOException("生成 PNG 时内存不足，请稍后重试", error)
            throw error
        }
    }

    /** One complete file per save. Numbering is solely for repeated saves, never image segments. */
    @Synchronized internal fun copyToDirectory(directory: File, name: String, write: (OutputStream) -> Unit): File {
        Files.createDirectories(directory.toPath())
        val draft = File.createTempFile(".yanwai-report-", ".tmp", directory)
        try {
            draft.outputStream().use(write)
            var suffix = 0
            while (true) {
                val candidate = if (suffix == 0) name else "${name.removeSuffix(".png")} ($suffix).png"
                val target = File(directory, candidate)
                try {
                    Files.move(draft.toPath(), target.toPath())
                    return target
                } catch (_: FileAlreadyExistsException) { suffix++ }
            }
        } catch (error: OutOfMemoryError) {
            throw IOException("生成 PNG 时内存不足，请稍后重试", error)
        } finally { draft.delete() }
    }
}
