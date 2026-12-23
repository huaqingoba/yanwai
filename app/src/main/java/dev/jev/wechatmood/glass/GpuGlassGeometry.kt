package dev.jev.wechatmood.glass

import dev.jev.wechatmood.core.GlassMaterialSettings
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Pure geometry and capability policy shared by the RenderNode backend and JVM tests. */
internal object GpuGlassGeometry {
    data class Rect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    data class Geometry(
        val targetLeftInSource: Float,
        val targetTopInSource: Float,
        val region: Rect,
        val drawX: Float,
        val drawY: Float,
    )

    data class NodeSize(val width: Int, val height: Int)

    data class Uniforms(
        val sizeWidth: Float,
        val sizeHeight: Float,
        val offsetX: Float,
        val offsetY: Float,
        val cornerRadius: Float,
        val refractionHeight: Float,
        val refractionAmount: Float,
        val depthEffect: Float,
        val density: Float,
        val blurRadius: Float,
        val chromaticAberration: Float = 0f,
        val highlightStrength: Float = 0f,
        val transparency: Float = 1f,
    )

    enum class EffectTier { CPU, BLUR_ONLY, BLUR_LENS }

    fun compute(
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        targetLeftInSource: Float,
        targetTopInSource: Float,
        bleedPx: Float,
    ): Geometry? {
        if (sourceWidth <= 0 || sourceHeight <= 0 || targetWidth <= 0 || targetHeight <= 0 ||
            !targetLeftInSource.isFinite() || !targetTopInSource.isFinite() ||
            !bleedPx.isFinite() || bleedPx < 0f) return null

        val requested = Rect(
            targetLeftInSource - bleedPx,
            targetTopInSource - bleedPx,
            targetLeftInSource + targetWidth + bleedPx,
            targetTopInSource + targetHeight + bleedPx,
        )
        val region = Rect(
            max(0f, requested.left),
            max(0f, requested.top),
            min(sourceWidth.toFloat(), requested.right),
            min(sourceHeight.toFloat(), requested.bottom),
        )
        if (!region.left.isFinite() || !region.top.isFinite() || !region.right.isFinite() ||
            !region.bottom.isFinite() || region.width < 1f || region.height < 1f) return null

        return Geometry(
            targetLeftInSource = targetLeftInSource,
            targetTopInSource = targetTopInSource,
            region = region,
            drawX = region.left - targetLeftInSource,
            drawY = region.top - targetTopInSource,
        )
    }

    fun nodeSize(region: Rect, scaleFactor: Float): NodeSize? {
        if (!isSupportedScale(scaleFactor) || !region.width.isFinite() || !region.height.isFinite() ||
            region.width < 1f || region.height < 1f) return null
        return NodeSize(
            width = ceil(region.width * scaleFactor).toInt().coerceAtLeast(1),
            height = ceil(region.height * scaleFactor).toInt().coerceAtLeast(1),
        )
    }

    fun isSupportedScale(scaleFactor: Float): Boolean = scaleFactor == 1f || scaleFactor == .5f

    fun effectTier(api: Int, hardware: Boolean): EffectTier = when {
        !hardware || api < 31 -> EffectTier.CPU
        api < 33 -> EffectTier.BLUR_ONLY
        else -> EffectTier.BLUR_LENS
    }

    fun uniforms(
        targetWidth: Int,
        targetHeight: Int,
        geometry: Geometry,
        radiusPx: Float,
        density: Float,
        scaleFactor: Float = 1f,
        material: GlassMaterialSettings = GlassMaterialSettings.DEFAULT,
        pressed: Boolean = false,
    ): Uniforms {
        require(isSupportedScale(scaleFactor))
        require(targetWidth > 0 && targetHeight > 0)
        require(radiusPx.isFinite() && density.isFinite() && density > 0f)
        val scaledDensity = density * scaleFactor
        val normalized = material.normalized
        return Uniforms(
            sizeWidth = targetWidth * scaleFactor,
            sizeHeight = targetHeight * scaleFactor,
            offsetX = geometry.drawX * scaleFactor,
            offsetY = geometry.drawY * scaleFactor,
            cornerRadius = GlassMaterial.radius(targetWidth.toFloat(), targetHeight.toFloat(), radiusPx) * scaleFactor,
            refractionHeight = normalized.refractionHeightPx(scaledDensity),
            refractionAmount = -normalized.refractionAmountPx(scaledDensity, pressed),
            depthEffect = 0f,
            density = scaledDensity,
            blurRadius = normalized.blurSigmaDp() * scaledDensity,
            chromaticAberration = normalized.chromaticAberration(),
            highlightStrength = normalized.highlightAmount(),
            transparency = normalized.transparencyAmount(),
        )
    }
}
