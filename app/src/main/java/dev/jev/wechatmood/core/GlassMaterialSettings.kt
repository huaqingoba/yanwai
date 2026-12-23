package dev.jev.wechatmood.core

/** User-facing liquid-glass controls shared by the app and the injected host process. */
data class GlassMaterialSettings(
    val transparency: Int = DEFAULT_TRANSPARENCY,
    val blur: Int = DEFAULT_BLUR,
    val backgroundOpacity: Int = DEFAULT_BACKGROUND_OPACITY,
    val refraction: Int = DEFAULT_REFRACTION,
    val thickness: Int = DEFAULT_THICKNESS,
    val highlight: Int = DEFAULT_HIGHLIGHT,
    val press: Int = DEFAULT_PRESS,
    val dispersion: Boolean = DEFAULT_DISPERSION,
    val advanced: Boolean = DEFAULT_ADVANCED,
) {
    val normalized: GlassMaterialSettings
        get() = copy(
            transparency = normalize(transparency, TRANSPARENCY_RANGE),
            blur = normalize(blur, BLUR_RANGE),
            backgroundOpacity = normalize(backgroundOpacity, BACKGROUND_OPACITY_RANGE),
            refraction = normalize(refraction, REFRACTION_RANGE),
            thickness = normalize(thickness, THICKNESS_RANGE),
            highlight = normalize(highlight, HIGHLIGHT_RANGE),
            press = normalize(press, PRESS_RANGE),
        )

    /** AuraPlayer's liquid_glass value 100 means one 3dp base blur radius. */
    /** Aura's RenderEffect radius is 3dp at material value 100; CPU uses this as Gaussian sigma. */
    fun blurSigmaDp(): Float = BLUR_BASE_DP * normalized.blur / 100f
    /** Alpha is the surface's own base tint multiplied by the AuraPlayer 0–250 scale. */
    fun backgroundOpacityPercent(baseAlpha: Float = DEFAULT_TINT_BASE_ALPHA): Int =
        (baseAlpha.coerceIn(0f, 1f) * normalized.backgroundOpacity).toInt().coerceIn(0, 100)
    fun pressMultiplier(progress: Float): Float = 1f + progress.coerceIn(0f, 1f) * .3f * normalized.press / 100f
    fun refractionAmountPx(density: Float, pressProgress: Float = 0f): Float =
        REFRACTION_BASE_DP * normalized.refraction / 100f * pressMultiplier(pressProgress) * density
    fun refractionHeightPx(density: Float, pressProgress: Float = 0f): Float =
        REFRACTION_HEIGHT_BASE_DP * normalized.thickness / 100f * pressMultiplier(pressProgress) * density
    fun chromaticAberration(): Float = if (normalized.dispersion) 1f else 0f
    fun highlightAmount(baseAlpha: Float = 1f): Float =
        (baseAlpha.coerceIn(0f, 1f) * normalized.highlight / 100f).coerceIn(0f, 1f)
    fun transparencyAmount(): Float = normalized.transparency / 100f

    fun write(editor: android.content.SharedPreferences.Editor): android.content.SharedPreferences.Editor =
        editor.putInt(KEY_TRANSPARENCY, normalized.transparency)
            .putInt(KEY_BLUR, normalized.blur)
            .putInt(KEY_BACKGROUND_OPACITY, normalized.backgroundOpacity)
            .putInt(KEY_REFRACTION, normalized.refraction)
            .putInt(KEY_THICKNESS, normalized.thickness)
            .putInt(KEY_HIGHLIGHT, normalized.highlight)
            .putInt(KEY_PRESS, normalized.press)
            .putBoolean(KEY_DISPERSION, normalized.dispersion)
            .putBoolean(KEY_ADVANCED, normalized.advanced)

    fun put(bundle: android.os.Bundle): android.os.Bundle = bundle.apply {
        val value = normalized
        putInt(KEY_TRANSPARENCY, value.transparency)
        putInt(KEY_BLUR, value.blur)
        putInt(KEY_BACKGROUND_OPACITY, value.backgroundOpacity)
        putInt(KEY_REFRACTION, value.refraction)
        putInt(KEY_THICKNESS, value.thickness)
        putInt(KEY_HIGHLIGHT, value.highlight)
        putInt(KEY_PRESS, value.press)
        putBoolean(KEY_DISPERSION, value.dispersion)
        putBoolean(KEY_ADVANCED, value.advanced)
    }

    companion object {
        const val KEY_TRANSPARENCY = "glass_material_transparency"
        const val KEY_BLUR = "glass_material_blur"
        const val KEY_BACKGROUND_OPACITY = "glass_material_background_opacity"
        const val KEY_REFRACTION = "glass_material_refraction"
        const val KEY_THICKNESS = "glass_material_thickness"
        const val KEY_HIGHLIGHT = "glass_material_highlight"
        const val KEY_PRESS = "glass_material_press"
        const val KEY_DISPERSION = "glass_material_dispersion"
        const val KEY_ADVANCED = "glass_material_advanced"
        const val DEFAULT_TRANSPARENCY = 82
        const val DEFAULT_BLUR = 100
        const val DEFAULT_BACKGROUND_OPACITY = 100
        const val DEFAULT_REFRACTION = 100
        const val DEFAULT_THICKNESS = 100
        const val DEFAULT_HIGHLIGHT = 100
        const val DEFAULT_PRESS = 100
        const val DEFAULT_DISPERSION = true
        const val DEFAULT_ADVANCED = false
        const val BLUR_BASE_DP = 3f
        const val REFRACTION_HEIGHT_BASE_DP = 24f
        const val REFRACTION_BASE_DP = 24f
        const val DEFAULT_TINT_BASE_ALPHA = .8f
        val TRANSPARENCY_RANGE = 0..100
        val BLUR_RANGE = 0..300
        val BACKGROUND_OPACITY_RANGE = 0..250
        val REFRACTION_RANGE = 0..200
        val THICKNESS_RANGE = 0..200
        val HIGHLIGHT_RANGE = 0..200
        val PRESS_RANGE = 0..200
        val DEFAULT = GlassMaterialSettings()
        val KEYS = setOf(KEY_TRANSPARENCY, KEY_BLUR, KEY_BACKGROUND_OPACITY, KEY_REFRACTION,
            KEY_THICKNESS, KEY_HIGHLIGHT, KEY_PRESS, KEY_DISPERSION, KEY_ADVANCED)

        fun read(read: (String) -> Any?): GlassMaterialSettings = GlassMaterialSettings(
            transparency = int(read(KEY_TRANSPARENCY), DEFAULT_TRANSPARENCY),
            blur = int(read(KEY_BLUR), DEFAULT_BLUR),
            backgroundOpacity = int(read(KEY_BACKGROUND_OPACITY), DEFAULT_BACKGROUND_OPACITY),
            refraction = int(read(KEY_REFRACTION), DEFAULT_REFRACTION),
            thickness = int(read(KEY_THICKNESS), DEFAULT_THICKNESS),
            highlight = int(read(KEY_HIGHLIGHT), DEFAULT_HIGHLIGHT),
            press = int(read(KEY_PRESS), DEFAULT_PRESS),
            dispersion = read(KEY_DISPERSION) as? Boolean ?: DEFAULT_DISPERSION,
            advanced = read(KEY_ADVANCED) as? Boolean ?: DEFAULT_ADVANCED,
        ).normalized

        private fun int(value: Any?, fallback: Int) = (value as? Number)?.toInt() ?: fallback
        private fun normalize(value: Int, range: IntRange) = value.coerceIn(range.first, range.last)
    }
}

/** Gesture helper: previews stay in memory until release, then failed saves roll back. */
internal class GlassMaterialEdit(
    initial: GlassMaterialSettings,
    private val save: (GlassMaterialSettings) -> Boolean,
    private val preview: (GlassMaterialSettings) -> Unit,
    private val result: (Boolean) -> Unit,
) {
    var saved = initial.normalized
        private set
    var value = saved
        private set
    private var dragging = false

    fun start() { dragging = true }
    fun change(next: GlassMaterialSettings) {
        value = next.normalized
        preview(value)
        if (!dragging) commit()
    }
    fun finish() { dragging = false; commit() }
    fun replaceSaved(next: GlassMaterialSettings) {
        saved = next.normalized
        value = saved
        preview(saved)
    }
    private fun commit() {
        if (value == saved) return
        val accepted = runCatching { save(value) }.getOrDefault(false)
        if (accepted) saved = value else { value = saved; preview(value) }
        result(accepted)
    }
}
