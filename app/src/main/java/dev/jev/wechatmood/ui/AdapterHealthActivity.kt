package dev.jev.wechatmood.ui

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.HookHealth
import dev.jev.wechatmood.core.HookHealthEntry
import dev.jev.wechatmood.core.HookHealthPresentation
import dev.jev.wechatmood.core.HookHealthSnapshot
import dev.jev.wechatmood.databinding.ActivityAdapterHealthBinding
import dev.jev.wechatmood.glass.LiquidGlassCardView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AdapterHealthActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAdapterHealthBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        val darkBars = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !darkBars
            isAppearanceLightNavigationBars = !darkBars
        }
        binding = ActivityAdapterHealthBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationIcon(R.drawable.ic_back)
        binding.toolbar.navigationContentDescription = "返回"
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.refreshHealth.setOnClickListener { refresh() }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(binding.root)
        refresh()
    }

    private fun refresh() {
        refreshJob?.cancel()
        binding.refreshHealth.isEnabled = false
        refreshJob = uiScope.launch {
            val snapshot = withContext(Dispatchers.IO) { HookHealth.read(this@AdapterHealthActivity) }
            render(snapshot)
            binding.refreshHealth.isEnabled = true
        }
    }

    private fun render(snapshot: HookHealthSnapshot) {
        val entries = snapshot.displayEntries()
        val failures = entries.count { !it.ok }
        binding.healthHostSummary.text = HookHealthPresentation.hostSummary(snapshot)
        binding.healthWarning.visibility = if (snapshot.entries.isEmpty() || failures > 0) View.VISIBLE else View.GONE
        binding.healthWarning.text = when {
            snapshot.entries.isEmpty() -> "尚未收到微信进程上报；进入微信后再刷新。"
            failures > 0 -> "检测到 $failures 项未适配，请核对微信版本与 hook 定位方法。"
            else -> "当前登记的入口全部命中。"
        }
        binding.healthWarning.setTextColor(ContextCompat.getColor(this,
            if (snapshot.entries.isEmpty() || failures > 0) R.color.status_warning else R.color.status_success))
        binding.healthRows.removeAllViews()
        entries.forEach { entry -> binding.healthRows.addView(row(entry)) }
    }

    private fun row(entry: HookHealthEntry): View {
        val presentation = HookHealthPresentation.row(entry)
        val card = LiquidGlassCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
            contentDescription = "${entry.label}，${presentation.state}，${entry.detail}"
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        val titleLine = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = TextView(this).apply {
            text = presentation.icon
            textSize = 22f
            setTextColor(ContextCompat.getColor(this@AdapterHealthActivity,
                if (entry.ok) R.color.status_success else R.color.status_error))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
        }
        val title = TextView(this).apply {
            text = entry.label
            textSize = 17f
            setTextColor(ContextCompat.getColor(this@AdapterHealthActivity, R.color.text_primary))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        }
        val state = TextView(this).apply {
            text = presentation.state
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@AdapterHealthActivity,
                if (entry.ok) R.color.status_success else R.color.status_error))
        }
        titleLine.addView(icon)
        titleLine.addView(title)
        titleLine.addView(state)
        body.addView(titleLine)
        body.addView(TextView(this).apply {
            text = "方法：${entry.method}"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@AdapterHealthActivity, R.color.text_secondary))
            setPadding(dp(40), dp(6), 0, 0)
        })
        body.addView(TextView(this).apply {
            text = presentation.detail
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@AdapterHealthActivity, R.color.text_primary))
            setPadding(dp(40), dp(6), 0, 0)
        })
        card.addView(body)
        return card
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()

    override fun onDestroy() {
        refreshJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }
}
