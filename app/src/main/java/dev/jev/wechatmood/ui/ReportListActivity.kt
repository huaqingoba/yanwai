package dev.jev.wechatmood.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.glass.LiquidGlassDialogBuilder
import dev.jev.wechatmood.databinding.ReportListRowBinding
import dev.jev.wechatmood.databinding.ReportPageBinding
import dev.jev.wechatmood.report.ReportJobs
import dev.jev.wechatmood.report.ReportNotifications
import dev.jev.wechatmood.report.ReportStore
import dev.jev.wechatmood.report.StoredReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReportListActivity : AppCompatActivity() {
    private lateinit var binding: ReportPageBinding
    private val rows = ReportRows()
    private val talker by lazy { intent.getStringExtra(EXTRA_TALKER) }
    private var refresh: Job? = null

    private val noticePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        updateNotificationAction()
    }

    override fun onResume() {
        super.onResume()
        updateNotificationAction()
    }

    private fun updateNotificationAction() {
        binding.save.visibility = if (ReportNotifications.progressEnabled(this)) View.GONE else View.VISIBLE
    }

    private fun enableNotifications() {
        val prefs = getSharedPreferences(ReportJobs.PREFS, MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            (!prefs.getBoolean("notifications_requested", false) || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            prefs.edit().putBoolean("notifications_requested", true).apply()
            noticePermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            ReportNotifications.channels(this)
            val settings = if (getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled())
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, ReportNotifications.PROGRESS)
            else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            startActivity(settings.putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ReportPageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // The shared reader layout has no side gutters; keep the history list's existing spacing.
        val horizontal = (resources.displayMetrics.density * 16).toInt()
        binding.contentArea.setPadding(horizontal, binding.contentArea.paddingTop, horizontal, binding.contentArea.paddingBottom)
        if (talker != null) title = "本对话历史报告"
        binding.heading.text = title
        binding.save.text = "开启通知"
        binding.save.setOnClickListener { enableNotifications() }
        binding.back.setOnClickListener { finish() }
        binding.status.text = "正在读取报告…"
        val list = ListView(this).apply {
            cacheColorHint = Color.TRANSPARENT
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = (resources.displayMetrics.density * 12 + .5f).toInt()
        }
        binding.contentArea.addView(list, 0)
        list.emptyView = binding.status
        list.adapter = rows
        list.setOnItemClickListener { _, _, position, _ ->
            startActivity(ReportViewActivity.intent(this, rows.getItem(position).id))
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            confirmDelete(rows.getItem(position))
            true
        }
    }

    override fun onStart() {
        super.onStart()
        refresh = lifecycleScope.launch {
            ReportStore.changes.collectLatest {
                try {
                    rows.replace(withContext(Dispatchers.IO) { ReportStore.list(filesDir, talker) })
                    binding.status.text = if (talker != null) "这个对话还没有生成过报告。点标题行的『生成报告』试试。"
                        else "还没有生成过报告。在聊天里长按『分析』开关或点面板标题行的『生成报告』。"
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    rows.replace(emptyList())
                    binding.status.text = "无法读取报告：${e.localizedMessage ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    override fun onStop() {
        refresh?.cancel()
        super.onStop()
    }

    private fun confirmDelete(report: StoredReport) {
        LiquidGlassDialogBuilder(this).setTitle("删除这份关系报告？").setMessage(report.title)
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            ReportStore.delete(filesDir, report.id)
                            ReportJobs.markRead(applicationContext, report.id)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        Toast.makeText(this@ReportListActivity, "删除失败：${e.localizedMessage ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                    }
                }
            }.show()
    }

    private inner class ReportRows : BaseAdapter() {
        private var reports = emptyList<StoredReport>()

        fun replace(items: List<StoredReport>) {
            reports = items
            notifyDataSetChanged()
        }

        override fun getCount() = reports.size
        override fun getItem(position: Int) = reports[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let(ReportListRowBinding::bind) ?: ReportListRowBinding.inflate(layoutInflater, parent, false)
            val report = getItem(position)
            row.contactTime.text = report.title
            row.details.text = "${report.range} · 实际 ${report.count} 条"
            row.summary.text = report.summary
            return row.root
        }
    }

    companion object {
        const val EXTRA_TALKER = "dev.jev.wechatmood.extra.REPORT_TALKER"
    }
}
