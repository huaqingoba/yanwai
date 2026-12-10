package dev.jev.wechatmood.hook

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.Toast
import dev.jev.wechatmood.core.ReplyWeatherBridge
import dev.jev.wechatmood.reply.ReplyWeatherStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class ReplyWeatherRow(context: Context, theme: ReplyTheme, private val scope: CoroutineScope,
    openSettings: () -> Unit) : LinearLayout(context) {
    private val label = theme.label("正在读取天气…", 12f, theme.muted).apply {
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }
    private val action = theme.label("获取中…", 12f, theme.muted).apply {
        setSingleLine(true)
        gravity = Gravity.CENTER
        minHeight = theme.dp(26)
        setPadding(theme.dp(9), 0, theme.dp(9), 0)
        background = theme.shape(theme.soft, 8)
    }
    private var status: ReplyWeatherStatus? = null
    private var busy = false
    private val updateAge = Runnable { render() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        setPadding(theme.dp(10), 0, theme.dp(6), 0)
        background = RippleDrawable(ColorStateList.valueOf(theme.soft), theme.shape(theme.card, 10), null)
        addView(label, LayoutParams(0, MATCH_PARENT, 1f))
        addView(action, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = theme.dp(6) })
        // The whole row, including the visible action, is one touch and accessibility target.
        label.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        action.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = true
        setOnClickListener {
            val current = status
            if (current?.enabled == true && !current.permitted) openSettings()
            else request(refresh = current != null)
        }
        isEnabled = false
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        // Also pick up permission/switch changes when returning from the module settings.
        if (hasWindowFocus) request() else removeCallbacks(updateAge)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(updateAge)
        super.onDetachedFromWindow()
    }

    private fun request(refresh: Boolean = false) {
        if (busy) return
        val enable = refresh && status?.enabled == false
        busy = true
        render()
        scope.launch {
            try {
                val (updated, failed) = ReplyWeatherBridge.request(context, refresh, enable)
                status = updated
                if (failed) toast("未能刷新天气，请稍后重试")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (!refresh || enable) status = null
                toast(if (refresh) "未能刷新天气，请稍后重试" else "天气状态读取失败，请重试")
            } finally {
                busy = false
                if (isAttachedToWindow) render()
            }
        }
    }

    private fun render() {
        val now = System.currentTimeMillis()
        label.text = status?.text(now) ?: if (busy) "正在读取天气…" else "天气状态暂不可用"
        action.text = if (busy) "获取中…" else status?.actionLabel ?: "重试"
        contentDescription = "${label.text}，${action.text}"
        isEnabled = !busy
        removeCallbacks(updateAge)
        if (!busy && hasWindowFocus()) status?.nextUpdateDelay(now)?.let { postDelayed(updateAge, it) }
    }

    private fun toast(message: String) {
        if (isAttachedToWindow) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
