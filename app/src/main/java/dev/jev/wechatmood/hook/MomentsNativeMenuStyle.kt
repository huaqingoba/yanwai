package dev.jev.wechatmood.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/** Native colors and typography sampled from WeChat's existing Moments action row. */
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

    fun joinedBackground(top: Boolean): GradientDrawable {
        val radius = cornerRadiusPx.coerceAtLeast(0f)
        val corners = if (top) {
            floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        } else {
            floatArrayOf(0f, 0f, 0f, 0f, radius, radius, radius, radius)
        }
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadii = corners
        }
    }

    companion object {
        fun read(
            root: ViewGroup,
            likeLabel: TextView?,
            commentLabel: TextView?,
            divider: View?,
            darkTheme: Boolean,
            density: Float,
        ): MomentsNativeMenuStyle {
            val background = root.background
            val directFill = directColor(background, root.drawableState)
            val sampledFill = if (directFill == null) sampleColor(background, root) else null
            val rawFill = directFill ?: sampledFill
            val fill = MomentsGlassPalette.fill(rawFill, darkTheme)
            val fillSource = when {
                directFill != null -> "drawableColor"
                sampledFill != null -> "drawableSample"
                else -> if (darkTheme) "darkFallback" else "lightFallback"
            }
            val radius = (background as? GradientDrawable)?.let(::gradientRadius)
                ?.takeIf { it > 0f }
            val radiusPx = radius ?: 10f * density
            val reference = commentLabel ?: likeLabel
            val fallbackInk = MomentsGlassPalette.ink(null, darkTheme)
            fun textStyle(label: TextView?, fallback: TextStyle): TextStyle = label?.let {
                TextStyle(
                    color = MomentsGlassPalette.ink(it.currentTextColor, darkTheme),
                    sizePx = it.textSize.takeIf { size -> size > 0f } ?: fallback.sizePx,
                    typeface = it.typeface ?: fallback.typeface,
                )
            } ?: fallback
            val fallbackText = TextStyle(fallbackInk, 13f * density, Typeface.DEFAULT)
            val commentText = textStyle(reference, fallbackText)
            val likeText = textStyle(likeLabel, commentText)
            val sampledDivider = sampleColor(divider?.background, divider)
            val directDivider = directColor(divider?.background, divider?.drawableState)
            val dividerColor = MomentsGlassPalette.divider(directDivider ?: sampledDivider, fill, darkTheme)
            val dividerParams = divider?.layoutParams
            val dividerWidth = divider?.width?.takeIf { it > 0 }
                ?: dividerParams?.width?.takeIf { it > 0 }
                ?: (density).toInt().coerceAtLeast(1)
            val dividerHeight = divider?.height?.takeIf { it > 0 }
                ?: dividerParams?.height?.takeIf { it > 0 }
                ?: 0
            return MomentsNativeMenuStyle(
                fillColor = fill,
                fillSource = fillSource,
                cornerRadiusPx = radiusPx,
                radiusSource = if (radius != null) "gradientDrawable" else "10dpFallback",
                likeText = likeText,
                commentText = commentText,
                dividerColor = dividerColor,
                dividerSource = when {
                    directDivider != null -> "drawableColor"
                    sampledDivider != null -> "drawableSample"
                    else -> "themeFallback"
                },
                dividerWidth = dividerWidth,
                dividerHeight = dividerHeight,
            )
        }

        private fun directColor(drawable: Drawable?, state: IntArray?): Int? = when (drawable) {
            is ColorDrawable -> drawable.color
            is GradientDrawable -> runCatching {
                drawable.color?.getColorForState(state ?: intArrayOf(), drawable.color?.defaultColor ?: Color.TRANSPARENT)
            }.getOrNull()
            else -> null
        }

        private fun gradientRadius(drawable: GradientDrawable): Float? = runCatching {
            drawable.cornerRadius.takeIf { it >= 0f }
                ?: drawable.cornerRadii?.maxOrNull()
        }.getOrNull()

        /** Draw a private ConstantState copy so sampling never changes the host drawable's bounds. */
        private fun sampleColor(drawable: Drawable?, view: View?): Int? {
            if (drawable == null || view == null) return null
            val constantState = drawable.constantState ?: return null
            var bitmap: Bitmap? = null
            val sampled = runCatching {
                val copy = constantState.newDrawable(view.resources).mutate()
                val savedBounds = Rect(copy.bounds)
                val savedState = copy.state
                val savedLevel = copy.level
                val width = (view.width.takeIf { it > 0 } ?: 128).coerceAtMost(1024)
                val height = (view.height.takeIf { it > 0 } ?: 64).coerceAtMost(1024)
                copy.setBounds(0, 0, width, height)
                copy.state = view.drawableState
                try {
                    bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    copy.draw(Canvas(requireNotNull(bitmap)))
                    requireNotNull(bitmap).getPixel(width / 2, height / 2)
                } finally {
                    copy.bounds = savedBounds
                    copy.state = savedState
                    copy.level = savedLevel
                }
            }.getOrNull().takeIf { (it?.ushr(24) ?: 0) != 0 }
            bitmap?.recycle()
            return sampled
        }
    }
}
