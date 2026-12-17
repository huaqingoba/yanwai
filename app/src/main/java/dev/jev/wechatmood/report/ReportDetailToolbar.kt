package dev.jev.wechatmood.report

import android.app.Activity
import android.content.Context
import android.text.Layout
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import dev.jev.wechatmood.glass.GlassMaterial
import dev.jev.wechatmood.glass.LiquidGlass
import dev.jev.wechatmood.hook.ReplyTheme
import kotlin.math.ceil

/** Keep save and fullscreen reachable, including with the longer exit label and large fonts. */
internal class ReportDetailToolbar(context: Context, private val theme: ReplyTheme,
    private val back: TextView, title: TextView, private val skin: TextView,
    private val save: TextView, private val fullscreen: TextView) : LinearLayout(context) {
    private val more = theme.action("⋮") { showMore() }.apply {
        minimumWidth = theme.dp(48)
        setSingleLine(true)
        contentDescription = "更多报告操作"
    }
    private val actions = LinearLayout(context).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        listOf(skin, more, save, fullscreen).forEach { action ->
            addView(action, LayoutParams(-2, -2).apply { marginStart = theme.dp(6) })
        }
    }
    private val navigation = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        minimumHeight = theme.dp(56)
        addView(back, LayoutParams(-2, -2))
        addView(title, LayoutParams(0, -2, 1f).apply {
            marginStart = theme.dp(8); marginEnd = theme.dp(8)
        })
        addView(actions, LayoutParams(-2, -2))
    }

    init {
        orientation = VERTICAL
        minimumHeight = theme.dp(56)
        val glass = LiquidGlass.surface(this, radiusDp = 0f, fill = theme.surface,
            tintAlpha = GlassMaterial.DIALOG_TINT_ALPHA, border = theme.border)
        background = glass
        (context as? Activity)?.let { LiquidGlass.frozenBackdrop(this, it.window.decorView, glass) }
        addView(navigation, LayoutParams(-1, -2))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        // Reserve a readable title and the longer label before entry, so toggling does not move actions.
        val fixed = desiredWidth(back) + theme.dp(64) + desiredWidth(save) +
            desiredWidth(fullscreen, "退出全屏") + theme.dp(18)
        val overflow = width < fixed + desiredWidth(skin)
        val stacked = width < fixed + desiredWidth(more)
        skin.visibility = if (overflow) View.GONE else View.VISIBLE
        more.visibility = if (overflow) View.VISIBLE else View.GONE
        val parent = if (stacked) this else navigation
        if (actions.parent !== parent) {
            (actions.parent as? ViewGroup)?.removeView(actions)
            parent.addView(actions, LayoutParams(if (stacked) -1 else -2, -2))
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun desiredWidth(view: TextView, label: CharSequence = view.text) =
        maxOf(view.minimumWidth, ceil(Layout.getDesiredWidth(label, view.paint)).toInt() +
            view.compoundPaddingLeft + view.compoundPaddingRight)

    private fun showMore() {
        PopupMenu(context, more).apply {
            menu.add("样式").isEnabled = skin.isEnabled
            setOnMenuItemClickListener { skin.performClick(); true }
            show()
        }
    }
}
