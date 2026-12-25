package dev.jev.wechatmood.core

import android.content.SharedPreferences
import android.os.Bundle

data class PanelStyleSettings(
    val transparency: Int = DEFAULT_TRANSPARENCY,
    val blur: Int = DEFAULT_BLUR,
) {
    val normalized: PanelStyleSettings
        get() = copy(transparency = transparency.coerceIn(0, 100), blur = blur.coerceIn(0, 100))
    /** Keep a visible base tint even at maximum transparency so background shapes cannot show through. */
    val surfaceAlpha: Float get() = ((100 - normalized.transparency) / 100f)
        .coerceAtLeast(SURFACE_ALPHA_MIN)
    val blurSigmaDp: Float get() = normalized.blur / 100f * BLUR_MAX_SIGMA_DP

    /** Window blur uses a wider radius range than the CPU-prepared analysis-card sigma. */
    fun windowBlurRadiusPx(density: Float,
        maximumRadiusPx: Int = (BLUR_MAX_WINDOW_DP * density).toInt()): Int =
        (normalized.blur / 100f * BLUR_MAX_WINDOW_DP * density).toInt()
            .coerceIn(0, maximumRadiusPx.coerceAtLeast(0))

    private fun persist(putInt: (String, Int) -> Unit) {
        val value = normalized
        putInt(KEY_TRANSPARENCY, value.transparency)
        putInt(KEY_BLUR, value.blur)
    }

    fun write(editor: SharedPreferences.Editor): SharedPreferences.Editor = editor.also { output ->
        persist { key, value -> output.putInt(key, value) }
    }

    fun put(bundle: Bundle): Bundle = bundle.apply {
        persist { key, value -> putInt(key, value) }
    }

    internal fun writeTo(putInt: (String, Int) -> Unit) = persist(putInt)

    companion object {
        const val KEY_TRANSPARENCY = "panel_transparency"
        const val KEY_BLUR = "panel_blur"
        const val DEFAULT_TRANSPARENCY = 20
        const val DEFAULT_BLUR = 30
        const val BLUR_MAX_SIGMA_DP = 12f
        const val BLUR_MAX_WINDOW_DP = 120f
        const val SURFACE_ALPHA_MIN = .5f
        val DEFAULT = PanelStyleSettings()
        val KEYS = setOf(KEY_TRANSPARENCY, KEY_BLUR)

        fun read(read: (String) -> Any?): PanelStyleSettings = PanelStyleSettings(
            transparency = (read(KEY_TRANSPARENCY) as? Number)?.toInt() ?: DEFAULT_TRANSPARENCY,
            blur = (read(KEY_BLUR) as? Number)?.toInt() ?: DEFAULT_BLUR,
        ).normalized
    }
}

internal class PanelAppearanceEdit(
    initial: PanelStyleSettings,
    private val save: (PanelStyleSettings) -> Boolean,
    private val preview: (PanelStyleSettings) -> Unit,
    private val result: (Boolean) -> Unit,
) {
    var saved = initial.normalized
        private set
    var value = saved
        private set
    private var dragging = false

    fun start() { dragging = true }
    fun change(next: PanelStyleSettings) {
        value = next.normalized
        preview(value)
        if (!dragging) commit()
    }
    fun finish() { dragging = false; commit() }
    private fun commit() {
        if (value == saved) return
        val accepted = runCatching { save(value) }.getOrDefault(false)
        if (accepted) saved = value else { value = saved; preview(value) }
        result(accepted)
    }
}
