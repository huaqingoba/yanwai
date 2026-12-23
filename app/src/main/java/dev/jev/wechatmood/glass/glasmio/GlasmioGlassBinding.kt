/* SPDX-License-Identifier: Apache-2.0. Adapted from NEORUAA/Glasmio. */
package dev.jev.wechatmood.glass.glasmio

import android.view.View
import dev.jev.wechatmood.glass.GpuGlassBackdrop
import dev.jev.wechatmood.glass.LiveGlassBackdropBinding
import dev.jev.wechatmood.glass.LiquidGlass
import java.lang.ref.WeakReference

internal object GlasmioBackendPolicy {
    fun useGpu(apiLevel: Int, hardwareAccelerated: Boolean) = apiLevel >= 31 && hardwareAccelerated
}

/** GPU-first local-window binding; CPU fallback is one small target capture at a time. */
internal class GlasmioGlassBinding(
    target: View,
    source: View,
    private val drawable: GlasmioGlassDrawable,
    private val material: GlasmioMaterial,
    private val settingsProvider: () -> dev.jev.wechatmood.core.GlassMaterialSettings,
) : View.OnAttachStateChangeListener, AutoCloseable {
    private val targetReference = WeakReference(target)
    private val sourceReference = WeakReference(source)
    private var gpu: GpuGlassBackdrop? = null
    private var cpu: LiveGlassBackdropBinding? = null
    private var closed = false

    init {
        target.addOnAttachStateChangeListener(this)
        if (target.isAttachedToWindow) bind()
    }

    override fun onViewAttachedToWindow(v: View) { bind() }

    override fun onViewDetachedFromWindow(v: View) {
        gpu?.close()
        gpu = null
        cpu?.close()
        cpu = null
        drawable.setGpuBackdrop(null)
    }

    private fun bind() {
        if (closed) return
        releaseBackend()
        val target = targetReference.get() ?: return
        val source = sourceReference.get() ?: return
        if (GlasmioBackendPolicy.useGpu(android.os.Build.VERSION.SDK_INT, target.isHardwareAccelerated)) {
            var pendingFallback = false
        val backend = LiquidGlass.glasmioGpuBackdrop(target, source, drawable.gpuRadiusPx(), material, settingsProvider) {
                pendingFallback = true
                if (gpu != null) switchToCpu()
            }
            gpu = backend
            if (backend != null && !pendingFallback) {
                drawable.setGpuBackdrop(backend)
                backend.setPressProgress(0f)
                backend.updateVisibility()
                return
            }
        }
        switchToCpu()
    }

    private fun switchToCpu() {
        gpu?.close()
        gpu = null
        drawable.setGpuBackdrop(null)
        if (cpu == null) {
            val target = targetReference.get() ?: return
            val source = sourceReference.get() ?: return
            cpu = LiveGlassBackdropBinding(target, source, drawable, intervalMs = 600L)
        }
        cpu?.updateVisibility()
        drawable.invalidateSelf()
    }

    private fun releaseBackend() {
        gpu?.close(); gpu = null
        cpu?.close(); cpu = null
        drawable.setGpuBackdrop(null)
        drawable.setBackdrop(null)
    }

    fun refreshMaterial() {
        if (gpu?.refreshMaterial() != true) gpu?.requestRecord("glasmio-material")
        cpu?.setSuspended(false)
        drawable.invalidateSelf()
    }

    override fun close() {
        if (closed) return
        closed = true
        releaseBackend()
        targetReference.get()?.removeOnAttachStateChangeListener(this)
        targetReference.clear()
        sourceReference.clear()
    }
}
