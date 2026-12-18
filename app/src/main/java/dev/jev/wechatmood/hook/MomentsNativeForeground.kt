package dev.jev.wechatmood.hook

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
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
        val compoundDrawables: Array<Drawable?>,
    )

    private data class ImageState(
        val tint: ColorStateList?,
        val tintMode: PorterDuff.Mode?,
        val colorFilter: android.graphics.ColorFilter?,
    )

    private val labels = listOfNotNull(likeLabel, commentLabel).distinct()
    private val textStates = labels.associateWith { label ->
        TextState(label.textColors, label.textSize, label.typeface,
            label.compoundDrawableTintList, label.compoundDrawableTintMode,
            label.compoundDrawablesRelative.copyOf())
    }
    private val branches = listOfNotNull(likeLabel, commentLabel).map(::branchUnderRoot).distinct()
    private val images = branches.flatMap(::imageViews).distinct()
    private val imageStates = images.associateWith { image ->
        ImageState(image.imageTintList, image.imageTintMode, image.colorFilter)
    }
    private val installedTextColors = IdentityHashMap<TextView, ColorStateList>()
    private val installedCompoundTints = IdentityHashMap<TextView, ColorStateList>()
    private val installedCompoundTintModes = IdentityHashMap<TextView, PorterDuff.Mode>()
    private val installedCompoundDrawables = IdentityHashMap<TextView, Array<Drawable?>>()
    private val installedImageTints = IdentityHashMap<ImageView, ColorStateList>()
    private val installedImageTintModes = IdentityHashMap<ImageView, PorterDuff.Mode>()
    private val installedImageFilters = IdentityHashMap<ImageView, android.graphics.ColorFilter>()
    private val originalDividerBackground = divider?.background
    private val transparentDivider = ColorDrawable(android.graphics.Color.TRANSPARENT)
    private var appliedSizePx: Float? = null
    private var applied = false

    fun matches(like: TextView?, comment: TextView?, nativeDivider: View?): Boolean =
        likeLabel === like && commentLabel === comment && divider === nativeDivider

    fun apply(style: MomentsNativeMenuStyle) {
        if (applied) restore()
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

            val originalCompoundTint = original.compoundTints?.getColorForState(
                label.drawableState, original.compoundTints?.defaultColor ?: 0)
            val replacements = original.compoundDrawables.copyOf()
            var replaced = false
            original.compoundDrawables.forEachIndexed { index, drawable ->
                if (drawable == null) return@forEachIndexed
                val samples = drawableSamples(drawable, label.resources, label.drawableState,
                    originalCompoundTint, drawable.colorFilter)
                val tint = MomentsNativeIconTintPolicy.choose(samples.orEmpty(), originalCompoundTint, ink)
                    ?: return@forEachIndexed
                val copy = runCatching {
                    drawable.constantState?.newDrawable(label.resources)?.mutate()
                }.getOrNull() ?: return@forEachIndexed
                copy.bounds = Rect(drawable.bounds)
                copy.state = drawable.state
                copy.level = drawable.level
                copy.alpha = drawable.alpha
                copy.setTint(tint)
                copy.colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.SRC_IN)
                replacements[index] = copy
                replaced = true
            }
            if (replaced) {
                label.setCompoundDrawablesRelative(replacements[0], replacements[1], replacements[2], replacements[3])
                installedCompoundDrawables[label] = replacements
            }

            val present = original.compoundDrawables.filterNotNull()
            val compoundSafe = present.isNotEmpty() && present.all { drawable ->
                val samples = drawableSamples(drawable, label.resources, label.drawableState,
                    originalCompoundTint, drawable.colorFilter)
                MomentsNativeIconTintPolicy.choose(samples.orEmpty(), originalCompoundTint, ink) != null
            }
            if (compoundSafe) {
                val tint = ColorStateList.valueOf(ink)
                label.compoundDrawableTintList = tint
                label.compoundDrawableTintMode = PorterDuff.Mode.SRC_IN
                installedCompoundTints[label] = tint
                installedCompoundTintModes[label] = PorterDuff.Mode.SRC_IN
            }
        }
        images.forEach { image ->
            val original = imageStates.getValue(image)
            val drawable = image.drawable ?: return@forEach
            val ink = if (belongsTo(image, likeLabel)) style.likeText.color else style.commentText.color
            val samples = drawableSamples(drawable, image.resources, image.drawableState,
                original.tint?.getColorForState(image.drawableState, original.tint.defaultColor), original.colorFilter)
            if (MomentsNativeIconTintPolicy.choose(samples.orEmpty(),
                    original.tint?.getColorForState(image.drawableState, original.tint.defaultColor), ink) == null) {
                return@forEach
            }
            val tint = ColorStateList.valueOf(ink)
            image.imageTintList = tint
            image.imageTintMode = PorterDuff.Mode.SRC_IN
            val filter = PorterDuffColorFilter(ink, PorterDuff.Mode.SRC_IN)
            image.setColorFilter(filter)
            installedImageTints[image] = tint
            installedImageTintModes[image] = PorterDuff.Mode.SRC_IN
            image.colorFilter?.let { installedImageFilters[image] = it }
        }
        if (divider != null) divider.background = transparentDivider
        applied = true
    }

    fun restore() {
        labels.forEach { label ->
            val original = textStates[label] ?: return@forEach
            installedCompoundDrawables[label]?.let { installed ->
                val current = label.compoundDrawablesRelative
                val restored = current.copyOf()
                var changed = false
                for (index in current.indices) {
                    if (current[index] === installed[index] && installed[index] !== original.compoundDrawables[index]) {
                        restored[index] = original.compoundDrawables[index]
                        changed = true
                    }
                }
                if (changed) label.setCompoundDrawablesRelative(restored[0], restored[1], restored[2], restored[3])
            }
            installedTextColors[label]?.let { installed ->
                if (shouldRestore(label.textColors, installed)) label.setTextColor(original.colors)
            }
            appliedSizePx?.takeIf { kotlin.math.abs(label.textSize - it) < .01f }
                ?.let { label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, original.sizePx) }
            installedCompoundTints[label]?.let { installed ->
                if (shouldRestore(label.compoundDrawableTintList, installed))
                    label.compoundDrawableTintList = original.compoundTints
            }
            installedCompoundTintModes[label]?.let { installed ->
                if (shouldRestore(label.compoundDrawableTintMode, installed))
                    label.compoundDrawableTintMode = original.compoundTintMode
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
            installedImageFilters[image]?.let { installed ->
                if (shouldRestore(image.colorFilter, installed)) image.colorFilter = original.colorFilter
            }
        }
        if (divider?.background === transparentDivider) divider.background = originalDividerBackground
        installedTextColors.clear()
        installedCompoundTints.clear()
        installedCompoundTintModes.clear()
        installedCompoundDrawables.clear()
        installedImageTints.clear()
        installedImageTintModes.clear()
        installedImageFilters.clear()
        appliedSizePx = null
        applied = false
    }

    fun diagnostic(): String {
        val imageDiagnostics = images.joinToString("|") { image ->
            val tint = image.imageTintList?.getColorForState(image.drawableState,
                image.imageTintList?.defaultColor ?: 0)
            "view=${image.javaClass.name} drawable=${image.drawable?.javaClass?.name ?: "none"} " +
                "tint=${tint?.let { Integer.toHexString(it) } ?: "none"} " +
                "tintMode=${image.imageTintMode} colorFilter=${image.colorFilter?.javaClass?.name ?: "none"}"
        }
        val compoundDiagnostics = labels.joinToString("|") { label ->
            val drawableState = label.compoundDrawablesRelative.mapIndexedNotNull { index, drawable ->
                drawable?.let {
                    val tint = label.compoundDrawableTintList?.getColorForState(label.drawableState,
                        label.compoundDrawableTintList?.defaultColor ?: 0)
                    "$index:${it.javaClass.name}[tint=${tint?.let { color -> Integer.toHexString(color) } ?: "none"}," +
                        "filter=${it.colorFilter?.javaClass?.name ?: "none"}]"
                }
            }.joinToString(",")
            "view=${label.javaClass.name} drawableTint=${label.compoundDrawableTintList?.defaultColor?.let { Integer.toHexString(it) } ?: "none"} " +
                "drawableMode=${label.compoundDrawableTintMode} drawables={$drawableState}"
        }
        return "foregroundApplied=$applied nativeInk=${Integer.toHexString(likeLabel?.currentTextColor ?: 0)}," +
            "${Integer.toHexString(commentLabel?.currentTextColor ?: 0)} " +
            "nativeIcons=[images={$imageDiagnostics};compound={$compoundDiagnostics}] " +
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
            // A non-copyable drawable is sampled in place without changing its tint or filter.
            if (!isOriginal) {
                if (tint != null) copy.setTint(tint)
                if (colorFilter != null) copy.colorFilter = colorFilter
            }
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

/** Pure tint gate shared by ImageView and TextView compound icons. */
internal object MomentsNativeIconTintPolicy {
    fun choose(samples: List<Int>, existingTint: Int?, ink: Int): Int? {
        if (existingTint != null && !MomentsGlassPalette.isNeutral(existingTint)) return null
        return ink.takeIf { samples.isNotEmpty() && samples.all(MomentsGlassPalette::isNeutral) }
    }
}
