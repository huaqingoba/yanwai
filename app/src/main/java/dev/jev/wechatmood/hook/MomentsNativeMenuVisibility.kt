package dev.jev.wechatmood.hook

import android.view.View
import dev.jev.wechatmood.core.MoodLog
import java.util.IdentityHashMap

/** One click owns these temporary alphas, then hands them to its card's first-draw gate. */
internal class MomentsNativeMenuVisibility {
    private val originalAlphas = IdentityHashMap<View, Float>()
    private var restored = false

    fun hide(view: View?, phase: String) {
        if (view == null || restored) return
        if (!originalAlphas.containsKey(view)) {
            originalAlphas[view] = view.alpha
            MoodLog.i("MOMENTS_NATIVE_HIDDEN kind=IMPROVE phase=$phase view=${view.javaClass.name}")
        }
        // The native show method may have reset an already recorded contentView's alpha.
        view.alpha = 0f
    }

    fun restore(reason: String) {
        if (restored) return
        restored = true
        val saved = originalAlphas.toMap()
        originalAlphas.clear()
        saved.forEach { (view, alpha) ->
            runCatching {
                if (view.alpha == 0f) view.alpha = alpha
            }.onFailure { MoodLog.w("MOMENTS_NATIVE_RESTORE_FAILED kind=IMPROVE reason=$reason ${it.javaClass.simpleName}") }
        }
        if (saved.isNotEmpty()) MoodLog.i("MOMENTS_NATIVE_SHOWN kind=IMPROVE reason=$reason views=${saved.size}")
    }
}
