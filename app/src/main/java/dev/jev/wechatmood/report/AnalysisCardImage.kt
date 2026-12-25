package dev.jev.wechatmood.report

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import dev.jev.wechatmood.core.EmotionIndicator
import dev.jev.wechatmood.core.Mood
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil

/** Fixed-pixel native renderer. It measures the entire page before allocating any output bitmap. */
internal object AnalysisCardImage {
    private val ink = Color.rgb(30, 51, 44)
    private val muted = Color.rgb(83, 103, 93)
    private val accent = Color.rgb(23, 107, 83)
    private val line = Color.rgb(216, 227, 220)
    private val soft = Color.rgb(233, 244, 238)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    fun render(mood: Mood, content: AnalysisExportContent? = null, now: Long = System.currentTimeMillis()): Bitmap {
        try {
            val page = Page(mood, content, now)
            val runtime = Runtime.getRuntime()
            val budget = AnalysisCardImagePlan.memoryBudget(runtime.maxMemory(), runtime.totalMemory() - runtime.freeMemory())
            var allocationFailed = false
            for (attempt in AnalysisCardImagePlan.attempts(ceil(page.height.toDouble()).toLong(), budget)) {
                var bitmap: Bitmap? = null
                try {
                    bitmap = Bitmap.createBitmap(attempt.width, attempt.height, Bitmap.Config.ARGB_8888)
                    bitmap.density = Bitmap.DENSITY_NONE
                    bitmap.setHasAlpha(false)
                    val canvas = Canvas(bitmap)
                    canvas.scale(attempt.scale.toFloat(), attempt.scale.toFloat())
                    page.draw(canvas, attempt.scale.toFloat())
                    return bitmap
                } catch (_: OutOfMemoryError) {
                    allocationFailed = true
                    bitmap?.recycle()
                } catch (_: IllegalArgumentException) {
                    allocationFailed = true
                    bitmap?.recycle()
                } catch (error: Throwable) {
                    bitmap?.recycle()
                    throw error
                }
            }
            throw IOException(if (allocationFailed || budget < 4L * 1024 * 1024)
                "生成图片时内存不足，请稍后重试" else "内容过长或可用内存不足，无法生成单张图片")
        } catch (error: OutOfMemoryError) {
            throw IOException("生成图片时内存不足，请稍后重试", error)
        }
    }

    private class Page(mood: Mood, origin: AnalysisExportContent?, now: Long) {
        private val data = AnalysisCardImagePlan.content(mood, origin)
        private val commands = mutableListOf<(Canvas, Float) -> Unit>()
        private val left = AnalysisCardImagePlan.MARGIN.toFloat()
        private val available = AnalysisCardImagePlan.MEDIA_WIDTH
        private var y = 90f
        val height: Float
        private val zone = origin?.zoneId?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
        private fun time(value: Long, format: DateTimeFormatter = date): String =
            if (value <= 0) "" else runCatching { format.format(Instant.ofEpochMilli(value).atZone(zone)) }.getOrDefault("")

        init {
            text("言外 · 分析卡", 25f, accent, medium, gap = 16f)
            text(data.title, 52f, ink, bold, gap = 26f, maxLines = 2)
            val badgeY = y
            rectangle(RectF(left, badgeY, left + available, badgeY + 68), soft, 20f)
            y += 14
            text("主情绪 · ${ExportText.limit(mood.label, 120)}", 32f, accent, bold, x = left + 18,
                width = available - 36, gap = 32f, maxLines = 1)
            val emotions = EmotionIndicator.from(mood.distribution).sortedByDescending { it.value }
            text("主要倾向：" + emotions.take(2).joinToString(" · ") { "${it.label} ${it.percent}" },
                28f, accent, medium, gap = 14f)
            if (mood.risk > 0) text("风险提示 · 等级 ${mood.risk}", 26f, Color.rgb(134, 73, 35), gap = 12f)
            if (mood.intentFailed) text("解读不完整 · 仅供参考", 26f, Color.rgb(134, 73, 35), gap = 12f)
            origin?.let {
                if (it.speaker.isNotBlank()) text("发言方：${ExportText.limit(it.speaker, 500)}", 24f, muted, maxLines = 2)
                if (it.talker.isNotBlank()) text("对象：${ExportText.limit(it.talker, 500)}", 24f, muted, maxLines = 2)
                time(it.createdAt).takeIf(String::isNotBlank)?.let { value -> text("消息时间：$value", 24f, muted) }
            }
            heading("情绪分布")
            text("比例是文本倾向的归一化展示，不代表对真实情绪的确定判断。", 24f, muted, gap = 22f)
            val track = RectF(left, y, left + available, y + 23)
            commands += { canvas, _ ->
                val saved = canvas.save()
                canvas.clipPath(Path().apply { addRoundRect(track, 12f, 12f, Path.Direction.CW) })
                var x = left
                emotions.forEach { emotion ->
                    val next = x + available * emotion.value / 100f
                    canvas.drawRect(x, track.top, next, track.bottom, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = emotion.color })
                    x = next
                }
                canvas.restoreToCount(saved)
            }
            y += 48
            emotions.forEach { emotion ->
                text("${emotion.label}    ${emotion.percent}", 28f, ink, medium, gap = 9f)
                rectangle(RectF(left, y, left + available, y + 9), soft, 5f)
                rectangle(RectF(left, y, left + available * emotion.value / 100f, y + 9), emotion.color, 5f)
                y += 29
            }
            val zero = mood.distribution.filter { it.percent <= 0 }.joinToString("、") { it.label }
            if (zero.isNotBlank()) text("其他（0%）：$zero", 23f, muted)
            data.sections.forEachIndexed { index, section ->
                heading("0${index + 1}  ${section.title}")
                text(section.text, 32f, ink, gap = 8f)
            }
            if (data.original != null) {
                heading("原文与媒体")
                text(data.original, 32f, ink, gap = 18f)
                if (data.quote.isNotBlank()) {
                    text("引用", 25f, accent, medium, gap = 8f)
                    text(data.quote, 28f, muted, x = left + 18, width = available - 18, gap = 16f)
                }
                data.extraLines.forEach { text(it, 28f, ink, gap = 12f) }
                if (data.extraNote.isNotEmpty()) text(data.extraNote, 24f, muted)
                var embedded = 0
                var omitted = 0
                data.media.forEach { media ->
                    if (media.kind == "missing" || media.dataUri == null) {
                        missing(media.caption)
                    } else if (embedded >= AnalysisCardImagePlan.MAX_MEDIA) omitted++
                    else {
                        val bounds = imageBounds(media.dataUri)
                        val size = AnalysisCardImagePlan.fitMedia(bounds?.first ?: 0, bounds?.second ?: 0)
                        if (size.width <= 0 || size.height <= 0) missing(media.caption)
                        else {
                            embedded++
                            val rect = RectF(left + (available - size.width) / 2f, y,
                                left + (available + size.width) / 2f, y + size.height)
                            commands += { canvas, scale -> drawMedia(canvas, media, rect, scale) }
                            y += size.height + 12
                            text(media.caption.ifBlank { "图片" }, 24f, muted, gap = 22f)
                        }
                    }
                }
                if (omitted > 0) text("另有 $omitted 项媒体未导出，请在原消息查看。", 24f, muted)
                if (data.scope.isNotBlank()) text("分析范围：${data.scope}", 24f, muted)
                if (data.supplement.isNotBlank()) text("本次补充：${data.supplement}", 26f, muted)
            }
            if (data.context.isNotEmpty()) {
                heading("参考上下文")
                data.context.forEach { entry ->
                    val meta = listOf(entry.speaker.ifBlank { "发言方未知" }, time(entry.createdAt, clock),
                        if (entry.after) "之后" else "之前").filter(String::isNotBlank).joinToString(" · ")
                    text(meta, 25f, accent, medium, gap = 8f, maxLines = 2)
                    text(entry.text + entry.quoted.takeIf(String::isNotBlank)?.let { "\n引用：$it" }.orEmpty(),
                        28f, ink, gap = 22f, maxLines = 3)
                }
                if (data.contextNote.isNotEmpty()) text(data.contextNote, 24f, muted)
            }
            separator()
            text("仅依据已有消息与分析结果生成，不代表对方的真实想法。请保管好含私人信息的图片。", 23f, muted, gap = 16f)
            text("言外 · 生成于 ${time(now)}", 23f, accent, medium, gap = 0f)
            height = y + 86
        }

        private fun missing(caption: String) {
            text("[媒体] ${caption.ifBlank { "原图未能保存，仅保留描述" }}", 26f, muted, gap = 20f)
        }
        private fun heading(title: String) {
            separator()
            text(title, 35f, accent, bold, gap = 21f)
        }
        private fun separator() {
            y += 23
            rectangle(RectF(left, y, left + available, y + 1.5f), line, 0f)
            y += 30
        }
        private fun rectangle(rect: RectF, color: Int, radius: Float) {
            commands += { canvas, _ -> canvas.drawRoundRect(rect, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }) }
        }
        private fun text(value: String, size: Float, color: Int, typeface: Typeface = regular,
            x: Float = left, width: Int = available, gap: Float = 12f, maxLines: Int = Int.MAX_VALUE) {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                textSize = size; this.color = color; this.typeface = typeface
            }
            val layout = StaticLayout.Builder.obtain(value, 0, value.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).setLineSpacing(8f, 1f)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY).setMaxLines(maxLines)
                .setEllipsize(TextUtils.TruncateAt.END).build()
            val top = y
            commands += { canvas, _ ->
                val save = canvas.save()
                canvas.translate(x, top)
                layout.draw(canvas)
                canvas.restoreToCount(save)
            }
            y += layout.height + gap
        }

        fun draw(canvas: Canvas, scale: Float) {
            canvas.drawRect(0f, 0f, AnalysisCardImagePlan.WIDTH.toFloat(), height, Paint().apply {
                shader = LinearGradient(0f, 0f, 1080f, height, Color.rgb(237, 243, 239), Color.rgb(220, 236, 228), Shader.TileMode.CLAMP)
            })
            val card = RectF(36f, 36f, 1044f, height - 36)
            canvas.drawRoundRect(card, 32f, 32f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
            val saved = canvas.save()
            canvas.clipPath(Path().apply { addRoundRect(card, 32f, 32f, Path.Direction.CW) })
            canvas.drawRect(36f, 36f, 1044f, 46f, Paint().apply { color = accent })
            commands.forEach { it(canvas, scale) }
            canvas.restoreToCount(saved)
        }
    }

    private fun imageBounds(uri: String): Pair<Int, Int>? {
        val bytes = AnalysisExportMediaStore.dataUriBytes(uri) ?: return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return (options.outWidth to options.outHeight).takeIf { it.first > 0 && it.second > 0 }
    }

    private fun drawMedia(canvas: Canvas, media: ExportMedia, rect: RectF, scale: Float) {
        val bytes = AnalysisExportMediaStore.dataUriBytes(media.dataUri)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (sample < (1 shl 29) && (bounds.outWidth / sample > rect.width() * scale * 2 ||
            bounds.outHeight / sample > rect.height() * scale * 2)) sample *= 2
        val bitmap = if (bytes == null) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 })
        try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            if (bitmap == null) {
                paint.color = soft
                canvas.drawRoundRect(rect, 18f, 18f, paint)
                val message = "原图未能读取，仅保留描述"
                paint.color = muted; paint.textSize = 24f; paint.typeface = regular
                canvas.drawText(message, rect.left + 12, rect.top + minOf(40f, rect.height()), paint)
            } else {
                val save = canvas.save()
                canvas.clipPath(Path().apply { addRoundRect(rect, 18f, 18f, Path.Direction.CW) })
                canvas.drawBitmap(bitmap, null, rect, paint)
                canvas.restoreToCount(save)
            }
            paint.color = line; paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.5f
            canvas.drawRoundRect(rect, 18f, 18f, paint)
        } finally { bitmap?.recycle() }
    }
}
