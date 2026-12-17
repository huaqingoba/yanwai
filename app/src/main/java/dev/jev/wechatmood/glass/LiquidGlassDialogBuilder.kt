package dev.jev.wechatmood.glass

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText

/** Same Material builder contract; decorating never replaces a caller's show/click listeners. */
internal class LiquidGlassDialogBuilder(context: Context) : MaterialAlertDialogBuilder(context) {
    override fun create(): AlertDialog = super.create().also { dialog ->
        dialog.window?.let { window ->
            val surface = LiquidGlass.surface(window.decorView, radiusDp = 24f,
                tintAlpha = GlassMaterial.DIALOG_TINT_ALPHA)
            window.decorView.background = surface
            window.decorView.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) = surface.getOutline(outline)
            }
            window.decorView.clipToOutline = true
            window.decorView.elevation = context.resources.displayMetrics.density * 16f
            activity(context)?.let { LiquidGlass.frozenBackdrop(window.decorView, it.window.decorView, surface) }
        }
        decorateInputs(dialog.window?.decorView)
    }

    private fun decorateInputs(view: View?) {
        if (view is EditText && view !is TextInputEditText) {
            val padding = (context.resources.displayMetrics.density * 12).toInt()
            view.backgroundTintList = null
            val surface = LiquidGlass.surface(view, 14f, tintAlpha = GlassMaterial.SURFACE_TINT_ALPHA)
            view.background = surface
            activity(context)?.let { LiquidGlass.frozenBackdrop(view, it.window.decorView, surface) }
            view.setPadding(padding, padding, padding, padding)
        }
        if (view is ViewGroup) for (index in 0 until view.childCount) decorateInputs(view.getChildAt(index))
    }

    private fun activity(value: Context): Activity? {
        var current = value
        while (current is ContextWrapper) {
            if (current is Activity) return current
            val next = current.baseContext
            if (next === current) break
            current = next
        }
        return current as? Activity
    }
}
