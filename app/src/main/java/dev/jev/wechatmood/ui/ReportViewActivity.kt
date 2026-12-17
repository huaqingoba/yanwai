package dev.jev.wechatmood.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.ReportPageBinding
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.hook.ReplyReportFullscreen
import dev.jev.wechatmood.hook.ReplyReportFullscreenWindow
import dev.jev.wechatmood.hook.ReplyReportFullscreenContent
import dev.jev.wechatmood.hook.ReplyReportFullscreenInsets
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.glass.LiquidGlassDialogBuilder
import dev.jev.wechatmood.report.ReportDownloads
import dev.jev.wechatmood.report.ReportId
import dev.jev.wechatmood.report.ReportImageCapture
import dev.jev.wechatmood.report.ReportImages
import dev.jev.wechatmood.report.ReportJobs
import dev.jev.wechatmood.report.ReportStore
import dev.jev.wechatmood.report.ReportReading
import dev.jev.wechatmood.report.ReportSaveFormat
import dev.jev.wechatmood.report.ReportSkin
import dev.jev.wechatmood.report.ReportSkinSettings
import dev.jev.wechatmood.report.ReportWebContent
import dev.jev.wechatmood.report.ReportWebSafeArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class ReportViewActivity : AppCompatActivity() {
    private lateinit var binding: ReportPageBinding
    private val download by viewModels<ReportDownloadModel>()
    private var reportId: ReportId? = null
    private var web: WebView? = null
    private val htmlSafeArea = ReportWebSafeArea { web }
    private var pageJob: Job? = null
    private var skinPicker: AlertDialog? = null
    private var savePicker: AlertDialog? = null
    private var imageCapture: ReportImageCapture? = null
    private var imageBackground = 0xffffffff.toInt()
    private var pageRevision = 0
    private var loadingReport = false
    private var readFailed = false
    private var pendingSaveFormat: ReportSaveFormat? = null
    private var displayedSkin: ReportSkin? = null
    private var wrappedReport = false
    private lateinit var reportFullscreen: ReplyReportFullscreen
    private lateinit var fullscreenWindow: ReplyReportFullscreenWindow
    private lateinit var fullscreenContent: ReplyReportFullscreenContent
    private val exitFullscreen = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { reportFullscreen.onBackPressed() }
    }
    private val writePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val format = pendingSaveFormat
        pendingSaveFormat = null
        if (granted && format != null) {
            pendingSaveFormat = format
            updateSaveActions()
        }
        else if (!granted) showDownloadMessage("保存失败：未获得写入公共存储目录的权限")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ReportPageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.contentArea.setBackgroundColor(getColor(R.color.report_background))
        binding.save.visibility = View.VISIBLE
        binding.save.isEnabled = false
        binding.skin.visibility = View.VISIBLE
        binding.skin.isEnabled = false
        binding.back.setOnClickListener { finish() }
        bindFullscreen()
        val uri = intent.data?.takeIf { it.scheme == SCHEME }
        val id = ReportId.parse(uri?.authority, uri?.pathSegments?.singleOrNull())
        if (id == null) {
            binding.status.text = "无法打开报告：报告编号无效"
            return
        }
        reportId = id
        pendingSaveFormat = ReportSaveFormat.entries.firstOrNull { it.name == savedInstanceState?.getString("pending_save_format") }
        download.message.observe(this) { message ->
            if (message != null) {
                showDownloadMessage(message)
                download.message.value = null
            }
        }
        download.saving.observe(this) { updateSaveActions() }
        binding.save.setOnClickListener {
            if (savePicker?.isShowing == true) return@setOnClickListener
            savePicker = LiquidGlassDialogBuilder(this).setTitle("保存报告")
                .setItems(ReportSaveFormat.entries.map { it.label }.toTypedArray()) { dialog, index ->
                    dialog.dismiss()
                    val format = ReportSaveFormat.entries[index]
                    val continueSave = {
                        if (Build.VERSION.SDK_INT == 28 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                            pendingSaveFormat = format
                            writePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        } else saveReport(format)
                    }
                    if (wrappedReport) AppDialog.builder(this).setTitle("保存年度 Wrapped")
                        .setMessage("导出的 HTML 或图片可能包含联系人姓名和你选择的聊天原文。文件会保存到下载目录或相册，请先检查后再分享。")
                        .setNegativeButton("取消", null).setPositiveButton("继续保存") { _, _ -> continueSave() }.show()
                    else continueSave()
                }.show()
        }
        binding.skin.setOnClickListener { selectSkin(id) }
        loadReport(id)
    }

    private fun bindFullscreen() {
        fullscreenWindow = ReplyReportFullscreenWindow(window, normalDecorFitsSystemWindows = false)
        fullscreenContent = ReplyReportFullscreenContent(binding.root, binding.contentArea) { safe ->
            htmlSafeArea.applyInsets(safe.top, safe.bottom)
        }
        reportFullscreen = ReplyReportFullscreen(emptyList(),
            { web?.visibility == View.VISIBLE && imageCapture?.isReady == true && !loadingReport && !readFailed },
            { fullscreen ->
                if (fullscreen) {
                    val dark = displayedSkin == ReportSkin.WRAPPED ||
                        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                    fullscreenContent.enter(imageBackground)
                    fullscreenWindow.enter(dark)
                    fullscreenContent.applyInsets(ReplyReportFullscreenInsets.resolve(ViewCompat.getRootWindowInsets(binding.root)))
                } else {
                    fullscreenWindow.restore()
                    fullscreenContent.restore()
                }
                exitFullscreen.isEnabled = fullscreen
                ViewCompat.requestApplyInsets(binding.root)
            })
        reportFullscreen.bindAction(binding.fullscreen)
        reportFullscreen.bindToolbar(binding.toolbar)
        binding.fullscreen.visibility = View.VISIBLE
        binding.fullscreen.isEnabled = false
        onBackPressedDispatcher.addCallback(this, exitFullscreen)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            if (reportFullscreen.isFullscreen) {
                fullscreenContent.applyInsets(ReplyReportFullscreenInsets.resolve(insets))
                WindowInsetsCompat.CONSUMED
            } else ViewCompat.onApplyWindowInsets(view, insets)
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun updateSaveActions() {
        val saving = download.saving.value == true
        binding.save.isEnabled = readFailed || (!loadingReport && imageCapture?.isReady == true && !saving)
        binding.skin.isEnabled = !loadingReport && displayedSkin != null && !saving
        binding.fullscreen.isEnabled = !loadingReport && !readFailed && imageCapture?.isReady == true
        if (binding.save.isEnabled && !readFailed && pendingSaveFormat != null &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            val format = requireNotNull(pendingSaveFormat)
            pendingSaveFormat = null
            saveReport(format)
        }
    }

    private fun saveReport(format: ReportSaveFormat) {
        val id = reportId ?: return
        val capture = imageCapture
        if (download.saving.value == true) return
        if (loadingReport || capture?.isReady != true) {
            showDownloadMessage("报告尚未完成渲染，请稍后再试")
            return
        }
        when (format) {
            ReportSaveFormat.HTML -> download.save(id, displayedSkin ?: ReportSkin.CLASSIC)
            ReportSaveFormat.IMAGE -> {
                val background = imageBackground
                download.saveImage(id) { capture.capture(background) }
            }
        }
    }

    private fun selectSkin(id: ReportId) {
        if (wrappedReport) return
        if (skinPicker?.isShowing == true) return
        val selected = displayedSkin ?: ReportSkinSettings.load(this)
        skinPicker = LiquidGlassDialogBuilder(this).setTitle("报告样式")
            .setSingleChoiceItems(ReportSkin.entries.map { it.label }.toTypedArray(), selected.ordinal) { dialog, index ->
                dialog.dismiss()
                val skin = ReportSkin.entries[index]
                if (skin != selected) {
                    binding.skin.isEnabled = false
                    lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) { ReportSkinSettings.save(this@ReportViewActivity, skin) }
                            loadReport(id)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            binding.skin.isEnabled = true
                            Toast.makeText(this@ReportViewActivity, e.localizedMessage, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }.setNegativeButton("取消", null).show()
    }

    /** Reload the saved JSON through the renderer; this path never starts an analysis job. */
    private fun loadReport(id: ReportId) {
        reportFullscreen.restore()
        val revision = ++pageRevision
        pageJob?.cancel()
        loadingReport = true
        readFailed = false
        binding.skin.isEnabled = false
        binding.save.isEnabled = false
        binding.fullscreen.isEnabled = false
        binding.status.text = "正在打开报告…"
        pageJob = lifecycleScope.launch {
            try {
                val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                val (skin, isWrapped, rendered) = withContext(Dispatchers.IO) {
                    val stored = ReportStore.open(filesDir, id)
                    val selected = if (stored.wrapped) ReportSkin.WRAPPED else ReportSkinSettings.load(this@ReportViewActivity)
                    val (contactTime, page) = ReportStore.forDisplay(filesDir, id, dark, selected)
                    Triple(selected, stored.wrapped, contactTime to ReportWebContent.forEmbeddedDisplay(this@ReportViewActivity, page))
                }
                wrappedReport = isWrapped
                binding.skin.visibility = if (isWrapped) View.GONE else View.VISIBLE
                val (contactTime, html) = rendered
                title = contactTime
                binding.heading.text = contactTime
                displayedSkin = skin
                showHtml(id, reportReaderHtml(html, id.stamp))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                binding.status.text = ReportReading.message(e)
                if (web != null) {
                    Toast.makeText(this@ReportViewActivity, ReportReading.message(e), Toast.LENGTH_LONG).show()
                    return@launch
                }
                binding.status.visibility = View.VISIBLE
                readFailed = true
                binding.save.text = "重新生成"
                binding.save.isEnabled = true
                binding.save.setOnClickListener {
                    val host = packageManager.getLaunchIntentForPackage("com.tencent.mm")
                    if (host != null) {
                        Toast.makeText(this@ReportViewActivity, "在当前微信对话的「报告」页重新生成", Toast.LENGTH_LONG).show()
                        runCatching { startActivity(host) }
                    }
                }
            } finally {
                if (revision == pageRevision) {
                    loadingReport = false
                    updateSaveActions()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!wrappedReport && displayedSkin != null && pageJob?.isActive != true && ReportSkinSettings.load(this) != displayedSkin)
            reportId?.let(::loadReport)
    }

    override fun onStop() {
        reportFullscreen.restore()
        super.onStop()
    }

    @Suppress("DEPRECATION")
    private fun showDownloadMessage(message: String) {
        // Android 12+ limits system text toasts to two lines. A visible activity can show the full path.
        val padding = (resources.displayMetrics.density * 12).toInt()
        val label = TextView(this).apply {
            text = message
            textSize = 14f
            maxWidth = resources.displayMetrics.widthPixels - 2 * padding
            setPadding(padding, padding, padding, padding)
            setBackgroundResource(R.drawable.status_pill)
            setTextColor(getColor(R.color.text_primary))
        }
        Toast(this).apply { duration = Toast.LENGTH_LONG; view = label }.show()
    }

    @Suppress("DEPRECATION")
    private fun showHtml(id: ReportId, html: String) {
        val wrapped = displayedSkin == ReportSkin.WRAPPED
        val background = if (wrapped) 0xff0a0a0f.toInt() else getColor(R.color.report_background)
        imageBackground = background
        val horizontal = if (wrapped) 0 else (resources.displayMetrics.density * 16).toInt()
        val vertical = if (wrapped) 0 else (resources.displayMetrics.density * 12).toInt()
        binding.contentArea.setPadding(horizontal, vertical, horizontal, vertical)
        binding.contentArea.setBackgroundColor(background)
        binding.status.setTextColor(if (wrapped) 0xfff5f5fa.toInt() else getColor(R.color.text_primary))
        web?.let { viewer ->
            viewer.setBackgroundColor(background)
            viewer.visibility = View.VISIBLE
            binding.status.visibility = View.GONE
            imageCapture?.beginLoad()
            ReportWebContent.load(viewer, html, htmlSafeArea)
            return
        }
        MoodLog.i("REPORT_WEBVIEW_CREATE stage=before host=app id=${id.stamp}")
        val viewer = try {
            ReportImageCapture.prepareWebView()
            WebView(this).also { MoodLog.i("REPORT_WEBVIEW_CREATE stage=after host=app result=ok id=${id.stamp}") }
        } catch (e: Throwable) {
            MoodLog.i("REPORT_WEBVIEW_CREATE stage=after host=app result=failed id=${id.stamp}")
            throw e
        }
        web = viewer
        imageCapture = ReportImageCapture(viewer, ::updateSaveActions)
        viewer.setPadding(0, 0, 0, 0)
        viewer.scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        viewer.setBackgroundColor(background)
        viewer.settings.apply {
            javaScriptEnabled = true
            allowContentAccess = false
            allowFileAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            blockNetworkLoads = true
            if (Build.VERSION.SDK_INT >= 33) {
                isAlgorithmicDarkeningAllowed = false
            } else if (Build.VERSION.SDK_INT >= 29) {
                forceDark = WebSettings.FORCE_DARK_OFF
            }
        }
        viewer.webViewClient = ReportWebContent.client(
            onFinished = { view ->
                if (view === web && view.visibility == View.VISIBLE && !isFinishing && !isDestroyed) {
                    htmlSafeArea.onPageFinished()
                    imageCapture?.onPageFinished()
                    val app = applicationContext
                    CoroutineScope(Dispatchers.IO).launch { ReportJobs.markRead(app, id) }
                }
            },
            onFailure = { view ->
                reportFullscreen.restore()
                imageCapture?.invalidate()
                view.visibility = View.GONE
                binding.status.text = "报告显示失败，请重新打开。"
                binding.status.visibility = View.VISIBLE
            }
        )
        binding.contentArea.addView(viewer, 0, FrameLayout.LayoutParams(-1, -1))
        binding.status.visibility = View.GONE
        imageCapture?.beginLoad()
        ReportWebContent.load(viewer, html, htmlSafeArea)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingSaveFormat?.let { outState.putString("pending_save_format", it.name) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        reportFullscreen.close()
        fullscreenWindow.restore()
        skinPicker?.dismiss()
        savePicker?.dismiss()
        imageCapture?.invalidate()
        web?.let { binding.contentArea.removeView(it); it.destroy() }
        super.onDestroy()
    }

    companion object {
        private const val SCHEME = "yanwai-report"

        internal fun intent(context: Context, id: ReportId): Intent = Intent(context, ReportViewActivity::class.java)
            .setData(Uri.Builder().scheme(SCHEME).authority(id.talkerHash).appendPath(id.stamp.toString()).build())
    }
}

/** Keep the generation time visible to the second in the body of the reader. */
internal fun reportReaderHtml(html: String, stamp: Long): String {
    val instant = Instant.ofEpochMilli(stamp)
    val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        .format(instant.atZone(ZoneId.systemDefault()))
    val generated = Regex("""(<time datetime="${Regex.escape(instant.toString())}">生成于 )[^<]*(</time>)""")
    val glassSurface = when {
        html.contains("--surface: #111118;") -> "rgba(17,17,24,.84)" // Wrapped keeps its authored night palette.
        html.contains("--card:#19251F") || html.contains("--bg:#1E1F22") -> "rgba(25,37,31,.84)"
        else -> "rgba(252,254,252,.84)"
    }
    val glass = """<style data-yanwai-glass="true">
        header,section,.temperature-panel,.hero,.metric,.stat {
          background-color:$glassSurface;
          background-image:linear-gradient(145deg,rgba(255,255,255,.16),transparent 48%),
            linear-gradient(325deg,rgba(255,255,255,.035),transparent 64%);
          border-color:rgba(255,255,255,.20);box-shadow:0 10px 28px rgba(16,42,34,.08);
          -webkit-backdrop-filter:blur(14px) saturate(1.12);backdrop-filter:blur(14px) saturate(1.12)
        }
        @media(prefers-color-scheme:dark){header,section,.temperature-panel,.hero,.metric,.stat{
          border-color:rgba(255,255,255,.16);box-shadow:0 12px 30px rgba(0,0,0,.20)}}
    </style>"""
    return generated.replace(html) { it.groupValues[1] + time + it.groupValues[2] }
        .let { if ("</head>" in it && "data-yanwai-glass" !in it) it.replaceFirst("</head>", "$glass</head>") else it }
}

/** Retain a user-initiated copy across rotation, including its final path or error toast. */
internal class ReportDownloadModel(app: Application) : AndroidViewModel(app) {
    val saving = MutableLiveData(false)
    val message = MutableLiveData<String?>()
    private val scope = MainScope()

    fun save(id: ReportId, skin: ReportSkin) = save {
        withContext(Dispatchers.IO) { ReportDownloads.save(it, ReportStore.open(it.filesDir, id), skin) }
    }

    fun saveImage(id: ReportId, capture: () -> Bitmap) = save { app ->
        ReportImages.requirePermission(app)
        val bitmap = capture()
        try {
            withContext(Dispatchers.IO) {
                val report = ReportStore.open(app.filesDir, id)
                ReportImages.save(app, bitmap, report.contact, id.stamp)
            }
        } finally { bitmap.recycle() }
    }

    private fun save(copy: suspend (Application) -> String) {
        if (saving.value == true) return
        saving.value = true
        scope.launch {
            val app = getApplication<Application>()
            message.value = try {
                val path = copy(app)
                "已保存到 $path"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { "保存失败：${e.localizedMessage ?: e.javaClass.simpleName}" }
            finally { saving.value = false }
        }
    }

    override fun onCleared() {
        scope.cancel()
    }
}
