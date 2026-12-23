package dev.jev.wechatmood.hook

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import dev.jev.wechatmood.core.GlassPreviewBackdrop
import dev.jev.wechatmood.core.GlassPreviewBackdropPayload
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.LinkedHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Captures only a bounded, unobscured chat decor snapshot and forwards it to the app process. */
internal object ChatPreviewBackdrop {
    private const val CAPTURE_DELAY_MS = 450L
    private const val OBSCURED_RETRY_MS = 1_500L
    private const val UPLOAD_RETRY_MS = 5_000L
    private const val REFRESH_INTERVAL_MS = 30_000L
    private const val FAILURE_LOG_INTERVAL_MS = 60_000L
    private val main = Handler(Looper.getMainLooper())
    private val uploadedAt = LinkedHashMap<String, Long>()
    private val uploading = mutableSetOf<String>()
    private var pending: Pending? = null
    private var lastFailureLogAt = -FAILURE_LOG_INTERVAL_MS
    private val worker = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(1), { task ->
            Thread(task, "YanwaiChatPreviewBackdrop").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        })

    private data class Pending(val activity: WeakReference<Activity>, val talker: String, val task: Runnable)

    /** Called after a chat scope is recognized. A successful chat refreshes at most once per 30 seconds. */
    fun observe(activity: Activity, talker: String?) {
        if (Looper.myLooper() !== Looper.getMainLooper()) {
            main.post { observe(activity, talker) }
            return
        }
        if (talker.isNullOrBlank()) {
            onNoVisibleChat(activity)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val recent = uploadedAt[talker]?.let { now - it < REFRESH_INTERVAL_MS } == true
        if (talker in uploading) return
        schedule(activity, talker, if (recent) REFRESH_INTERVAL_MS - (now - uploadedAt.getValue(talker))
            else CAPTURE_DELAY_MS)
    }

    fun onNoVisibleChat(activity: Activity) {
        if (Looper.myLooper() !== Looper.getMainLooper()) {
            main.post { onNoVisibleChat(activity) }
            return
        }
        if (pending?.activity?.get() === activity) cancelPending()
    }

    fun onActivityPaused(activity: Activity) = onNoVisibleChat(activity)

    private fun schedule(activity: Activity, talker: String, delayMs: Long) {
        pending?.let { current ->
            if (current.activity.get() === activity && current.talker == talker) return
        }
        cancelPending()
        lateinit var task: Runnable
        task = Runnable {
            if (pending?.task !== task) return@Runnable
            pending = null
            captureIfReady(activity, talker)
        }
        pending = Pending(WeakReference(activity), talker, task)
        main.postDelayed(task, delayMs.coerceAtLeast(0L))
    }

    private fun cancelPending() {
        pending?.let { main.removeCallbacks(it.task) }
        pending = null
    }

    private fun captureIfReady(activity: Activity, talker: String) {
        if (!MessageSniffer.isCurrentChat(activity, talker)) return
        val root = activity.window?.decorView
        if (root == null || activity.isFinishing || activity.isDestroyed || !root.isAttachedToWindow ||
            root.width <= 0 || root.height <= 0 || !activity.hasWindowFocus() || !root.hasWindowFocus()) {
            // Dialog and focusable popup windows own another focused window. Do not sample while
            // the reply drawer or another popup is visible; retry after it closes.
            schedule(activity, talker, OBSCURED_RETRY_MS)
            return
        }
        val size = GlassPreviewBackdrop.captureSize(root.width, root.height) ?: run {
            schedule(activity, talker, OBSCURED_RETRY_MS)
            return
        }
        val bitmap = try {
            Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888).also { image ->
                val canvas = Canvas(image)
                canvas.scale(size.width.toFloat() / root.width, size.height.toFloat() / root.height)
                FrostedAnalysisView.withGpuCaptureExcluded(root) { root.draw(canvas) }
            }
        } catch (error: Throwable) {
            logFailure("CAPTURE_FAILED", error)
            schedule(activity, talker, OBSCURED_RETRY_MS)
            return
        }
        if (!uploading.add(talker)) {
            bitmap.recycle()
            return
        }
        val capturedAt = System.currentTimeMillis()
        try {
            worker.execute {
                var sent = false
                var payloadBytes = 0
                try {
                    val jpeg = encodeJpeg(bitmap)
                    payloadBytes = jpeg.size
                    val payload = GlassPreviewBackdropPayload(jpeg, capturedAt, size.width, size.height)
                    check(payload.isValid()) { "Compressed chat image exceeds its size limit" }
                    val result = SettingsTransport.call(activity.applicationContext,
                        "glass_preview_bg_put", null, payload.toBundle())
                    check(result?.getBoolean("saved") == true) { "App did not save chat preview image" }
                    sent = true
                } catch (error: Throwable) {
                    logFailure("UPLOAD_FAILED", error)
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    main.post {
                        uploading.remove(talker)
                        if (sent) {
                            uploadedAt[talker] = SystemClock.elapsedRealtime()
                            while (uploadedAt.size > 32) uploadedAt.remove(uploadedAt.keys.first())
                            MoodLog.i("GLASS_PREVIEW_BG_SAVED bytes=$payloadBytes w=${size.width} h=${size.height}")
                        }
                        if (MessageSniffer.isCurrentChat(activity, talker)) {
                            schedule(activity, talker, if (sent) REFRESH_INTERVAL_MS else UPLOAD_RETRY_MS)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            if (!bitmap.isRecycled) bitmap.recycle()
            uploading.remove(talker)
            logFailure("QUEUE_FAILED", error)
            schedule(activity, talker, UPLOAD_RETRY_MS)
        }
    }

    private fun encodeJpeg(bitmap: Bitmap): ByteArray {
        val output = ByteArrayOutputStream()
        for (quality in intArrayOf(82, 76, 70, 64, 58, 52)) {
            output.reset()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) { "JPEG compression failed" }
            if (output.size() <= GlassPreviewBackdrop.MAX_JPEG_BYTES) return output.toByteArray()
        }
        error("JPEG exceeds the Binder payload limit")
    }

    @Synchronized private fun logFailure(stage: String, error: Throwable) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFailureLogAt < FAILURE_LOG_INTERVAL_MS) return
        lastFailureLogAt = now
        MoodLog.w("GLASS_PREVIEW_BG_${stage} reason=${error.javaClass.simpleName}")
    }
}
