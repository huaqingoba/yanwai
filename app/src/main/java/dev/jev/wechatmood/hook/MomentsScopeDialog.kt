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
import android.widget.ScrollView
import android.widget.Space
import android.widget.Switch
import android.widget.TextView
import android.text.InputFilter
import android.text.InputType
import dev.jev.wechatmood.core.MomentsCommentEntry
import dev.jev.wechatmood.core.MomentsCommentKind
import kotlin.math.roundToInt

/** Shared range picker used by Moments analysis and reply drawers. */
internal object MomentsScopeDialog {
    fun show(
        activity: Activity,
        title: String,
        positive: String,
        thumbnails: List<Bitmap?>,
        imageCount: Int,
        postImageCount: Int = imageCount,
        initialScope: MomentsAnalysisScope,
        comments: List<String> = emptyList(),
        commentEntries: List<MomentsCommentEntry> = comments.mapIndexed { index, text ->
            MomentsCommentEntry("comment-$index-text", MomentsCommentKind.TEXT, text, commentIndex = index)
        },
        selectedComment: String? = null,
        showComments: Boolean = false,
        showSupplement: Boolean = false,
        initialSupplement: String = "",
        supplementMaxLength: Int = 200,
        onConfirmed: (MomentsAnalysisScope, String?, String) -> Unit,
    ): AlertDialog {
        val style = AppDialog(activity)
        val safeImageCount = imageCount.coerceIn(0, MAX_MOMENTS_TOTAL_IMAGES)
        val safePostImageCount = postImageCount.coerceIn(0, safeImageCount)
        var draft = initialScope
        var draftComment = selectedComment?.takeIf { it in comments }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, style.theme.dp(4))
        }
        val description = style.theme.label(
            if (showComments) "逐条选择评论和图片；正文与主帖配图可分别勾选。"
            else "选择正文、评论和配图范围；可先点快捷范围，再逐项微调。",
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

        lateinit var updateSelection: () -> Unit
        data class CommentCheckViews(val entryIndex: Int, val row: LinearLayout, val indicator: TextView)
        val commentChecks = mutableListOf<CommentCheckViews>()
        if (commentEntries.isNotEmpty()) {
            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(style.theme.label("评论条目", 12f, style.theme.muted, bold = true),
                LinearLayout.LayoutParams(0, style.theme.dp(38), 1f))
            fun smallAction(label: String, click: () -> Unit) = TextView(activity).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(style.theme.accent)
                setOnClickListener { click() }
            }
            header.addView(smallAction("全选") {
                val images = (draft.imageIndices ?: (0 until safeImageCount).toSet()).toMutableSet()
                commentEntries.mapNotNullTo(images) { it.imageIndex }
                draft = draft.copy(commentIndices = commentEntries.indices.toSet(), imageIndices = images)
                updateSelection()
            }, LinearLayout.LayoutParams(style.theme.dp(45), style.theme.dp(38)))
            header.addView(smallAction("清空") {
                val images = (draft.imageIndices ?: (0 until safeImageCount).toSet()).toMutableSet()
                images.removeAll(commentEntries.mapNotNull { it.imageIndex }.toSet())
                draft = draft.copy(commentIndices = emptySet(), imageIndices = images)
                updateSelection()
            }, LinearLayout.LayoutParams(style.theme.dp(45), style.theme.dp(38)))
            content.addView(header, LinearLayout.LayoutParams(-1, -2))
            commentEntries.forEachIndexed { index, entry ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = style.theme.dp(42)
                    setPadding(style.theme.dp(3), 0, style.theme.dp(3), 0)
                    isClickable = true
                    isFocusable = true
                }
                if (entry.kind == MomentsCommentKind.IMAGE) {
                    val bitmap = entry.imageIndex?.let(thumbnails::getOrNull)
                    val preview = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        if (bitmap != null) setImageBitmap(bitmap)
                    }
                    row.addView(preview, LinearLayout.LayoutParams(style.theme.dp(40), style.theme.dp(40)).apply {
                        marginEnd = style.theme.dp(5)
                    })
                }
                val label = TextView(activity).apply {
                    text = entry.text.replace(Regex("\\s+"), " ").trim()
                    textSize = 12f
                    setTextColor(style.theme.ink)
                    minHeight = style.theme.dp(40)
                }
                val indicator = TextView(activity).apply {
                    textSize = 12f
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                row.addView(indicator, LinearLayout.LayoutParams(style.theme.dp(20), style.theme.dp(20)).apply {
                    marginEnd = style.theme.dp(8)
                })
                commentChecks += CommentCheckViews(index, row, indicator)
                row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
                row.setOnClickListener {
                    val nextComments = draft.selectedCommentIndices(commentEntries.size).toMutableSet()
                    val checked = index !in nextComments
                    if (checked) nextComments += index else nextComments -= index
                    val nextImages = draft.selectedIndices(safeImageCount).toMutableSet()
                    entry.imageIndex?.let { imageIndex ->
                        if (checked) nextImages += imageIndex else nextImages -= imageIndex
                    }
                    draft = draft.copy(commentIndices = nextComments, imageIndices = nextImages)
                    updateSelection()
                }
                content.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
        }

        val textToggle = Switch(activity).apply {
            text = "正文"
            textSize = 13f
            setTextColor(style.theme.ink)
            isChecked = draft.text
        }
        content.addView(textToggle, LinearLayout.LayoutParams(-1, style.theme.dp(48)))
        val selected = { draft.selectedIndices(safeImageCount).toMutableSet() }
        val tiles = mutableListOf<Pair<ImageView, TextView>>()
        val tileViews = mutableListOf<FrameLayout>()
        val quickChips = mutableListOf<TextView>()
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
            tiles.forEachIndexed { index, (image, check) ->
                val checked = index in picked
                check.visibility = if (checked) View.VISIBLE else View.GONE
                image.contentDescription = "图片 ${index + 1}${if (checked) "，已选择" else "，未选择"}"
                tileViews[index].contentDescription = image.contentDescription
            }
            commentChecks.forEach { (entryIndex, row, indicator) ->
                val entry = commentEntries[entryIndex]
                val commentSelection = draft.selectedCommentIndices(commentEntries.size)
                val checked = entryIndex in commentSelection &&
                    (entry.kind != MomentsCommentKind.IMAGE || entry.imageIndex?.let { it in picked } == true)
                indicator.text = if (checked) "✓" else ""
                indicator.setTextColor(if (checked) style.theme.onAccent else style.theme.muted)
                indicator.background = style.theme.shape(
                    if (checked) style.theme.accent else style.theme.card,
                    4,
                    if (checked) style.theme.accent else style.theme.border,
                )
                row.isSelected = checked
                row.contentDescription = "${if (checked) "已选择" else "未选择"}：${entry.text}"
            }
            textToggle.setOnCheckedChangeListener(null)
            textToggle.isChecked = draft.text
            textToggle.setOnCheckedChangeListener { _, checked ->
                draft = draft.copy(text = checked)
                updateSelection()
            }
            if (quickChips.size == 3) {
                val states = listOf(
                    draft.text && picked.size == safeImageCount &&
                        commentEntries.indices.all { index ->
                            index in draft.selectedCommentIndices(commentEntries.size) &&
                                (commentEntries[index].kind != MomentsCommentKind.IMAGE ||
                                    commentEntries[index].imageIndex?.let { it in picked } == true)
                        },
                    draft.text && picked.isEmpty() && commentEntries.indices.filter {
                        commentEntries[it].kind == MomentsCommentKind.TEXT
                    }.all { it in draft.selectedCommentIndices(commentEntries.size) },
                    !draft.text && picked.size == safeImageCount && commentEntries.indices.filter {
                        commentEntries[it].kind == MomentsCommentKind.IMAGE
                    }.all { it in draft.selectedCommentIndices(commentEntries.size) &&
                        commentEntries[it].imageIndex?.let { imageIndex -> imageIndex in picked } == true },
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

        if (safeImageCount > 0 || commentEntries.isNotEmpty()) {
            content.addView(style.theme.label("快捷范围", 12f, style.theme.muted, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = style.theme.dp(4)
                    bottomMargin = style.theme.dp(4)
                })
            val quick = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val allChip = chip("全部", { draft = MomentsAnalysisScope(text = true) }).apply {
                contentDescription = "全部（正文、可见评论和所有 $safeImageCount 张图片）"
            }
            val textChip = chip("仅文字", {
                draft = MomentsAnalysisScope(text = true, imageIndices = emptySet(), commentIndices =
                    commentEntries.indices.filter { commentEntries[it].kind == MomentsCommentKind.TEXT }.toSet())
            }).apply { contentDescription = "仅文字（正文和可见评论）" }
            val imagesChip = chip("仅图片", {
                draft = MomentsAnalysisScope(text = false, imageIndices = null, commentIndices =
                    commentEntries.indices.filter { commentEntries[it].kind == MomentsCommentKind.IMAGE }.toSet())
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
            content.addView(style.theme.label("主帖配图 · $safePostImageCount 张（最多 9 张）", 12f, style.theme.muted, bold = true),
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
            (0 until safePostImageCount).toList().chunked(3).forEachIndexed { rowIndex, rowImages ->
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
                    tiles += preview to check
                    tile.setOnClickListener {
                        val next = selected()
                        if (imageIndex in next) next.remove(imageIndex) else next.add(imageIndex)
                        draft = draft.copy(imageIndices = next)
                        updateSelection()
                    }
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
                draft = MomentsAnalysisScope(text = true, imageIndices = emptySet(), commentIndices =
                    commentEntries.indices.filter { commentEntries[it].kind == MomentsCommentKind.TEXT }.toSet())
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
                val chosenComments = draft.selectedCommentIndices(commentEntries.size).mapNotNull(commentEntries::getOrNull)
                    .filter { it.kind == MomentsCommentKind.TEXT }.map { it.text }
                if (!draft.text && chosen.isEmpty() && chosenComments.isEmpty()) {
                    android.widget.Toast.makeText(activity, "请至少选择正文、评论或一张图片", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    val chosenSupplement = if (showSupplement) supplementInput?.text?.toString().orEmpty().trim() else ""
                    val joinedComments = chosenComments.joinToString("\n")
                    val commentSelection = if (showComments) joinedComments.takeIf(String::isNotBlank)
                        else joinedComments.takeIf(String::isNotBlank) ?: draftComment
                    onConfirmed(draft, commentSelection, chosenSupplement)
                    dialog.dismiss()
                }
            }
        }
        dialog.setOnDismissListener {
            thumbnails.distinctBy { System.identityHashCode(it) }.forEach { bitmap ->
                if (bitmap?.isRecycled == false) bitmap.recycle()
            }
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
