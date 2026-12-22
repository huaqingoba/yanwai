package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.glass.GlassMaterial
import dev.jev.wechatmood.glass.LiquidGlass
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class MomentsExportPanel private constructor(
    private val activity: Activity,
    moments: List<SavedMoment>,
    private val initialNote: String,
) : Dialog(activity) {
    private val theme = ReplyTheme(activity)
    private val main = Handler(Looper.getMainLooper())
    private val history = MomentsExportHistory.from(activity.applicationContext)
    private val selected = LinkedHashSet<String>()
    private val lastFailures = HashMap<String, String>()
    private val expandedKeys = LinkedHashSet<String>()
    private val mediaByKey = HashMap<String, List<MomentsSnsMedia>>()
    private val videoCountsByKey = HashMap<String, Int>()
    private val selectedImagesByKey = HashMap<String, MutableSet<String>>()
    private val loadingKeys = HashSet<String>()
    private val mediaFailures = HashSet<String>()
    private val thumbnails = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private val thumbnailCallbacks = HashMap<String, MutableList<(Bitmap?) -> Unit>>()
    private var dismissed = false
    @Volatile private var moments: List<SavedMoment> = moments.toList()
    @Volatile private var cachedRows: List<ExportRowCache> = rowsFor(this.moments)
    private var availableKeys = cachedRows.mapTo(HashSet(), ExportRowCache::key)
    private var query = ""
    private var list: RecyclerView? = null
    private var subtitleLabel: TextView? = null
    private var emptyLabel: TextView? = null
    private var countLabel: TextView? = null
    private var progressLabel: TextView? = null
    private var resultLabel: TextView? = null
    private var progressBar: ProgressBar? = null
    private var saveButton: TextView? = null
    private var openDirectoryButton: TextView? = null
    private var closeButton: TextView? = null
    private var cancelSignal: AtomicBoolean? = null
    private val rowsAdapter = ExportRowsAdapter()
    private lateinit var rootView: View

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(true)
        rootView = buildContent()
        setContentView(rootView)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            setDimAmount(.34f)
        }
    }

    override fun show() {
        dismissed = false
        super.show()
        window?.setLayout((activity.resources.displayMetrics.widthPixels * .92f).toInt(),
            (activity.resources.displayMetrics.heightPixels * .82f).toInt())
        window?.setGravity(Gravity.CENTER)
        val surface = LiquidGlass.surface(rootView, radiusDp = 24f, fill = MomentsGlassPalette.fill(theme.dark),
            tintAlpha = GlassMaterial.DIALOG_TINT_ALPHA, border = MomentsGlassPalette.border(theme.dark))
        rootView.background = surface
        LiquidGlass.frozenBackdrop(rootView, activity.window?.decorView ?: rootView, surface)
        render()
    }

    override fun dismiss() {
        dismissed = true
        thumbnailCallbacks.clear()
        thumbnails.evictAll()
        super.dismiss()
    }

    private fun buildContent(): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(18), theme.dp(16), theme.dp(18), theme.dp(14))
        }
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(theme.label("保存朋友圈", 19f, theme.ink, true), LinearLayout.LayoutParams(0, theme.dp(34), 1f))
        closeButton = theme.action("关闭", quiet = true) { dismiss() }
        header.addView(closeButton, LinearLayout.LayoutParams(theme.dp(62), theme.dp(42)))
        root.addView(header)
        subtitleLabel = theme.label(initialNote, 12f, theme.muted)
        root.addView(subtitleLabel)

        val search = EditText(activity).apply {
            hint = "搜索作者、正文或 snsId"
            setSingleLine(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            AppDialog(activity).input(this)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                    query = text?.toString().orEmpty()
                    renderRows()
                }
                override fun afterTextChanged(text: Editable?) = Unit
            })
        }
        root.addView(search, LinearLayout.LayoutParams(-1, theme.dp(50)).apply { bottomMargin = theme.dp(8) })

        root.addView(theme.action("只勾未导出", quiet = true) {
            selected.clear()
            selected += cachedRows.filter { it.historyEntry == null }.map(ExportRowCache::key)
            renderRows()
        }, LinearLayout.LayoutParams(-2, theme.dp(40)).apply { bottomMargin = theme.dp(4) })

        val controls = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        countLabel = theme.label("", 12f, theme.muted)
        controls.addView(countLabel, LinearLayout.LayoutParams(0, theme.dp(42), 1f))
        controls.addView(theme.action("全选", quiet = true) {
            selected += visibleMoments().map(::key)
            renderRows()
        }, LinearLayout.LayoutParams(theme.dp(64), theme.dp(42)))
        controls.addView(theme.action("清空", quiet = true) {
            selected.clear()
            renderRows()
        }, LinearLayout.LayoutParams(theme.dp(64), theme.dp(42)))
        root.addView(controls)

        val listHost = FrameLayout(activity)
        val recycler = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = rowsAdapter
            itemAnimator = null
            clipToPadding = false
            setPadding(0, theme.dp(6), 0, theme.dp(8))
        }
        list = recycler
        listHost.addView(recycler, FrameLayout.LayoutParams(-1, -1))
        val empty = theme.label("没有匹配的朋友圈", 13f, theme.muted).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        emptyLabel = empty
        listHost.addView(empty, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        root.addView(listHost, LinearLayout.LayoutParams(-1, 0, 1f))

        progressLabel = theme.label("", 12f, theme.muted)
        root.addView(progressLabel)
        progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { visibility = View.GONE }
        root.addView(progressBar, LinearLayout.LayoutParams(-1, theme.dp(6)).apply { bottomMargin = theme.dp(5) })
        resultLabel = theme.label("", 11f, theme.muted)
        root.addView(resultLabel)

        val footer = LinearLayout(activity).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        footer.addView(theme.action("取消", quiet = true) { cancelOrDismiss() }, LinearLayout.LayoutParams(theme.dp(72), theme.dp(48)))
        openDirectoryButton = theme.action("打开导出目录", quiet = true) { openExportDirectory() }.apply { visibility = View.GONE }
        footer.addView(openDirectoryButton, LinearLayout.LayoutParams(theme.dp(132), theme.dp(48)))
        saveButton = theme.action("导出", primary = true) { startExport() }
        footer.addView(saveButton, LinearLayout.LayoutParams(theme.dp(90), theme.dp(48)))
        root.addView(footer)
        return root
    }

    private fun render() = renderRows()

    private fun renderRows() {
        if (list == null) return
        val rows = cachedRows
        val visible = rows.filter { MomentsFilterLogic.matchesSearch(it.moment, query) }
        countLabel?.text = "已选 ${selected.size} / 共 ${moments.size}"
        emptyLabel?.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        rowsAdapter.submit(visible)
    }

    fun updateMoments(next: List<SavedMoment>, note: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { updateMoments(next, note) }
            return
        }
        if (!isShowing) return
        val replacement = next.toList()
        val replacementRows = rowsFor(replacement)
        val keys = replacementRows.mapTo(HashSet(), ExportRowCache::key)
        selected.retainAll(keys)
        expandedKeys.retainAll(keys)
        mediaByKey.keys.retainAll(keys)
        videoCountsByKey.keys.retainAll(keys)
        selectedImagesByKey.keys.retainAll(keys)
        loadingKeys.retainAll(keys)
        mediaFailures.retainAll(keys)
        lastFailures.keys.retainAll(keys)
        availableKeys = keys
        moments = replacement
        cachedRows = replacementRows
        subtitleLabel?.text = note
        renderRows()
    }

    private fun rowsFor(source: List<SavedMoment>): List<ExportRowCache> =
        source.map { ExportRowCache(it, key(it), mediaCounts(it), history.get(it.snsId)) }

    private fun visibleMoments(): List<SavedMoment> = cachedRows
        .filter { MomentsFilterLogic.matchesSearch(it.moment, query) }
        .map(ExportRowCache::moment)

    private fun mediaCounts(moment: SavedMoment): String {
        val urls = moment.mediaUrls + MomentsExportNaming.extractUrls(moment.body) +
            moment.comments.flatMap(MomentsExportNaming::extractUrls)
        val kinds = MomentsMediaUrlCandidates.groupVariants(urls)
            .mapNotNull { it.firstOrNull()?.let(MomentsExportNaming::mediaKind) }
            .groupingBy { it }.eachCount()
        return listOfNotNull(kinds[MediaKind.IMAGE]?.let { "图$it" }, kinds[MediaKind.VIDEO]?.let { "视频$it" })
            .joinToString("  ·  ")
    }

    private fun key(moment: SavedMoment): String = MomentsExportNaming.exportIdentity(moment)

    private fun loadImages(row: ExportRowCache) {
        if (row.key in mediaByKey || row.key in mediaFailures || !loadingKeys.add(row.key)) return
        val context = activity.applicationContext
        imageExecutor.execute {
            val media = runCatching {
                val content = MomentsDatabaseHistory.loadSnsContentBySnsId(MomentsSnsId.canonical(row.moment.snsId))
                    ?: return@runCatching null
                MomentsContentDecoder.decodeMedia(content)
            }.getOrNull()
            runCatching { MomentsSnsMediaCache.ensureIndex(context) }
            main.post {
                loadingKeys.remove(row.key)
                if (dismissed || row.key !in availableKeys) return@post
                if (media == null) mediaFailures += row.key else {
                    val images = media.filter { it.kind == MediaKind.IMAGE }
                    mediaByKey[row.key] = images
                    videoCountsByKey[row.key] = media.count { it.kind == MediaKind.VIDEO }
                    selectedImagesByKey.getOrPut(row.key) { images.mapTo(LinkedHashSet()) { it.id } }
                }
                rowsAdapter.refresh(row.key)
            }
        }
    }

    private fun loadThumbnail(id: String, onLoaded: (Bitmap?) -> Unit) {
        thumbnails.get(id)?.let { onLoaded(it); return }
        val pending = thumbnailCallbacks[id]
        if (pending != null) {
            pending += onLoaded
            return
        }
        thumbnailCallbacks[id] = arrayListOf(onLoaded)
        val context = activity.applicationContext
        imageExecutor.execute {
            val bitmap = MomentsSnsMediaCache.decodeThumbnail(context, id, 240)
            main.post {
                if (dismissed) return@post
                if (bitmap != null) thumbnails.put(id, bitmap)
                thumbnailCallbacks.remove(id)?.forEach { it(bitmap) }
            }
        }
    }

    private fun loadedMediaSummary(row: ExportRowCache): String {
        val images = mediaByKey[row.key]
        return MomentsExportMediaSummary.summary(
            loaded = images != null,
            images = images?.size ?: 0,
            videos = videoCountsByKey[row.key] ?: 0,
            fallback = row.mediaSummary,
            failed = row.key in mediaFailures,
        )
    }

    private fun cancelOrDismiss() {
        val signal = cancelSignal
        if (signal == null) dismiss() else {
            signal.set(true)
            progressLabel?.text = "正在取消…"
        }
    }

    private fun startExport() {
        if (cancelSignal != null) return
        val batch = cachedRows.filter { it.key in selected }.map { row ->
            ExportPick(row.moment, MomentsExportResources.selectedIdsForExport(mediaByKey[row.key], selectedImagesByKey[row.key]))
        }
        if (batch.isEmpty()) {
            resultLabel?.text = "请先选择要保存的朋友圈"
            return
        }
        val cancelled = AtomicBoolean(false)
        cancelSignal = cancelled
        setCancelable(false)
        setCanceledOnTouchOutside(false)
        closeButton?.isEnabled = false
        saveButton?.isEnabled = false
        renderRows()
        progressBar?.apply { visibility = View.VISIBLE; max = batch.size; progress = 0 }
        progressLabel?.text = "导出准备中 0/${batch.size}"
        resultLabel?.text = ""
        MoodLog.i("MOMENTS_EXPORT_START total=${batch.size} dir=/storage/emulated/0/Download/言外")
        executor.execute {
            val results = ArrayList<MomentsExportResult>()
            for ((index, pick) in batch.withIndex()) {
                val moment = pick.moment
                if (cancelled.get()) break
                main.post { progressLabel?.text = "导出中 ${index + 1}/${batch.size}" }
                val result = runCatching {
                    MomentsExporter.exportOne(activity.applicationContext, moment, { cancelled.get() }, history, pick.selectedImages)
                }.getOrElse { error ->
                    MoodLog.e("MOMENTS_EXPORT_ITEM_FAIL snsId=${moment.snsId}", error)
                    val reason = error.message ?: error.javaClass.simpleName
                    MomentsExportResult(moment, MomentsExportStatus.FAILED, message = reason, failureReason = reason)
                }
                results += result
                MoodLog.i("MOMENTS_EXPORT_PROGRESS done=${index + 1} total=${batch.size}")
                main.post { progressBar?.progress = index + 1 }
                if (result.status == MomentsExportStatus.CANCELLED) break
            }
            main.post {
                cancelSignal = null
                setCancelable(true)
                setCanceledOnTouchOutside(true)
                closeButton?.isEnabled = true
                saveButton?.isEnabled = true
                results.forEach { result ->
                    val resultKey = key(result.moment)
                    if (result.ok) {
                        runCatching { history.record(result.moment.snsId, result.directory, result.mediaCount) }
                        cachedRows.firstOrNull { it.key == resultKey }?.historyEntry = history.get(result.moment.snsId)
                        lastFailures.remove(resultKey)
                        selected.remove(resultKey)
                    } else if (result.status == MomentsExportStatus.FAILED) {
                        lastFailures[resultKey] = result.failureReason.ifBlank { result.message.ifBlank { "导出失败" } }
                    }
                }
                renderRows()
                val success = results.count { it.status == MomentsExportStatus.SUCCESS }
                val skipped = results.count { it.status == MomentsExportStatus.SKIPPED }
                val failed = results.count { it.status == MomentsExportStatus.FAILED }
                val wasCancelled = cancelled.get() || results.any { it.status == MomentsExportStatus.CANCELLED }
                MoodLog.i("MOMENTS_EXPORT_DONE ok=$success fail=$failed skip=$skipped")
                val lines = results.take(12).map { result ->
                    val status = when (result.status) {
                        MomentsExportStatus.SUCCESS -> "成功"
                        MomentsExportStatus.SKIPPED -> "跳过"
                        MomentsExportStatus.FAILED -> "失败"
                        MomentsExportStatus.CANCELLED -> "取消"
                    }
                    val reason = result.failureReason.ifBlank { result.message }
                    "$status：${result.moment.author.name.ifBlank { result.moment.author.id }} ${reason.take(160)}"
                }
                resultLabel?.text = (listOf("成功 $success · 跳过 $skipped · 失败 $failed") + lines).joinToString("\n")
                progressLabel?.text = if (wasCancelled) "导出已取消" else "导出完成"
                openDirectoryButton?.visibility = if (results.any { it.directory.isNotBlank() }) View.VISIBLE else View.GONE
                if (isShowing) {
                    val message = if (wasCancelled) "导出已取消：成功 $success 条，失败 $failed 条"
                    else "已导出 $success 条到 Download/言外（跳过 $skipped，失败 $failed）"
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun openExportDirectory() {
        val path = "/storage/emulated/0/Download/言外"
        val documentIntent = runCatching {
            val uri = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:Download/言外",
            )
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "vnd.android.document/directory")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.getOrNull()
        val opened = documentIntent?.let { intent ->
            runCatching { activity.startActivity(intent); true }.getOrDefault(false)
        } == true
        if (opened) return
        val treeIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        val selectorOpened = runCatching { activity.startActivity(treeIntent); true }.getOrDefault(false)
        if (!selectorOpened) Toast.makeText(activity, "导出目录路径：$path", Toast.LENGTH_LONG).show()
    }

    private inner class ExportRowsAdapter : RecyclerView.Adapter<ExportRowHolder>() {
        private var rows = emptyList<ExportRowCache>()

        fun submit(next: List<ExportRowCache>) {
            rows = next
            notifyDataSetChanged()
        }

        fun refresh(key: String) {
            val position = rows.indexOfFirst { it.key == key }
            if (position >= 0) notifyItemChanged(position)
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ExportRowHolder {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(theme.dp(8), theme.dp(8), theme.dp(8), theme.dp(8))
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(6) }
            }
            val rowGlass = LiquidGlass.surface(row, radiusDp = 12f, fill = MomentsGlassPalette.fill(theme.dark),
                tintAlpha = GlassMaterial.SURFACE_TINT_ALPHA, border = MomentsGlassPalette.border(theme.dark))
            row.background = rowGlass
            LiquidGlass.bindActivityBackdrop(row, rowGlass)
            val heading = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            val checkmark = TextView(activity).apply {
                gravity = Gravity.CENTER
                textSize = 16f
                setTextColor(android.graphics.Color.WHITE)
                background = theme.shape(theme.card, 4, theme.border)
            }
            heading.addView(checkmark, LinearLayout.LayoutParams(theme.dp(24), theme.dp(24)))
            val title = theme.label("", 13f, theme.ink, true).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(theme.dp(10), 0, 0, 0)
            }
            heading.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(heading)
            val summary = theme.label("", 12f, theme.muted).apply {
                maxLines = 4
                setPadding(theme.dp(34), 0, 0, 0)
            }
            row.addView(summary)
            val imageToggle = theme.action("选择图片 ▾", quiet = true) {}.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                textSize = 12f
                minHeight = theme.dp(38)
                setPadding(theme.dp(34), 0, theme.dp(6), 0)
                visibility = View.GONE
            }
            row.addView(imageToggle, LinearLayout.LayoutParams(-1, theme.dp(38)))
            val imageContent = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(theme.dp(34), 0, 0, theme.dp(4))
                // Consume taps on empty grid space as well as the individual controls.
                isClickable = true
            }
            row.addView(imageContent, LinearLayout.LayoutParams(-1, -2))
            return ExportRowHolder(row, checkmark, title, summary, imageToggle, imageContent)
        }

        override fun onBindViewHolder(holder: ExportRowHolder, position: Int) {
            val row = rows[position]
            holder.boundKey = row.key
            holder.bindGeneration++
            loadImages(row)
            val moment = row.moment
            val rowEnabled = cancelSignal == null
            val checked = key(moment) in selected
            val authorName = moment.author.name.takeIf { it.isNotBlank() && it != moment.author.id }
            val author = if (authorName == null) moment.author.id else if (moment.author.id.isBlank()) authorName
                else "$authorName (${moment.author.id})"
            holder.title.text = "$author  ·  ${MomentsExportNaming.dateTimeText(moment.createdAt)}"
            holder.title.isEnabled = rowEnabled
            holder.markSelection(checked, rowEnabled)
            val body = moment.body.replace(Regex("\\s+"), " ").take(40).ifBlank { "（无正文）" }
            val exportTime = row.historyEntry?.lastExportedAt?.let {
                "已导出 · ${MomentsExportNaming.dateTimeText(it).take(16)}"
            }
            val failure = lastFailures[row.key]?.let { "上次失败：${it.take(100)}" }
            holder.summary.text = listOfNotNull(body, loadedMediaSummary(row), exportTime, failure).joinToString("\n")
            holder.row.isEnabled = rowEnabled
            holder.row.setOnClickListener {
                val boundPosition = holder.adapterPosition
                if (boundPosition == RecyclerView.NO_POSITION || cancelSignal != null) return@setOnClickListener
                val boundRow = rows[boundPosition]
                if (boundRow.key in selected) selected -= boundRow.key else selected += boundRow.key
                notifyItemChanged(boundPosition)
                countLabel?.text = "已选 ${selected.size} / 共 ${moments.size}"
            }
            bindImageChooser(holder, row, checked, rowEnabled)
        }

        private fun bindImageChooser(holder: ExportRowHolder, row: ExportRowCache, checked: Boolean, enabled: Boolean) {
            holder.imageToggle.visibility = if (checked) View.VISIBLE else View.GONE
            holder.imageToggle.isEnabled = enabled
            holder.imageContent.removeAllViews()
            holder.imageTiles.clear()
            holder.updateImageSelection()
            val expanded = checked && row.key in expandedKeys
            holder.imageContent.visibility = if (expanded) View.VISIBLE else View.GONE
            holder.imageToggle.setOnClickListener {
                if (cancelSignal != null || holder.boundKey != row.key) return@setOnClickListener
                if (!expandedKeys.add(row.key)) expandedKeys.remove(row.key)
                refresh(row.key)
            }
            if (!expanded) return
            val images = mediaByKey[row.key]
            if (images == null) {
                val message = if (row.key in mediaFailures) "图片信息读取失败" else "正在读取图片…"
                holder.imageContent.addView(theme.label(message, 12f, theme.muted))
                loadImages(row)
                return
            }
            if (images.isEmpty()) {
                holder.imageContent.addView(theme.label("该朋友圈没有可选择的图片", 12f, theme.muted))
                return
            }
            val actions = LinearLayout(activity).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
            fun selectionAction(label: String, selectAll: Boolean) = theme.action(label, quiet = true) {
                if (cancelSignal == null && holder.boundKey == row.key) {
                    val selection = selectedImagesByKey.getOrPut(row.key) { LinkedHashSet() }
                    selection.clear()
                    if (selectAll) images.mapTo(selection) { it.id }
                    holder.updateImageSelection()
                }
            }.apply {
                textSize = 11f
                minHeight = theme.dp(32)
                setPadding(theme.dp(8), 0, theme.dp(8), 0)
                isEnabled = enabled
            }
            actions.addView(selectionAction("全选", true), LinearLayout.LayoutParams(theme.dp(54), theme.dp(32)))
            actions.addView(selectionAction("清空", false), LinearLayout.LayoutParams(theme.dp(54), theme.dp(32)))
            holder.imageContent.addView(actions)
            val generation = holder.bindGeneration
            images.withIndex().toList().chunked(3).forEach { group ->
                val gridRow = LinearLayout(activity).apply { isBaselineAligned = false }
                group.forEach { (imageIndex, media) ->
                    val tile = SquareTile().apply {
                        clipToOutline = true
                        background = theme.shape(theme.card, 10, theme.border)
                        isClickable = true
                        isFocusable = true
                        isEnabled = enabled
                    }
                    val preview = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tile.addView(preview, FrameLayout.LayoutParams(-1, -1))
                    val unavailable = theme.label("加载中…", 11f, theme.muted).apply {
                        gravity = Gravity.CENTER
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tile.addView(unavailable, FrameLayout.LayoutParams(-1, -1))
                    val check = theme.label("✓", 14f, android.graphics.Color.WHITE).apply {
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                        background = theme.shape(theme.accent, 20)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tile.addView(check, FrameLayout.LayoutParams(theme.dp(24), theme.dp(24), Gravity.TOP or Gravity.END).apply {
                        topMargin = theme.dp(5)
                        marginEnd = theme.dp(5)
                    })
                    holder.imageTiles += ImageTile(media.id, imageIndex, tile, preview, check)
                    tile.setOnClickListener {
                        if (cancelSignal != null || holder.boundKey != row.key || holder.bindGeneration != generation) return@setOnClickListener
                        val selection = selectedImagesByKey.getOrPut(row.key) { images.mapTo(LinkedHashSet()) { it.id } }
                        if (!selection.add(media.id)) selection.remove(media.id)
                        holder.updateImageSelection()
                    }
                    loadThumbnail(media.id) { bitmap ->
                        if (holder.boundKey == row.key && holder.bindGeneration == generation) {
                            preview.setImageBitmap(bitmap)
                            unavailable.text = "不可用"
                            unavailable.visibility = if (bitmap == null) View.VISIBLE else View.GONE
                        }
                    }
                    gridRow.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply {
                        marginEnd = theme.dp(3)
                        bottomMargin = theme.dp(3)
                    })
                }
                repeat(3 - group.size) {
                    gridRow.addView(Space(activity), LinearLayout.LayoutParams(0, 1, 1f).apply { marginEnd = theme.dp(3) })
                }
                holder.imageContent.addView(gridRow, LinearLayout.LayoutParams(-1, -2))
            }
            holder.updateImageSelection()
        }
    }

    private inner class SquareTile : FrameLayout(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val side = View.MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
            val exact = View.MeasureSpec.makeMeasureSpec(side, View.MeasureSpec.EXACTLY)
            super.onMeasure(exact, exact)
            setMeasuredDimension(side, side)
        }
    }

    private inner class ExportRowHolder(
        val row: LinearLayout,
        private val checkmark: TextView,
        val title: TextView,
        val summary: TextView,
        val imageToggle: TextView,
        val imageContent: LinearLayout,
    ) : RecyclerView.ViewHolder(row) {
        var boundKey = ""
        var bindGeneration = 0
        val imageTiles = ArrayList<ImageTile>()

        fun updateImageSelection() {
            val images = mediaByKey[boundKey]
            val selection = selectedImagesByKey[boundKey].orEmpty()
            val arrow = if (boundKey in expandedKeys) "▴" else "▾"
            imageToggle.text = if (images == null) "选择图片 $arrow"
                else "选择图片 · 图${images.size} · 已选${images.count { it.id in selection }}/${images.size} $arrow"
            imageTiles.forEach { tile ->
                val checked = tile.id in selection
                tile.check.visibility = if (checked) View.VISIBLE else View.GONE
                tile.tile.isSelected = checked
                val description = "图片 ${tile.index + 1}${if (checked) "，已选择" else "，未选择"}"
                tile.tile.contentDescription = description
                tile.preview.contentDescription = description
            }
        }

        fun markSelection(checked: Boolean, enabled: Boolean) {
            checkmark.text = if (checked) "✓" else ""
            checkmark.background = if (checked) theme.shape(theme.accent, 4, theme.accent)
            else theme.shape(theme.card, 4, theme.border)
            checkmark.alpha = if (enabled) 1f else .45f
        }
    }

    private data class ImageTile(val id: String, val index: Int, val tile: FrameLayout, val preview: ImageView, val check: TextView)

    private data class ExportPick(val moment: SavedMoment, val selectedImages: Set<String>?)

    private data class ExportRowCache(
        val moment: SavedMoment,
        val key: String,
        val mediaSummary: String,
        var historyEntry: MomentsExportHistoryEntry?,
    )

    companion object {
        private val imageExecutor = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "yanwai-moments-export-images").apply { isDaemon = true }
        }
        private val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "yanwai-moments-export").apply { isDaemon = true }
        }

        fun show(
            activity: Activity,
            moments: List<SavedMoment>,
            note: String = "选择朋友圈并搜索作者、正文或 snsId。",
        ): MomentsExportPanel = MomentsExportPanel(activity, moments, note).also { it.show() }
    }
}
