package dev.jev.wechatmood.hook

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import java.util.IdentityHashMap

/** Applies the menu palette to WeChat's existing first row and restores every mutated property. */
internal class MomentsNativeForeground(
    private val root: ViewGroup,
    private val likeLabel: TextView?,
    private val commentLabel: TextView?,
    private val divider: View?,
) {
    private data class TextState(
        val colors: ColorStateList,
        val sizePx: Float,
        val typeface: android.graphics.Typeface?,
        val compoundTints: ColorStateList?,
        val compoundTintMode: PorterDuff.Mode?,
    )

    private data class ImageState(
        val tint: ColorStateList?,
        val tintMode: PorterDuff.Mode?,
        val colorFilter: android.graphics.ColorFilter?,
    )

    private val labels = listOfNotNull(likeLabel, commentLabel).distinct()
    private val textStates = labels.associateWith { label ->
        TextState(label.textColors, label.textSize, label.typeface,
            label.compoundDrawableTintList, label.compoundDrawableTintMode)
    }
    private val branches = listOfNotNull(likeLabel, commentLabel).map(::branchUnderRoot).distinct()
    private val images = branches.flatMap(::imageViews).distinct()
    private val imageStates = images.associateWith { image ->
        ImageState(image.imageTintList, image.imageTintMode, image.colorFilter)
    }
    private val installedTextColors = IdentityHashMap<TextView, ColorStateList>()
    private val installedCompoundTints = IdentityHashMap<TextView, ColorStateList>()
    private val installedImageTints = IdentityHashMap<ImageView, ColorStateList>()
    private val installedImageTintModes = IdentityHashMap<ImageView, PorterDuff.Mode>()
    private val changedImageFilters = java.util.Collections.newSetFromMap(IdentityHashMap<ImageView, Boolean>())
    private val originalDividerBackground = divider?.background
    private val transparentDivider = ColorDrawable(android.graphics.Color.TRANSPARENT)
    private var appliedSizePx: Float? = null
    private var applied = false

    fun matches(like: TextView?, comment: TextView?, nativeDivider: View?): Boolean =
        likeLabel === like && commentLabel === comment && divider === nativeDivider

    fun apply(style: MomentsNativeMenuStyle) {
        labels.forEach { label ->
            val original = textStates.getValue(label)
            val ink = if (label === likeLabel) style.likeText.color else style.commentText.color
            // Preserve a currently colored semantic state (for example a red liked heart/label).
            if (MomentsGlassPalette.isNeutral(label.currentTextColor)) {
                val textColors = ColorStateList.valueOf(ink)
                label.setTextColor(textColors)
                installedTextColors[label] = textColors
            }
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, style.likeText.sizePx)
            appliedSizePx = style.likeText.sizePx

            val compound = label.compoundDrawablesRelative.filterNotNull()
            val tintIsSafe = compound.isNotEmpty() && compound.all { drawable ->
                drawableLooksNeutral(drawable, label.resources, label.drawableState,
                    original.compoundTints, null)
            }
            val tint = if (tintIsSafe) ColorStateList.valueOf(ink) else null
            if (tint != null) {
                label.compoundDrawableTintList = tint
                installedCompoundTints[label] = tint
            }
        }
        images.forEach { image ->
            val original = imageStates.getValue(image)
            val drawable = image.drawable ?: return@forEach
            if (!drawableLooksNeutral(drawable, image.resources, image.drawableState,
                    original.tint, original.colorFilter)) return@forEach
            val ink = if (belongsTo(image, likeLabel)) style.likeText.color else style.commentText.color
            val tint = ColorStateList.valueOf(ink)
            image.imageTintList = tint
            val tintMode = original.tintMode ?: PorterDuff.Mode.SRC_IN
            image.imageTintMode = tintMode
            installedImageTints[image] = tint
            installedImageTintModes[image] = tintMode
            if (original.colorFilter != null) {
                image.colorFilter = null
                changedImageFilters += image
            }
        }
        if (divider != null) divider.background = transparentDivider
        applied = true
    }

    fun restore() {
        labels.forEach { label ->
            val original = textStates[label] ?: return@forEach
            installedTextColors[label]?.let { installed ->
                if (shouldRestore(label.textColors, installed)) label.setTextColor(original.colors)
            }
            appliedSizePx?.takeIf { kotlin.math.abs(label.textSize - it) < .01f }
                ?.let { label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, original.sizePx) }
            installedCompoundTints[label]?.let { installed ->
                if (shouldRestore(label.compoundDrawableTintList, installed))
                    label.compoundDrawableTintList = original.compoundTints
            }
        }
        images.forEach { image ->
            val original = imageStates[image] ?: return@forEach
            installedImageTints[image]?.let { installed ->
                if (shouldRestore(image.imageTintList, installed)) image.imageTintList = original.tint
            }
            installedImageTintModes[image]?.let { installed ->
                if (shouldRestore(image.imageTintMode, installed)) image.imageTintMode = original.tintMode
            }
            if (image in changedImageFilters && image.colorFilter == null) image.colorFilter = original.colorFilter
        }
        if (divider?.background === transparentDivider) divider.background = originalDividerBackground
        installedTextColors.clear()
        installedCompoundTints.clear()
        installedImageTints.clear()
        installedImageTintModes.clear()
        changedImageFilters.clear()
        appliedSizePx = null
        applied = false
    }

    fun diagnostic(): String {
        val iconTints = images.joinToString(",") { image ->
            val color = image.imageTintList?.getColorForState(image.drawableState,
                image.imageTintList?.defaultColor ?: 0) ?: 0
            Integer.toHexString(color)
        }
        return "foregroundApplied=$applied nativeInk=${Integer.toHexString(likeLabel?.currentTextColor ?: 0)}," +
            "${Integer.toHexString(commentLabel?.currentTextColor ?: 0)} nativeIconTints=$iconTints " +
            "nativeDivider=${if (divider?.background === transparentDivider) "sharedGlassCross" else "unadapted"} " +
            "nativeTextSizePx=${likeLabel?.textSize ?: 0f},${commentLabel?.textSize ?: 0f}"
    }

    private fun branchUnderRoot(view: View): View {
        var current = view
        while (current.parent is View && current.parent !== root) current = current.parent as View
        return current
    }

    private fun belongsTo(view: View, label: TextView?): Boolean {
        if (label == null) return false
        val branch = branchUnderRoot(label)
        return view === branch || MomentsMenu.isDescendant(branch as? ViewGroup ?: return view === branch, view)
    }

    private fun imageViews(branch: View): List<ImageView> = buildList {
        fun visit(view: View, depth: Int) {
            if (depth > 16) return
            if (view is ImageView) add(view)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(branch, 0)
    }

    private fun drawableLooksNeutral(drawable: Drawable, resources: android.content.res.Resources,
        state: IntArray, tint: ColorStateList?, colorFilter: android.graphics.ColorFilter?): Boolean {
        val tintColor = tint?.getColorForState(state, tint.defaultColor)
        if (tintColor != null && !MomentsGlassPalette.isNeutral(tintColor)) return false
        val sample = drawableSamples(drawable, resources, state, tintColor, colorFilter) ?: return false
        return sample.isNotEmpty() && sample.all(MomentsGlassPalette::isNeutral)
    }

    /** Draws a private drawable copy when possible and restores bounds on the rare non-copyable case. */
    private fun drawableSamples(drawable: Drawable, resources: android.content.res.Resources,
        state: IntArray, tint: Int?, colorFilter: android.graphics.ColorFilter?): List<Int>? {
        var bitmap: Bitmap? = null
        val copy = runCatching { drawable.constantState?.newDrawable(resources)?.mutate() }.getOrNull() ?: drawable
        val isOriginal = copy === drawable
        val savedBounds = Rect(copy.bounds)
        val savedState = copy.state
        val savedLevel = copy.level
        val savedFilter = if (isOriginal) copy.colorFilter else null
        return try {
            val width = (copy.intrinsicWidth.takeIf { it > 0 } ?: 24).coerceIn(1, 64)
            val height = (copy.intrinsicHeight.takeIf { it > 0 } ?: 24).coerceIn(1, 64)
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            copy.setBounds(0, 0, width, height)
            copy.state = state
            if (tint != null) copy.setTint(tint)
            copy.colorFilter = colorFilter
            copy.draw(Canvas(requireNotNull(bitmap)))
            val pixels = IntArray(width * height)
            requireNotNull(bitmap).getPixels(pixels, 0, width, 0, 0, width, height)
            pixels.filter { (it ushr 24) >= 32 }
        } catch (_: Exception) {
            null
        } finally {
            bitmap?.recycle()
            if (isOriginal) {
                copy.bounds = savedBounds
                copy.state = savedState
                copy.level = savedLevel
                copy.colorFilter = savedFilter
            }
        }
    }

    companion object {
        internal fun <T> shouldRestore(current: T?, installed: T?): Boolean = current === installed || current == installed

        internal fun <T> restoreValue(current: T?, installed: T?, original: T?): T? =
            if (shouldRestore(current, installed)) original else current
    }
}
