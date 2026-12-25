package dev.jev.wechatmood.hook

import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import java.lang.ref.WeakReference

/** Platform Views only: WeChat has no module AppCompat/Material theme or resource table. */
internal object CardActionMenu {
    private var active: WeakReference<Session>? = null

    fun show(anchor: View, items: List<CardMenuItem>, onSelect: (CardMenuItem) -> Unit): Boolean {
        var session: Session? = null
        return runCatching {
            if (!anchor.isAttachedToWindow || anchor.windowToken == null) return false
            active?.get()?.dismissImmediately()
            session = Session(anchor, items, onSelect)
            active = WeakReference(session)
            session.show()
            true
        }.onFailure {
            session?.dismissImmediately()
            MoodLog.e("CARD_MENU_FAILED 无法打开分析卡菜单", it)
        }.getOrDefault(false)
    }

    private class Session(private val anchor: View, items: List<CardMenuItem>,
        private val onSelect: (CardMenuItem) -> Unit) {
        private val theme = ReplyTheme(anchor.context)
        private val activity = anchor.context.activityOrNull()
        private val density = anchor.resources.displayMetrics.density
        private val drawable = ReplyPanelBackdropDrawable(theme.dialogSurface, density, cornerRadiusDp = 20).apply {
            setStyle(ModulePrefs.panelStyle.normalized, density)
        }
        private val root = FrameLayout(anchor.context)
        private val panel = FrameLayout(anchor.context)
        private val popup = PopupWindow(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, true)
        private var capture: ReplyPanelBackdropCapture? = null
        private var closing = false
        private var disposed = false
        private var positioned = false
        private val anchorDetach = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = dismissImmediately()
        }
        private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            guard { position() }
        }

        init {
            root.apply {
                background = ColorDrawable(Color.TRANSPARENT)
                isFocusableInTouchMode = true
                setOnClickListener { dismiss() }
                setOnKeyListener { _, key, event ->
                    if (key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_ESCAPE) {
                        if (event.action == KeyEvent.ACTION_UP) dismiss()
                        true
                    } else false
                }
            }
            panel.apply {
                background = drawable
                clipToOutline = true
                elevation = theme.dp(10).toFloat()
                visibility = View.INVISIBLE
                // Consume padding and disabled-row taps instead of forwarding them to the outside target.
                setOnClickListener { }
            }
            val list = LinearLayout(anchor.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(theme.dp(6), theme.dp(6), theme.dp(6), theme.dp(6))
                addView(theme.label("分析卡操作", 11f, theme.muted, bold = true).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(theme.dp(14), 0, theme.dp(14), 0)
                    isAccessibilityHeading = true
                }, LinearLayout.LayoutParams(-1, theme.dp(30)))
            }
            items.forEach { item ->
                if (item.action.separatorBefore) {
                    list.addView(View(anchor.context).apply {
                        background = ColorDrawable(theme.withAlpha(theme.border, 0.55f))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(-1, theme.dp(1).coerceAtLeast(1)).apply {
                        leftMargin = theme.dp(16); rightMargin = theme.dp(16)
                        topMargin = theme.dp(4); bottomMargin = theme.dp(4)
                    })
                }
                list.addView(row(item), LinearLayout.LayoutParams(-1, theme.dp(48)))
            }
            panel.addView(ScrollView(anchor.context).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(list)
            }, FrameLayout.LayoutParams(-1, -2))
            root.addView(panel, FrameLayout.LayoutParams(theme.dp(272), -2, Gravity.TOP or Gravity.LEFT))
            popup.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                isOutsideTouchable = true
                isTouchable = true
                inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
                softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                animationStyle = 0
                setIsLaidOutInScreen(true)
                setOnDismissListener { cleanup() }
            }
        }

        private fun row(item: CardMenuItem): TextView {
            val color = when {
                !item.enabled -> theme.muted
                item.action.destructive -> theme.error
                item.action == CardMenuAction.WEB || item.action == CardMenuAction.EXPORT_IMAGE || item.action == CardMenuAction.REANALYZE -> theme.accent
                else -> theme.ink
            }
            return theme.label(item.label, 15f, color).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(theme.dp(14), 0, theme.dp(12), 0)
                val icon = ActionIcon(item.action, color, theme.dp(20)).apply { setBounds(0, 0, intrinsicWidth, intrinsicHeight) }
                setCompoundDrawablesRelative(icon, null, null, null)
                compoundDrawablePadding = theme.dp(14)
                background = RippleDrawable(ColorStateList.valueOf(theme.withAlpha(color, 0.12f)),
                    null, theme.shape(Color.WHITE, 12))
                isEnabled = item.enabled
                alpha = if (item.enabled) 1f else 0.4f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                contentDescription = item.label + if (item.enabled) "" else "，当前不可用"
                if (item.enabled) setOnClickListener { dismiss { onSelect(item) } }
                isClickable = item.enabled
                isFocusable = item.enabled
            }
        }

        fun show() {
            root.addOnLayoutChangeListener(layout)
            anchor.addOnAttachStateChangeListener(anchorDetach)
            popup.showAtLocation(anchor, Gravity.TOP or Gravity.START, 0, 0)
            root.requestFocus()
            root.post { guard { position() } }
        }

        private fun position() {
            if (disposed || closing || !popup.isShowing || root.width <= 0 || root.height <= 0) return
            if (!anchor.isAttachedToWindow) { dismissImmediately(); return }
            val origin = IntArray(2).also(root::getLocationOnScreen)
            val anchorOrigin = IntArray(2).also(anchor::getLocationOnScreen)
            val frame = Rect().also { (activity?.window?.decorView ?: anchor).getWindowVisibleDisplayFrame(it) }
            if (frame.isEmpty) frame.set(origin[0], origin[1], origin[0] + root.width, origin[1] + root.height)
            val left = maxOf(0, frame.left - origin[0]) + theme.dp(12)
            val top = maxOf(0, frame.top - origin[1]) + theme.dp(24)
            val right = minOf(root.width, frame.right - origin[0]) - theme.dp(12)
            val bottom = minOf(root.height, frame.bottom - origin[1]) - theme.dp(24)
            val safe = CardMenuPlacement.Bounds(left, top, maxOf(left + 1, right), maxOf(top + 1, bottom))
            val width = minOf(theme.dp(272), theme.dp(300), safe.width).coerceAtLeast(1)
            panel.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(safe.height, View.MeasureSpec.AT_MOST))
            val target = CardMenuPlacement.Bounds(anchorOrigin[0] - origin[0], anchorOrigin[1] - origin[1],
                anchorOrigin[0] - origin[0] + anchor.width, anchorOrigin[1] - origin[1] + anchor.height)
            val place = CardMenuPlacement.place(target, safe, panel.measuredWidth, panel.measuredHeight, theme.dp(8))
            val params = panel.layoutParams as FrameLayout.LayoutParams
            if (params.width != place.width || params.height != place.height || params.leftMargin != place.left || params.topMargin != place.top) {
                params.width = place.width; params.height = place.height
                params.leftMargin = place.left; params.topMargin = place.top
                panel.layoutParams = params
            }
            if (positioned) return
            positioned = true
            panel.pivotX = place.width / 2f
            panel.pivotY = if (place.above) place.height.toFloat() else 0f
            panel.visibility = View.VISIBLE
            if (ValueAnimator.areAnimatorsEnabled()) {
                panel.alpha = 0f; panel.scaleX = 0.96f; panel.scaleY = 0.96f
                panel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120L)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
            val hostActivity = activity
            if (hostActivity != null && !hostActivity.isFinishing && !hostActivity.isDestroyed) {
                runCatching {
                    capture = ReplyPanelBackdropCapture(hostActivity.window.decorView, panel, drawable) { panel.invalidate() }
                    capture?.setStyle(ModulePrefs.panelStyle.normalized, density)
                }.onFailure { MoodLog.e("CARD_MENU_FAILED 磨砂捕获失败，使用半透明底色", it) }
            }
        }

        private fun dismiss(after: (() -> Unit)? = null) {
            if (closing || disposed) return
            closing = true
            panel.animate().withEndAction(null).cancel()
            val finish = Runnable {
                // Dismiss before invoking callbacks: closing a card may immediately remove its anchor.
                dismissImmediately()
                runCatching { after?.invoke() }.onFailure { MoodLog.e("CARD_MENU_FAILED 分析卡菜单操作失败", it) }
            }
            if (positioned && panel.isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()) {
                panel.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(100L)
                    .withEndAction(finish).start()
            } else finish.run()
        }

        fun dismissImmediately() {
            runCatching { popup.dismiss() }.onFailure { MoodLog.e("CARD_MENU_FAILED 关闭菜单失败", it) }
            cleanup()
        }

        private fun guard(action: () -> Unit) {
            runCatching { if (!disposed) action() }.onFailure {
                MoodLog.e("CARD_MENU_FAILED 菜单布局失败", it)
                dismissImmediately()
            }
        }

        private fun cleanup() {
            if (disposed) return
            disposed = true
            panel.animate().withEndAction(null).cancel()
            root.removeOnLayoutChangeListener(layout)
            anchor.removeOnAttachStateChangeListener(anchorDetach)
            val previous = capture
            capture = null
            if (previous != null) previous.close() else drawable.release()
            if (active?.get() === this) active = null
        }
    }

    /** Independent 24-unit outline glyphs; no host or module resource IDs. */
    private class ActionIcon(private val action: CardMenuAction, color: Int, private val size: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE; strokeWidth = 1.7f
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        override fun draw(canvas: Canvas) {
            val saved = canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
            val path = Path()
            when (action) {
                CardMenuAction.COPY -> {
                    canvas.drawRoundRect(8f, 7f, 20f, 21f, 2f, 2f, paint)
                    path.moveTo(15f, 4f); path.lineTo(15f, 3f); path.lineTo(4f, 3f)
                    path.lineTo(4f, 16f); path.lineTo(5f, 16f)
                }
                CardMenuAction.SHARE -> {
                    canvas.drawLine(7f, 11f, 17f, 6f, paint); canvas.drawLine(7f, 13f, 17f, 18f, paint)
                    canvas.drawCircle(5f, 12f, 2.5f, paint); canvas.drawCircle(19f, 5f, 2.5f, paint)
                    canvas.drawCircle(19f, 19f, 2.5f, paint)
                }
                CardMenuAction.HISTORY -> {
                    canvas.drawArc(4f, 4f, 21f, 21f, -70f, 295f, false, paint)
                    path.moveTo(3f, 4f); path.lineTo(3f, 9f); path.lineTo(8f, 9f)
                    path.moveTo(12f, 8f); path.lineTo(12f, 13f); path.lineTo(16f, 15f)
                }
                CardMenuAction.WEB -> {
                    canvas.drawRoundRect(3f, 4f, 21f, 20f, 2f, 2f, paint)
                    path.moveTo(3f, 9f); path.lineTo(21f, 9f)
                    path.moveTo(10f, 12f); path.lineTo(7f, 15f); path.lineTo(10f, 18f)
                    path.moveTo(14f, 12f); path.lineTo(17f, 15f); path.lineTo(14f, 18f)
                    canvas.drawCircle(6f, 6.5f, 0.4f, paint)
                }
                CardMenuAction.EXPORT_IMAGE -> {
                    canvas.drawRoundRect(3f, 3f, 21f, 21f, 2f, 2f, paint)
                    canvas.drawCircle(8f, 8f, 1.5f, paint)
                    path.moveTo(4f, 17f); path.lineTo(9f, 12f); path.lineTo(12f, 15f)
                    path.moveTo(17f, 9f); path.lineTo(17f, 18f)
                    path.moveTo(14f, 15f); path.lineTo(17f, 18f); path.lineTo(20f, 15f)
                }
                CardMenuAction.REANALYZE -> {
                    canvas.drawArc(4f, 4f, 20f, 20f, 35f, 285f, false, paint)
                    path.moveTo(20f, 4f); path.lineTo(20f, 9f); path.lineTo(15f, 9f)
                }
                CardMenuAction.CLEAR_POST, CardMenuAction.CLEAR_ALL -> {
                    path.moveTo(4f, 6f); path.lineTo(20f, 6f)
                    path.moveTo(8f, 6f); path.lineTo(8f, 3f); path.lineTo(16f, 3f); path.lineTo(16f, 6f)
                    path.moveTo(6f, 6f); path.lineTo(7f, 21f); path.lineTo(17f, 21f); path.lineTo(18f, 6f)
                    if (action == CardMenuAction.CLEAR_POST) {
                        path.moveTo(10f, 10f); path.lineTo(10f, 17f); path.moveTo(14f, 10f); path.lineTo(14f, 17f)
                    } else {
                        path.moveTo(10f, 11f); path.lineTo(14f, 16f); path.moveTo(14f, 11f); path.lineTo(10f, 16f)
                        path.moveTo(21f, 9f); path.lineTo(20f, 20f)
                    }
                }
                CardMenuAction.CLOSE -> {
                    path.moveTo(6f, 6f); path.lineTo(18f, 18f)
                    path.moveTo(18f, 6f); path.lineTo(6f, 18f)
                }
            }
            canvas.drawPath(path, paint)
            canvas.restoreToCount(saved)
        }
        override fun getIntrinsicWidth() = size
        override fun getIntrinsicHeight() = size
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Suppress("DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
