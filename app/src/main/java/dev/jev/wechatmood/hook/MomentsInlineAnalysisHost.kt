package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.ScaleAnimation
import android.graphics.Rect
import android.widget.*
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.analysis.AnalysisRouter
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.memory.HostMemory
import dev.jev.wechatmood.memory.HostVoiceStyle
import dev.jev.wechatmood.glass.LiquidGlass
import dev.jev.wechatmood.glass.LiquidGlassDrawable
import kotlinx.coroutines.*
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

internal object MomentsInlineAnalysisHost {
    internal fun findOrAttachInlineCard(activity: Activity, target: MomentsMenu.BoundTarget): MomentsInlineAnalysisCard? {
        val bodyView = if (target.post.text.isBlank()) null else bodyTextView(target.row, target.post.text)
        val timeView = timeTextView(target.row)
        val isDetailPage = activity.javaClass.name == "com.tencent.mm.plugin.sns.ui.SnsCommentDetailUI"
        val detailColumn = if (isDetailPage) detailContentColumn(target.row, bodyView, timeView, target.images) else null
        val contentColumn = detailColumn ?: contentColumn(target.row, bodyView, timeView, target.images)
        val placement = if (isDetailPage) null else timeView?.let { time ->
            verticalPlacement(target.row, contentColumn, time)
        }
        val fallback = placement == null
        val rowParent = target.row as? ViewGroup
        val parent: ViewGroup? = placement?.first ?: when {
            contentColumn is LinearLayout && contentColumn.orientation == LinearLayout.VERTICAL -> contentColumn
            rowParent is LinearLayout && rowParent.orientation == LinearLayout.HORIZONTAL ->
                contentColumn as? ViewGroup ?: rowParent
            else -> rowParent
        }
        if (parent == null) {
            MoodLog.w("MOMENTS_INLINE_ATTACH_FAILED snsId=${target.post.snsId} row=${target.row.javaClass.name}")
            return null
        }
        val index = placement?.second ?: parent.childCount
        if (isDetailPage) {
            MoodLog.i(
                "MOMENTS_INLINE_DETAIL_COLUMN snsId=${target.post.snsId} found=${detailColumn != null} " +
                    "column=${detailColumn?.javaClass?.name ?: contentColumn.javaClass.name} " +
                    "parent=${parent.javaClass.name} index=$index insertion=${if (detailColumn != null) "append" else "fallback"} " +
                    "bodyFound=${bodyView != null} imageCount=${target.images.size}",
            )
        }
        findInlineCards(target.row).firstOrNull { it.postId == target.post.snsId }?.let { existing ->
            if (existing.isCurrent()) {
                existing.alignToContent(parent, contentColumn)
                MoodLog.i("MOMENTS_INLINE_REUSED snsId=${target.post.snsId}")
                return existing
            }
            existing.remove("recycled")
        }
        val state = MomentsInlineAnalysisCard(activity, target, bodyView)
        val params = inlineLayoutParams(parent, fallback, activity)
        return runCatching {
            parent.addView(state.root, index.coerceIn(0, parent.childCount), params)
            state.alignToContent(parent, contentColumn)
            MoodLog.i(
                "MOMENTS_INLINE_ATTACHED snsId=${target.post.snsId} placement=${if (fallback) "itemBottom" else "belowTime"} " +
                    "timeFound=${timeView != null} bodyFound=${bodyView != null} contentColumn=${contentColumn.javaClass.name} " +
                    "parent=${parent.javaClass.name} index=$index ${state.inlineLayoutDiagnostic()}",
            )
            state
        }.onFailure {
            MoodLog.e("MOMENTS_INLINE_ATTACH_FAILED snsId=${target.post.snsId} parent=${parent.javaClass.name}", it)
            null
        }.getOrNull()
    }

    private fun detailContentColumn(row: View, body: TextView?, time: TextView?, images: List<View>): LinearLayout? {
        val reference = body ?: images.firstOrNull() ?: time ?: return null
        val contentViews = listOfNotNull(body) + images
        val candidates = mutableListOf<LinearLayout>()
        var current = reference.parent as? View
        var reachedRow = false
        while (current != null) {
            if (current === row) {
                reachedRow = true
                break
            }
            val group = current as? LinearLayout
            if (group != null && group.orientation == LinearLayout.VERTICAL &&
                contentViews.any { isDescendant(group, it) }) {
                candidates += group
            }
            current = current.parent as? View
        }
        if (!reachedRow) return null
        return candidates.lastOrNull()
    }

    internal fun removeInlineAnalysisCard(target: MomentsMenu.BoundTarget) {
        findInlineCards(target.row).firstOrNull { it.postId == target.post.snsId }?.remove("closeAction")
            ?: MoodLog.i("MOMENTS_INLINE_REMOVE_EMPTY snsId=${target.post.snsId}")
    }

    private fun findInlineCards(row: View): List<MomentsInlineAnalysisCard> = buildList {
        fun visit(view: View, depth: Int) {
            if (depth > 24 || size > 1000) return
            (view.tag as? MomentsInlineAnalysisCard)?.let(::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(row, 0)
    }

    private fun bodyTextView(row: View, body: String): TextView? {
        val candidates = mutableListOf<TextView>()
        fun visit(view: View, depth: Int) {
            if (depth > 24 || candidates.size > 1000) return
            val text = (view as? TextView)?.text?.toString()?.trim().orEmpty()
            if (text == body || text.contains(body)) (view as? TextView)?.let(candidates::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(row, 0)
        return candidates.minByOrNull { it.text?.toString()?.trim()?.length ?: Int.MAX_VALUE }
    }

    private fun timeTextView(row: View): TextView? {
        val candidates = mutableListOf<TextView>()
        val timePattern = Regex("""^(?:(?:\d{4}[-/.年]\d{1,2}[-/.月]\d{1,2}日?)(?:[ T]\d{1,2}:\d{2})?|(?:今天|昨天|前天)?\s*\d{1,2}:\d{2}|刚刚|\d+\s*(?:秒|分钟|小时|天)前|星期[一二三四五六日天])(?:\s*[·|丨].*)?$""")
        fun visit(view: View, depth: Int) {
            if (depth > 24 || candidates.size > 1000 || !view.isShown) return
            val text = (view as? TextView)?.text?.toString()?.trim().orEmpty()
            val description = view.contentDescription?.toString()?.trim().orEmpty()
            if ((text.isNotBlank() && timePattern.matches(text)) ||
                (description.isNotBlank() && timePattern.matches(description))) (view as? TextView)?.let(candidates::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(row, 0)
        return candidates.maxByOrNull { view ->
            val text = view.text?.toString().orEmpty()
            if (text.matches(Regex(".*\\d{4}.*"))) 3 else if (text.contains(':')) 2 else 1
        }
    }

    private fun contentColumn(row: View, body: TextView?, time: TextView?, images: List<View>): View {
        val references = listOfNotNull(body, time, images.firstOrNull()).distinct()
        val reference = references.firstOrNull() ?: row
        val ancestors = mutableListOf<ViewGroup>()
        var parent = reference.parent as? ViewGroup
        while (parent != null) {
            ancestors += parent
            if (parent === row) break
            parent = parent.parent as? ViewGroup
        }
        fun contains(group: ViewGroup, child: View): Boolean {
            var current: View? = child
            while (current != null) {
                if (current === group) return true
                current = current.parent as? View
            }
            return false
        }
        return ancestors.asSequence().filter { it !== row }
            .firstOrNull { group ->
                group is LinearLayout && group.orientation == LinearLayout.VERTICAL &&
                    references.all { contains(group, it) }
            }
            ?: ancestors.asSequence().filter { it !== row }
                .firstOrNull { group -> references.size > 1 && references.all { contains(group, it) } }
            ?: ancestors.firstOrNull { it !== row && it is LinearLayout && it.orientation == LinearLayout.VERTICAL }
            ?: (row as? ViewGroup)
            ?: (ancestors.firstOrNull() ?: reference)
    }

    private fun verticalPlacement(row: View, column: View, time: TextView): Pair<ViewGroup, Int>? {
        val parent = column as? LinearLayout ?: return null
        if (parent.orientation != LinearLayout.VERTICAL || !isDescendant(parent, time)) return null
        var branch: View = time
        while (branch.parent !== parent) branch = branch.parent as? View ?: return null
        val index = parent.indexOfChild(branch)
        return if (index >= 0) parent to (index + 1) else null
    }

    internal fun isDescendant(parent: ViewGroup, view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === parent) return true
            current = current.parent as? View
        }
        return false
    }

    private fun inlineLayoutParams(parent: ViewGroup, fallback: Boolean, activity: Activity): ViewGroup.LayoutParams {
        val density = activity.resources.displayMetrics.density
        val top = (8 * density).toInt()
        val bottom = (2 * density).toInt()
        return when (parent) {
            is LinearLayout -> LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, top, 0, bottom)
                weight = 0f
            }
            is FrameLayout -> FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = if (fallback) Gravity.BOTTOM else Gravity.TOP
                setMargins(0, top, 0, bottom)
            }
            else -> ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, top, 0, bottom)
            }
        }
    }


}
