package dev.jev.wechatmood.hook

import android.graphics.Typeface
import android.view.View
import android.widget.TextView

/** App glass palette and shared typography for both native and extension rows. */
internal data class MomentsNativeMenuStyle(
    val fillColor: Int,
    val fillSource: String,
    val cornerRadiusPx: Float,
    val radiusSource: String,
    val likeText: TextStyle,
    val commentText: TextStyle,
    val dividerColor: Int,
    val dividerSource: String,
    val dividerWidth: Int,
    val dividerHeight: Int,
) {
    data class TextStyle(val color: Int, val sizePx: Float, val typeface: Typeface?)

    companion object {
        fun read(
            root: android.view.ViewGroup,
            likeLabel: TextView?,
            commentLabel: TextView?,
            divider: View?,
            darkTheme: Boolean,
            density: Float,
        ): MomentsNativeMenuStyle {
            val color = MomentsGlassPalette.ink(darkTheme)
            val reference = commentLabel ?: likeLabel
            val text = TextStyle(color, MomentsGlassPalette.TEXT_SIZE_SP * density,
                reference?.typeface ?: Typeface.DEFAULT)
            val dividerParams = divider?.layoutParams
            val dividerHeight = divider?.height?.takeIf { it > 0 }
                ?: dividerParams?.height?.takeIf { it > 0 }
                ?: (density * 24f).toInt().coerceAtLeast(1)
            return MomentsNativeMenuStyle(
                fillColor = MomentsGlassPalette.fill(darkTheme),
                fillSource = if (darkTheme) "appGlassDark" else "appGlassLight",
                cornerRadiusPx = MomentsGlassPalette.PANEL_RADIUS_DP * density,
                radiusSource = "appLiquidGlass",
                likeText = text.copy(typeface = likeLabel?.typeface ?: text.typeface),
                commentText = text.copy(typeface = commentLabel?.typeface ?: text.typeface),
                dividerColor = MomentsGlassPalette.divider(darkTheme),
                dividerSource = if (darkTheme) "appMintDark" else "appMintLight",
                dividerWidth = (density + .5f).toInt().coerceAtLeast(1),
                dividerHeight = dividerHeight,
            )
        }
    }
}
