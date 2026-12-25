package dev.jev.wechatmood.hook

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.Toast
import dev.jev.wechatmood.core.PanelColor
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
        background = theme.shape(PanelColor.alpha(theme.soft, 0.14f), 8,
            PanelColor.alpha(theme.border, 0.24f))
    }
    private var status: ReplyWeatherStatus? = null
    private var busy = false
    private val updateAge = Runnable { render() }
    private val autoRefresh = Runnable {
        if (active && status?.enabled == true && status?.permitted == true && !busy)
            request(refresh = true, force = true, reportFailure = false)
    }
    private var active = false
    private var openedInVisibleSession = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        setPadding(theme.dp(10), 0, theme.dp(6), 0)
        background = RippleDrawable(ColorStateList.valueOf(PanelColor.alpha(theme.accent, 0.16f)),
            theme.shape(Color.TRANSPARENT, 10), null)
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
        updateActiveState()
    }

    override fun onVisibilityChanged(changedView: android.view.View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateActiveState()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        openedInVisibleSession = false
        updateActiveState()
    }

    override fun onDetachedFromWindow() {
        openedInVisibleSession = false
        active = false
        clearTimers()
        super.onDetachedFromWindow()
    }

    private fun updateActiveState() {
        val shown = isAttachedToWindow && isShown
        if (!shown) {
            openedInVisibleSession = false
            active = false
            clearTimers()
            return
        }
        val focused = hasWindowFocus()
        active = focused
        if (!focused) {
            clearTimers()
            return
        }
        if (!openedInVisibleSession) {
            openedInVisibleSession = true
            // Read STATUS first; only enabled weather with an existing permission gets an
            // automatic forced refresh. Both requests stay silent on failure.
            request(refreshAfterStatus = true, reportFailure = false)
        } else {
            // Returning from settings picks up an explicit switch or permission change.
            request(reportFailure = false)
        }
    }

    private fun request(refresh: Boolean = false, force: Boolean = false, reportFailure: Boolean = true,
        refreshAfterStatus: Boolean = false) {
        if (busy) return
        val enable = refresh && status?.enabled == false
        busy = true
        render()
        scope.launch {
            try {
                val (updated, initialFailure) = ReplyWeatherBridge.request(context, refresh, enable, force)
                status = updated
                var failed = initialFailure
                if (refreshAfterStatus && updated.enabled && updated.permitted) {
                    val (refreshed, refreshFailed) = ReplyWeatherBridge.request(context,
                        refresh = true, enable = false, force = true)
                    status = refreshed
                    failed = refreshFailed
                }
                if (reportFailure && failed) toast("未能刷新天气，请稍后重试")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Automatic status/refresh failures keep the last usable snapshot so the row can
                // render its existing expiry text instead of flashing an unavailable state.
                if ((!refresh || enable) && !refreshAfterStatus) status = null
                if (reportFailure) toast(if (refresh) "未能刷新天气，请稍后重试" else "天气状态读取失败，请重试")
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
        removeCallbacks(autoRefresh)
        if (!busy && active) {
            status?.nextUpdateDelay(now)?.let { postDelayed(updateAge, it) }
            status?.takeIf { it.enabled && it.permitted }?.let {
                postDelayed(autoRefresh, it.refreshMinutes * 60_000L)
            }
        }
    }

    private fun clearTimers() {
        removeCallbacks(updateAge)
        removeCallbacks(autoRefresh)
    }

    private fun toast(message: String) {
        if (isAttachedToWindow) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
