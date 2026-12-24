package dev.jev.wechatmood.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.Closeable

internal class AnalysisRootCaptureRaster(val bitmap: Bitmap) {
    val canvas = Canvas(bitmap)
}

internal class AnalysisRootCaptureBuffer<T : Any>(
    private val create: (Int, Int) -> T,
    private val matches: (T, Int, Int) -> Boolean,
    private val dispose: (T) -> Unit,
) {
    private var available: T? = null
    private var generation = 0L

    @Synchronized fun acquire(width: Int, height: Int): Lease<T> {
        val cached = available
        available = null
        val value = if (cached != null && matches(cached, width, height)) cached else {
            cached?.let(dispose)
            create(width, height)
        }
        val acquiredGeneration = generation
        return Lease(value) { returned ->
            synchronized(this) {
                if (generation == acquiredGeneration && available == null) available = returned
                else dispose(returned)
            }
        }
    }

    @Synchronized fun clear() {
        generation++
        available?.let(dispose)
        available = null
    }

    class Lease<T : Any> internal constructor(val value: T, private val release: (T) -> Unit) : Closeable {
        private var closed = false
        @Synchronized override fun close() {
            if (closed) return
            closed = true
            release(value)
        }
    }
}
