package dev.jev.wechatmood.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.ReportPageBinding
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.report.ReportDownloads
import dev.jev.wechatmood.report.ReportFullscreenState
import dev.jev.wechatmood.report.ReportFullscreenWindow
import dev.jev.wechatmood.report.ReportId
import dev.jev.wechatmood.report.ReportJobs
import dev.jev.wechatmood.report.ReportStore
import dev.jev.wechatmood.report.ReportReading
import dev.jev.wechatmood.report.ReportSkin
import dev.jev.wechatmood.report.ReportSkinSettings
import dev.jev.wechatmood.report.ReportWebContent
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
    private var pageJob: Job? = null
    private var skinPicker: AlertDialog? = null
    private var downloadObserved = false
    private var displayedSkin: ReportSkin? = null
    private lateinit var fullscreenWindow: ReportFullscreenWindow
    private val fullscreenState = ReportFullscreenState(
        enter = { fullscreenWindow.enter(displayedSkin ?: ReportSkin.CLASSIC) },
        leave = { fullscreenWindow.restore() },
    )
    private val writePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) reportId?.let { download.save(it, displayedSkin ?: ReportSkin.CLASSIC) }
        else Toast.makeText(this, "保存失败：未获得写入下载目录的权限", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ReportPageBinding.inflate(layoutInflater)
        fullscreenWindow = ReportFullscreenWindow(window, binding.root, normalDecorFitsSystemWindows = false,
            toolbar = binding.toolbar, labels = listOf(binding.back, binding.heading, binding.skin, binding.fullscreen, binding.save, binding.status),
            body = binding.contentArea)
        setContentView(binding.root)
        binding.contentArea.setBackgroundColor(getColor(R.color.report_background))
        binding.save.visibility = View.VISIBLE
        binding.save.isEnabled = false
        binding.skin.visibility = View.VISIBLE
        binding.skin.isEnabled = false
        binding.fullscreen.visibility = View.VISIBLE
        binding.fullscreen.setOnClickListener {
            fullscreenState.toggle()
            binding.fullscreen.text = fullscreenState.label
        }
        binding.back.setOnClickListener { finish() }
        val uri = intent.data?.takeIf { it.scheme == SCHEME }
        val id = ReportId.parse(uri?.authority, uri?.pathSegments?.singleOrNull())
        if (id == null) {
            binding.status.text = "无法打开报告：报告编号无效"
            return
        }
        reportId = id
        download.message.observe(this) { message ->
            if (message != null) {
                showDownloadMessage(message)
                download.message.value = null
            }
        }
        binding.save.setOnClickListener {
            if (Build.VERSION.SDK_INT == 28 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                writePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            else download.save(id, displayedSkin ?: ReportSkin.CLASSIC)
        }
        binding.skin.setOnClickListener { selectSkin(id) }
        loadReport(id)
    }

    private fun selectSkin(id: ReportId) {
        if (skinPicker?.isShowing == true) return
        val selected = displayedSkin ?: ReportSkinSettings.load(this)
        skinPicker = AlertDialog.Builder(this).setTitle("报告样式")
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
        pageJob?.cancel()
        binding.skin.isEnabled = false
        binding.save.isEnabled = false
        binding.status.text = "正在打开报告…"
        pageJob = lifecycleScope.launch {
            try {
                val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                val (skin, rendered) = withContext(Dispatchers.IO) {
                    val selected = ReportSkinSettings.load(this@ReportViewActivity)
                    val (contactTime, page) = ReportStore.forDisplay(filesDir, id, dark, selected)
                    selected to (contactTime to ReportWebContent.forEmbeddedDisplay(this@ReportViewActivity, page))
                }
                val (contactTime, html) = rendered
                title = contactTime
                displayedSkin = skin
                showHtml(id, reportReaderHtml(html, id.stamp))
                fullscreenWindow.updateSkin(skin)
                binding.skin.isEnabled = true
                binding.save.isEnabled = download.saving.value != true
                if (!downloadObserved) {
                    download.saving.observe(this@ReportViewActivity) { binding.save.isEnabled = !it }
                    downloadObserved = true
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                binding.status.text = ReportReading.message(e)
                if (web != null) {
                    binding.skin.isEnabled = true
                    binding.save.isEnabled = download.saving.value != true
                    Toast.makeText(this@ReportViewActivity, ReportReading.message(e), Toast.LENGTH_LONG).show()
                    return@launch
                }
                binding.status.visibility = View.VISIBLE
                binding.save.text = "重新生成"
                binding.save.isEnabled = true
                binding.save.setOnClickListener {
                    val host = packageManager.getLaunchIntentForPackage("com.tencent.mm")
                    if (host != null) {
                        Toast.makeText(this@ReportViewActivity, "在当前微信对话的「报告」页重新生成", Toast.LENGTH_LONG).show()
                        runCatching { startActivity(host) }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (displayedSkin != null && pageJob?.isActive != true && ReportSkinSettings.load(this) != displayedSkin)
            reportId?.let(::loadReport)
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
        binding.contentArea.setBackgroundColor(background)
        binding.status.setTextColor(if (wrapped) 0xfff5f5fa.toInt() else getColor(R.color.text_primary))
        web?.let { viewer ->
            viewer.setBackgroundColor(background)
            viewer.visibility = View.VISIBLE
            binding.status.visibility = View.GONE
            ReportWebContent.load(viewer, html)
            return
        }
        MoodLog.i("REPORT_WEBVIEW_CREATE stage=before host=app id=${id.stamp}")
        val viewer = try {
            WebView(this).also { MoodLog.i("REPORT_WEBVIEW_CREATE stage=after host=app result=ok id=${id.stamp}") }
        } catch (e: Throwable) {
            MoodLog.i("REPORT_WEBVIEW_CREATE stage=after host=app result=failed id=${id.stamp}")
            throw e
        }
        web = viewer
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
                    val app = applicationContext
                    CoroutineScope(Dispatchers.IO).launch { ReportJobs.markRead(app, id) }
                }
            },
            onFailure = { view ->
                view.visibility = View.GONE
                binding.status.text = "报告显示失败，请重新打开。"
                binding.status.visibility = View.VISIBLE
            }
        )
        binding.contentArea.addView(viewer, 0)
        binding.status.visibility = View.GONE
        ReportWebContent.load(viewer, html)
    }

    override fun onDestroy() {
        skinPicker?.dismiss()
        fullscreenState.close()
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
    return generated.replace(html) { it.groupValues[1] + time + it.groupValues[2] }
}

/** Retain a user-initiated copy across rotation, including its final path or error toast. */
internal class ReportDownloadModel(app: Application) : AndroidViewModel(app) {
    val saving = MutableLiveData(false)
    val message = MutableLiveData<String?>()
    private val scope = MainScope()

    fun save(id: ReportId, skin: ReportSkin) {
        if (saving.value == true) return
        saving.value = true
        scope.launch {
            val app = getApplication<Application>()
            message.value = try {
                val path = withContext(Dispatchers.IO) { ReportDownloads.save(app, ReportStore.open(app.filesDir, id), skin) }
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
