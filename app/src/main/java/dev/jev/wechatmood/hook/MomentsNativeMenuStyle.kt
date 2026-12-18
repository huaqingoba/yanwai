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

/** The two WeChat 8.0.78 menu trees share icons and divider, but swap the comment cell/label IDs. */
internal data class MomentsNativeMenuIds(
    val name: String,
    val root: Int,
    val likeCell: Int,
    val likeIcon: Int,
    val likeLabel: Int,
    val commentCell: Int,
    val commentIcon: Int,
    val commentLabel: Int,
    val divider: Int,
) {
    fun matches(rootId: Int, likeCellId: Int, likeIconId: Int, likeLabelId: Int,
        commentCellId: Int, commentIconId: Int, commentLabelId: Int, dividerId: Int): Boolean =
        root == rootId && likeCell == likeCellId && likeIcon == likeIconId && likeLabel == likeLabelId &&
            commentCell == commentCellId && commentIcon == commentIconId && commentLabel == commentLabelId &&
            divider == dividerId
}

internal object MomentsNativeMenuLayouts {
    val timeline = MomentsNativeMenuIds(
        name = "timeline",
        root = 0x7f0a02e9,
        likeCell = 0x7f0a031e,
        likeIcon = 0x7f0a031d,
        likeLabel = 0x7f0a031f,
        commentCell = 0x7f0a02f8,
        commentIcon = 0x7f0a02ee,
        commentLabel = 0x7f0a02f9,
        divider = 0x7f0a1a47,
    )
    val detail = timeline.copy(
        name = "detail",
        commentCell = 0x7f0a02ef,
        commentLabel = 0x7f0a02f8,
    )
    val all = listOf(timeline, detail)

    fun resolve(rootId: Int, likeCellId: Int, likeIconId: Int, likeLabelId: Int,
        commentCellId: Int, commentIconId: Int, commentLabelId: Int, dividerId: Int): MomentsNativeMenuIds? =
        all.firstOrNull { ids -> ids.matches(rootId, likeCellId, likeIconId, likeLabelId,
            commentCellId, commentIconId, commentLabelId, dividerId) }
}
