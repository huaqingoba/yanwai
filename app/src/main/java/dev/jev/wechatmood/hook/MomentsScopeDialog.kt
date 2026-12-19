package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Space
import android.widget.Switch
import android.widget.TextView
import android.text.InputFilter
import android.text.InputType
import kotlin.math.roundToInt

/** Shared range picker used by Moments analysis and reply drawers. */
internal object MomentsScopeDialog {
    fun show(
        activity: Activity,
        title: String,
        positive: String,
        thumbnails: List<Bitmap?>,
        imageCount: Int,
        initialScope: MomentsAnalysisScope,
        comments: List<String> = emptyList(),
        selectedComment: String? = null,
        showComments: Boolean = false,
        showSupplement: Boolean = false,
        initialSupplement: String = "",
        supplementMaxLength: Int = 200,
        onConfirmed: (MomentsAnalysisScope, String?, String) -> Unit,
    ): AlertDialog {
        val style = AppDialog(activity)
        val safeImageCount = imageCount.coerceIn(0, MAX_MOMENTS_IMAGES)
        var draft = initialScope
        var draftComment = selectedComment?.takeIf { it in comments }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, style.theme.dp(4))
        }
        val description = style.theme.label(
            if (showComments) "先选择评论对象，再选择正文和配图范围。"
            else "选择正文和配图范围；可先点快捷范围，再逐张微调。",
            12f, style.theme.muted,
        )
        content.addView(description, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = style.theme.dp(8)
        })

        val supplementInput = if (showSupplement) {
            content.addView(style.theme.label("补充信息（选填）", 12f, style.theme.muted, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.theme.dp(4) })
            EditText(activity).apply {
                textSize = 13f
                setTextColor(style.theme.ink)
                setHintTextColor(style.theme.muted)
                hint = "这次分析的背景或想了解的意图，如：这是我同事，想看他是不是在阴阳我"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                minLines = 2
                maxLines = 4
                gravity = Gravity.TOP or Gravity.START
                setPadding(style.theme.dp(10), style.theme.dp(8), style.theme.dp(10), style.theme.dp(8))
                background = style.theme.shape(style.theme.card, 10, style.theme.border)
                filters = arrayOf(InputFilter.LengthFilter(supplementMaxLength.coerceAtLeast(0)))
                setText(initialSupplement.take(supplementMaxLength.coerceAtLeast(0)))
            }.also { input ->
                content.addView(input, LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = style.theme.dp(9)
                })
            }
        } else null

        if (showComments) {
            content.addView(style.theme.label("评论对象", 12f, style.theme.muted, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.theme.dp(3) })
            val group = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL }
            fun addChoice(label: String, comment: String?) {
                val button = RadioButton(activity).apply {
                    text = label
                    textSize = 13f
                    setTextColor(style.theme.ink)
                    tag = comment
                    id = View.generateViewId()
                    minHeight = style.theme.dp(38)
                    setPadding(0, 0, 0, 0)
                    setOnClickListener { draftComment = tag as? String }
                }
                group.addView(button, RadioGroup.LayoutParams(-1, style.theme.dp(38)))
                if (comment == draftComment || comment == null && draftComment == null) group.check(button.id)
            }
            addChoice("整条朋友圈（不指定评论）", null)
            comments.take(6).distinct().forEach { comment ->
                addChoice(comment.replace(Regex("\\s+"), " ").trim(), comment)
            }
            group.setOnCheckedChangeListener { _, checkedId ->
                draftComment = group.findViewById<RadioButton>(checkedId)?.tag as? String
            }
            content.addView(group, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = style.theme.dp(7)
            })
        }

        val textToggle = Switch(activity).apply {
            text = "包含正文和可见评论"
            textSize = 13f
            setTextColor(style.theme.ink)
            isChecked = draft.text
        }
        content.addView(textToggle, LinearLayout.LayoutParams(-1, style.theme.dp(48)))
        val selected = { draft.selectedIndices(safeImageCount).toMutableSet() }
        val tiles = mutableListOf<Triple<ImageView, TextView, Bitmap?>>()
        val tileViews = mutableListOf<FrameLayout>()
        val quickChips = mutableListOf<TextView>()
        lateinit var updateSelection: () -> Unit
        fun chip(label: String, onClick: () -> Unit) = TextView(activity).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(style.theme.accent)
            minHeight = style.theme.dp(38)
            setPadding(style.theme.dp(6), style.theme.dp(4), style.theme.dp(6), style.theme.dp(4))
            background = style.theme.shape(style.theme.soft, 18, style.theme.border)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick(); updateSelection() }
        }
        updateSelection = {
            val picked = draft.selectedIndices(safeImageCount)
            tiles.forEachIndexed { index, (image, check, _) ->
                val checked = index in picked
                check.visibility = if (checked) View.VISIBLE else View.GONE
                image.contentDescription = "图片 ${index + 1}${if (checked) "，已选择" else "，未选择"}"
                tileViews[index].contentDescription = image.contentDescription
            }
            textToggle.setOnCheckedChangeListener(null)
            textToggle.isChecked = draft.text
            textToggle.setOnCheckedChangeListener { _, checked ->
                draft = draft.copy(text = checked)
                updateSelection()
            }
            if (quickChips.size == 3) {
                val states = listOf(
                    draft.text && picked.size == safeImageCount,
                    draft.text && picked.isEmpty(),
                    !draft.text,
                )
                quickChips.forEachIndexed { index, button ->
                    val active = states[index]
                    button.isSelected = active
                    button.setTextColor(if (active) style.theme.accent else style.theme.muted)
                    button.background = style.theme.shape(
                        if (active) style.theme.soft else style.theme.card, 18,
                        if (active) style.theme.accent else style.theme.border,
                    )
                }
            }
        }

        if (safeImageCount > 0) {
            content.addView(style.theme.label("快捷范围", 12f, style.theme.muted, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = style.theme.dp(4)
                    bottomMargin = style.theme.dp(4)
                })
            val quick = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val allChip = chip("全部", { draft = MomentsAnalysisScope(text = true) }).apply {
                contentDescription = "全部（正文和所有 $safeImageCount 张配图）"
            }
            val textChip = chip("仅文字", {
                draft = MomentsAnalysisScope(text = true, imageIndices = emptySet())
            }).apply { contentDescription = "仅文字（正文和可见评论）" }
            val imagesChip = chip("仅图片", {
                val current = selected().ifEmpty { (0 until safeImageCount).toSet() }
                draft = MomentsAnalysisScope(text = false, imageIndices = current)
            }).apply { contentDescription = "仅图片（当前已选配图）" }
            quickChips += listOf(allChip, textChip, imagesChip)
            quickChips.forEachIndexed { index, button ->
                quick.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) marginStart = style.theme.dp(5)
                })
            }
            content.addView(quick, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = style.theme.dp(8)
            })
            content.addView(style.theme.label("配图 · $safeImageCount 张（最多 9 张）", 12f, style.theme.muted, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.theme.dp(5) })

            class SquareTile(context: android.content.Context) : FrameLayout(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val measuredWidth = View.MeasureSpec.getSize(widthMeasureSpec)
                    val measuredHeight = View.MeasureSpec.getSize(heightMeasureSpec)
                    val side = (measuredWidth.takeIf { it > 0 } ?: measuredHeight)
                        .coerceAtLeast(style.theme.dp(60))
                    val exact = View.MeasureSpec.makeMeasureSpec(side, View.MeasureSpec.EXACTLY)
                    super.onMeasure(exact, exact)
                    setMeasuredDimension(side, side)
                }
            }
            val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            (0 until safeImageCount).toList().chunked(3).forEachIndexed { rowIndex, rowImages ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                }
                rowImages.forEachIndexed { columnIndex, imageIndex ->
                    val bitmap = thumbnails.getOrNull(imageIndex)
                    val tile = SquareTile(activity).apply {
                        clipToOutline = true
                        background = style.theme.shape(style.theme.card, 10, style.theme.border)
                        isClickable = true
                        isFocusable = true
                    }
                    val preview = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        if (bitmap != null) setImageBitmap(bitmap)
                        else setImageDrawable(null)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tile.addView(preview, FrameLayout.LayoutParams(-1, -1))
                    if (bitmap == null) {
                        tile.addView(style.theme.label("不可用", 11f, style.theme.muted).apply {
                            gravity = Gravity.CENTER
                        }, FrameLayout.LayoutParams(-1, -1))
                    }
                    val check = TextView(activity).apply {
                        text = "✓"
                        textSize = 14f
                        gravity = Gravity.CENTER
                        setTextColor(style.theme.onAccent)
                        background = style.theme.shape(style.theme.accent, 20)
                        visibility = View.GONE
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tile.addView(check, FrameLayout.LayoutParams(style.theme.dp(24), style.theme.dp(24), Gravity.TOP or Gravity.END)
                        .apply { topMargin = style.theme.dp(5); marginEnd = style.theme.dp(5) })
                    tile.contentDescription = "图片 ${imageIndex + 1}"
                    tileViews += tile
                    tile.setOnClickListener {
                        val next = selected()
                        if (imageIndex in next) next.remove(imageIndex) else next.add(imageIndex)
                        draft = draft.copy(imageIndices = next)
                        updateSelection()
                    }
                    tiles += Triple(preview, check, bitmap)
                    row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply {
                        val side = style.theme.dp(3)
                        setMargins(if (columnIndex == 0) 0 else side, 0,
                            if (columnIndex == rowImages.lastIndex) 0 else side, side)
                    })
                }
                repeat(3 - rowImages.size) { row.addView(Space(activity), LinearLayout.LayoutParams(0, 1, 1f)) }
                grid.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    if (rowIndex > 0) topMargin = style.theme.dp(3)
                })
            }
            content.addView(grid, LinearLayout.LayoutParams(-1, -2))
        } else {
            content.addView(chip("仅文字", {
                draft = MomentsAnalysisScope(text = true, imageIndices = emptySet())
            }), LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.theme.dp(8) })
        }

        val maxDialogHeight = (activity.resources.displayMetrics.heightPixels * 0.58f).roundToInt()
            .coerceAtLeast(style.theme.dp(220))
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = minOf(View.MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: maxDialogHeight,
                    maxDialogHeight)
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = false
            addView(content)
        }
        val dialog = AppDialog.builder(activity).setTitle(title)
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton(positive, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val chosen = draft.selectedIndices(safeImageCount)
                if (!draft.text && chosen.isEmpty()) {
                    android.widget.Toast.makeText(activity, "请至少选择正文或一张图片", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    val chosenSupplement = if (showSupplement) supplementInput?.text?.toString().orEmpty().trim() else ""
                    onConfirmed(draft, draftComment, chosenSupplement)
                    dialog.dismiss()
                }
            }
        }
        dialog.setOnDismissListener {
            tiles.forEach { (_, _, bitmap) -> if (bitmap?.isRecycled == false) bitmap.recycle() }
        }
        dialog.show()
        updateSelection()
        return dialog
    }

    /** Decode only the bounded JPEG/PNG data URI used by a captured Moments image. */
    fun decodeThumbnail(dataUri: String, maxEdge: Int): Bitmap? = runCatching {
        val encoded = dataUri.substringAfter(',', "")
        if (encoded.isBlank()) return null
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val largest = maxOf(bounds.outWidth, bounds.outHeight)
        if (largest <= 0) return null
        val sample = (largest.toFloat() / maxEdge.coerceAtLeast(1)).roundToInt().coerceAtLeast(1)
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }.getOrNull()
}
