package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import java.util.Collections
import java.util.IdentityHashMap

/** ContextThemeWrapper chains occur in host menus and dialogs; reject malformed wrapper cycles. */
internal fun Context.activityOrNull(): Activity? {
    var current: Context = this
    val seen = Collections.newSetFromMap(IdentityHashMap<Context, Boolean>())
    while (seen.add(current)) {
        if (current is Activity) return current
        current = (current as? ContextWrapper)?.baseContext ?: return null
    }
    return null
}
