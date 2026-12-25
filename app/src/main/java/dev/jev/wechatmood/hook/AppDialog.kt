package dev.jev.wechatmood.hook

import android.app.AlertDialog
import android.os.Build
import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import java.util.WeakHashMap
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView

/** Created for each opening so all widgets use the host's current night mode. */
internal class AppDialog(private val context: Context) {
    val theme = ReplyTheme(context)
    val platformTheme = if (theme.dark) android.R.style.Theme_Material_Dialog_Alert
        else android.R.style.Theme_Material_Light_Dialog_Alert
    private val horizontal = theme.dp(20)
    private val vertical = theme.dp(16)
    val itemGap = theme.dp(12)

    fun background() = theme.shape(theme.dialogSurface, 16, theme.border)

    fun padContent(view: View) = view.setPadding(horizontal, vertical, horizontal, vertical)

    fun spaceItems(list: LinearLayout) {
        list.dividerDrawable = GradientDrawable().apply {
            setSize(0, itemGap)
            setColor(Color.TRANSPARENT)
        }
        list.showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    }

    fun title(value: CharSequence) = theme.label(value.toString(), 16f, bold = true).apply {
        setPadding(horizontal, vertical, horizontal, 0)
        isAccessibilityHeading = true
    }

    fun bodyText(view: TextView, secondary: Boolean = false) {
        view.textSize = if (secondary) 12f else 14f
        view.setTextColor(if (secondary) theme.muted else theme.ink)
    }

    private fun enabledColors(color: Int) = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(theme.muted, color)
    )

    private fun ripple(color: Int) = RippleDrawable(
        ColorStateList.valueOf((color and 0x00FFFFFF) or 0x22000000), null, theme.shape(Color.WHITE, 12)
    )

    fun button(view: TextView, destructive: Boolean = false) {
        val color = theme.dialogButtonColor(destructive)
        view.apply {
            textSize = 14f
            setTextColor(enabledColors(color))
            minHeight = theme.dp(44)
            minWidth = theme.dp(44)
            gravity = Gravity.CENTER
            setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6))
            stateListAnimator = null
            backgroundTintList = null
            background = ripple(color)
        }
    }

    fun input(view: EditText) = view.apply {
        textSize = 14f
        setTextColor(enabledColors(theme.ink))
        setHintTextColor(theme.muted)
        minHeight = theme.dp(44)
        backgroundTintList = null
        fun surface(focused: Boolean) = theme.shape(theme.card, 12,
            if (focused) theme.accent else theme.border)
        background = surface(false)
        setOnFocusChangeListener { _, focused -> background = surface(focused) }
        setPadding(theme.dp(12), theme.dp(8), theme.dp(12), theme.dp(8))
    }

    fun radio(view: RadioButton) = view.apply {
        textSize = 14f
        setTextColor(enabledColors(theme.ink))
        minHeight = theme.dp(44)
        buttonTintList = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(theme.border, theme.accent, theme.muted)
        )
        background = ripple(theme.accent)
    }

    fun content(view: View) = FrameLayout(view.context).apply {
        padContent(this)
        addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    // Keep the platform buttons and list. Callers replace click listeners, disable buttons
    // and rebind list rows after creation. Styling must not take over any of those callbacks.
    fun decorate(dialog: AlertDialog, destructive: Boolean = false) {
        dialog.create()
        decorateBackground(dialog)
        dialog.findViewById<TextView>(android.R.id.message)?.let {
            bodyText(it)
            padContent(it)
        }
        dialog.listView?.apply {
            padContent(this)
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = itemGap
            selector = ripple(theme.accent)
        }
        for (which in listOf(AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
            dialog.getButton(which)?.let { button(it, destructive && which == AlertDialog.BUTTON_POSITIVE) }
        }
    }



    private fun decorateBackground(dialog: AlertDialog) {
        val window = dialog.window ?: return
        val activity = context.activityOrNull()
        if (activity == null || (context.packageName != "com.tencent.mm" && activity.packageName != "com.tencent.mm") ||
            activity.isFinishing || activity.isDestroyed) {
            window.setBackgroundDrawable(theme.shape(theme.dialogSurface, 24, theme.border))
            return
        }
        // decorate can also be called by existing clients after create; never install twice.
        if (frostedDialogs.put(dialog, true) != null) return
        val density = context.resources.displayMetrics.density
        val drawable = ReplyPanelBackdropDrawable(theme.dialogSurface, density)
        drawable.setStyle(ModulePrefs.panelStyle.normalized, density)
        window.setBackgroundDrawable(drawable)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        window.setDimAmount(0f)
        if (Build.VERSION.SDK_INT >= 31) {
            window.setBackgroundBlurRadius(0)
            window.attributes = window.attributes.apply {
                setBlurBehindRadius(0)
                flags = flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            }
        }
        val decorView = window.decorView
        decorView.clipToOutline = true
        // The platform AlertController can add opaque section backgrounds over the window surface.
        // Clear only its container panels; custom cards and input backgrounds keep their own styling.
        for (name in listOf("parentPanel", "topPanel", "contentPanel", "customPanel", "buttonPanel")) {
            val id = context.resources.getIdentifier(name, "id", "android")
            if (id != 0) dialog.findViewById<View>(id)?.background = null
        }
        var capture: ReplyPanelBackdropCapture? = null
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (capture != null || activity.isFinishing || activity.isDestroyed) return
                runCatching {
                    capture = ReplyPanelBackdropCapture(activity.window.decorView, decorView, drawable) { decorView.invalidate() }
                    capture?.setStyle(ModulePrefs.panelStyle.normalized, density)
                }.onFailure { MoodLog.e("DIALOG_BLUR_CAPTURE_FAILED 使用半透明底色", it) }
            }
            override fun onViewDetachedFromWindow(v: View) {
                val previous = capture
                capture = null
                if (previous != null) previous.close() else drawable.release()
            }
        }
        decorView.addOnAttachStateChangeListener(listener)
        if (decorView.isAttachedToWindow) listener.onViewAttachedToWindow(decorView)
        MoodLog.i("DIALOG_BLUR_APPLY mode=panel-backdrop transparency=${ModulePrefs.panelStyle.normalized.transparency} " +
            "blur=${ModulePrefs.panelStyle.normalized.blur}")
    }

    private class Builder(context: Context, val style: AppDialog, val destructive: Boolean) :
        AlertDialog.Builder(context, style.platformTheme) {
        override fun setTitle(title: CharSequence): AlertDialog.Builder {
            super.setTitle(title)
            return setCustomTitle(style.title(title))
        }

        override fun setView(view: View): AlertDialog.Builder = super.setView(style.content(view))

        override fun setItems(items: Array<out CharSequence>, listener: DialogInterface.OnClickListener): AlertDialog.Builder {
            val adapter = object : ArrayAdapter<CharSequence>(context, android.R.layout.simple_list_item_1, items) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getView(position, convertView, parent) as TextView).apply {
                        style.bodyText(this)
                        setPadding(0, 0, 0, 0)
                        minHeight = style.theme.dp(44)
                    }
            }
            return setAdapter(adapter, listener)
        }

        override fun create(): AlertDialog = super.create().also { style.decorate(it, destructive) }
    }

    fun builder(destructive: Boolean = false): AlertDialog.Builder = Builder(context, this, destructive)

    companion object {
        private val frostedDialogs = WeakHashMap<AlertDialog, Boolean>()
        // The settings app shares the contact editor, message count input and diagnostics.
        fun forHost(context: Context) = if (context.packageName == "com.tencent.mm") AppDialog(context) else null

        fun builder(context: Context, destructive: Boolean = false): AlertDialog.Builder =
            forHost(context)?.builder(destructive) ?: AppDialog(context).builder(destructive)
    }
}
