package dev.jev.wechatmood.ui

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.databinding.ReportListRowBinding
import dev.jev.wechatmood.databinding.ReportPageBinding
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
    private var refresh: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ReportPageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.heading.text = title
        binding.back.setOnClickListener { finish() }
        binding.status.text = "正在读取报告…"
        val list = ListView(this)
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
                    rows.replace(withContext(Dispatchers.IO) { ReportStore.list(filesDir) })
                    binding.status.text = "还没有生成过报告。在聊天里长按『分析』开关 → 生成关系分析报告。"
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
        MaterialAlertDialogBuilder(this).setTitle("删除这份关系报告？").setMessage(report.title)
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { ReportStore.delete(filesDir, report.id) }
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
}
