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

internal object MomentsMenuTargetResolver {
    internal fun improveSnsInfo(click: Any): Any? {
        val model = invokeNoArg(click, "c") ?: return null
        return invokeNoArg(model, "Z0")?.takeIf {
            it.javaClass.name == "com.tencent.mm.plugin.sns.storage.SnsInfo"
        }
    }

    internal fun bindTarget(
        activity: Activity,
        listener: Any,
        anchor: View,
        preferredSnsInfo: Any? = null,
        popupKind: MomentsMenu.HookKind = MomentsMenu.HookKind.LEGACY,
    ): MomentsMenu.BoundTarget? {
        val snsInfo = preferredSnsInfo
            ?: (if (popupKind == MomentsMenu.HookKind.DETAIL) MomentsDetailOverlay.detailSnsInfo(listener, activity) else null)
            ?: findSnsInfo(listener, anchor)
            ?: return null
        val timeline = invokeNoArg(snsInfo, "getTimeLine") ?: return null
        val snsId = invokeNoArg(snsInfo, "getSnsId")?.toString().orEmpty()
            .ifBlank { readString(timeline, "Id").orEmpty() }.takeIf(String::isNotBlank) ?: return null
        val authorId = invokeNoArg(snsInfo, "getUserName")?.toString().orEmpty()
            .ifBlank { readString(timeline, "UserName").orEmpty() }
        val name = readString(timeline, "publicPhotoAccountNickName").orEmpty()
        val body = readString(timeline, "ContentDesc").orEmpty().trim()
        val author = name.ifBlank { visibleAuthor(anchor, authorId, body) }.ifBlank { authorId.ifBlank { "朋友圈作者" } }
        val row = rowFor(anchor)
        val images = MediaImage.momentsImageViewsIn(row)
        val image = images.firstOrNull()
        val type = (invokeNoArg(snsInfo, "getTypeFlag") as? Number)?.toInt()
        // The host type flag is only a hint. Count/render only photo views found inside this post row.
        val hasPhoto = images.isNotEmpty()
        val time = ((invokeNoArg(snsInfo, "getCreateTime") as? Number)?.toLong() ?: 0L) * 1000L
        val comments = visibleComments(row, author, body)
        MoodLog.i("MOMENTS_COMMENTS snsId=$snsId count=${comments.size} items=${comments.joinToString(" | ") { it.take(48) }}")
        MoodLog.i("MOMENTS_IMAGE_DETECT snsId=$snsId hasPhoto=$hasPhoto candidates=${images.size} " +
            "classes=${images.joinToString(",") { view ->
                val resource = if (view.id == View.NO_ID) "" else runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
                "${view.javaClass.simpleName}[${view.width}x${view.height},id=$resource,desc=${view.contentDescription?.toString()?.take(32).orEmpty()},drawable=${MediaImage.drawableOf(view)?.javaClass?.simpleName}]"
            }}")
        if (type == 2 && images.isEmpty()) MoodLog.w("MOMENTS_IMAGE_DETECT_EMPTY snsId=$snsId typeFlag=2 reason=no_post_media_view")
        val post = MomentsContext(snsId, author, body, comments, time, hasPhoto, authorId,
            images.size)
        if (authorId.isBlank()) MoodLog.w("MOMENTS_PROFILE_BOUND snsId=$snsId author=empty talker=${post.talker} hasProfile=false hasVoiceStyle=false")
        return MomentsMenu.BoundTarget(activity, anchor, row, image, images, post,
            popupAnchor = MomentsMenuPopup.capturePopupAnchor(anchor, activity, popupKind))
    }

    private fun findSnsInfo(listener: Any, anchor: View): Any? {
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        fun visit(value: Any?, depth: Int): Any? {
            if (value == null || depth > 5 || !visited.add(value)) return null
            val name = value.javaClass.name
            if (name == "com.tencent.mm.plugin.sns.storage.SnsInfo") return value
            if (value is View) {
                visit(runCatching { value.tag }.getOrNull(), depth + 1)?.let { return it }
                visit(runCatching { value.getTag(0x7f0a6c41) }.getOrNull(), depth + 1)?.let { return it }
            }
            if (name.startsWith("com.tencent.mm.plugin.sns.ui.item.") ||
                name == "com.tencent.mm.plugin.sns.storage.AdSnsInfo" || name.endsWith("BaseViewHolder")) {
                for (field in fields(value.javaClass)) {
                    val type = field.type.name
                    if (type == "com.tencent.mm.plugin.sns.storage.SnsInfo" ||
                        type == "com.tencent.mm.plugin.sns.storage.AdSnsInfo" ||
                        type.endsWith("BaseViewHolder") || type.startsWith("com.tencent.mm.plugin.sns.ui.item.")) {
                        visit(runCatching { field.get(value) }.getOrNull(), depth + 1)?.let { return it }
                    }
                    if (View::class.java.isAssignableFrom(field.type))
                        visit(runCatching { field.get(value) }.getOrNull(), depth + 1)?.let { return it }
                }
            }
            return null
        }
        visit(listener, 0)?.let { return it }
        return generateSequence(anchor) { it.parent as? View }.mapNotNull { current ->
            visit(runCatching { current.tag }.getOrNull(), 0)
        }.firstOrNull()
    }

    private fun rowFor(anchor: View): View {
        var result = anchor
        var current: View = anchor
        while (true) {
            val parent = current.parent as? View ?: break
            if (parent is android.widget.ListView || parent.javaClass.name.endsWith("RecyclerView")) break
            result = parent
            current = parent
        }
        return result
    }

    private fun visibleAuthor(anchor: View, username: String, body: String): String = textViews(rowFor(anchor))
        .firstOrNull { it != username && it != body && it.length in 1..60 && !it.contains(':') &&
            !it.matches(Regex(".*(分钟前|小时前|昨天|刚刚|\u5206\u949f).*")) }.orEmpty()

    private data class StructuredComments(val foundContainer: Boolean, val comments: List<String>)

    private fun visibleComments(row: View, author: String, body: String): List<String> {
        // rowFor() stops immediately below a ListView/RecyclerView. On SnsCommentDetailUI this
        // makes row the post header item; comments live in sibling c8b items under list id p7.
        val detail = (row.parent as? ListView)
            ?.takeIf { viewIdName(it) == "p7" }
            ?.let(::detailPageComments)
            ?: StructuredComments(foundContainer = false, comments = emptyList())
        // Timeline rows keep each ImproveCommentView below row, including views inflated from a stub.
        val timeline = improveTimelineComments(row)
        val structuredCandidates = if (detail.foundContainer || timeline.foundContainer) {
            detail.comments + timeline.comments
        } else {
            null
        }
        val fallbackCandidates = if (structuredCandidates == null) buildList {
            addAll(textViews(row))
            // Older host layouts may not expose either known comment container. Preserve the
            // compatibility scan only in that case, including visible detail-list siblings.
            (row.parent as? ListView)?.let { list ->
                for (index in 0 until list.childCount) {
                    val sibling = list.getChildAt(index)
                    if (sibling !== row && sibling.isShown) addAll(textViews(sibling))
                }
            }
        } else {
            emptyList()
        }
        return MomentsCommentExtraction.visibleCandidates(
            structuredCandidates, fallbackCandidates, author, body,
        )
    }

    private fun detailPageComments(list: ListView): StructuredComments {
        var foundContainer = false
        val comments = buildList {
            for (index in 0 until list.childCount) {
                val item = list.getChildAt(index)
                if (viewIdName(item) != "c8b") continue
                foundContainer = true
                if (!item.isShown) continue
                val nickname = textById(item, "p_").orEmpty()
                val commentBody = textById(item, "p2").orEmpty()
                MomentsCommentExtraction.detailComment(nickname, commentBody)?.let(::add)
            }
        }
        return StructuredComments(foundContainer, comments)
    }

    private fun improveTimelineComments(row: View): StructuredComments {
        var foundContainer = false
        val comments = buildList {
            visitCommentViews(row) { view ->
                if (!view.javaClass.name.endsWith("ImproveCommentView")) return@visitCommentViews
                foundContainer = true
                if (!view.isShown) return@visitCommentViews
                textById(view, "c6p")?.let { addAll(MomentsCommentExtraction.listCommentLines(it)) }
            }
        }
        return StructuredComments(foundContainer, comments)
    }

    private fun textById(root: View, entryName: String): String? {
        var result: String? = null
        visitCommentViews(root) { view ->
            if (result == null && view.isShown && viewIdName(view) == entryName && view is TextView) {
                result = view.text?.toString()?.trim()?.takeIf(String::isNotBlank)
            }
        }
        return result
    }

    private fun textViews(root: View): List<String> = buildList {
        visitCommentViews(root) { view ->
            if (size <= 1000 && view.isShown) {
                (view as? TextView)?.text?.toString()?.trim()?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }

    /** Walks even GONE views to detect an empty-but-present host container. */
    private fun visitCommentViews(root: View, visit: (View) -> Unit) {
        val visited = Collections.newSetFromMap(java.util.IdentityHashMap<View, Boolean>())
        var count = 0
        fun walk(view: View, depth: Int) {
            if (depth > 24 || ++count > 3000 || !visited.add(view) || isExcludedCommentSubtree(view)) return
            visit(view)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1)
            }
        }
        walk(root, 0)
    }

    private fun isExcludedCommentSubtree(view: View): Boolean {
        // Ignore module-owned overlays and all likes UI. Structured c6p extraction below also
        // excludes row nickname/body/time ids (kbq/cut/n93) by only accepting c6p.
        if (view.tag is MomentsInlineAnalysisCard || view is MomentsGlassBar ||
            view is FrostedAnalysisView || view.tag == MomentsDetailOverlay.DETAIL_OVERLAY_TAG) return true
        val id = viewIdName(view)
        return view.javaClass.name.endsWith("SnsLikesTextView") || id == "hbr" || id == "n9v"
    }

    private fun viewIdName(view: View): String = if (view.id == View.NO_ID) "" else
        runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")

    private fun invokeNoArg(receiver: Any, name: String): Any? = runCatching {
        receiver.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }?.invoke(receiver)
    }.getOrNull()

    internal fun readString(receiver: Any, name: String): String? = runCatching {
        generateSequence(receiver.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name == name }?.apply { isAccessible = true }?.get(receiver) as? String
    }.getOrNull()

    internal fun fields(type: Class<*>): List<Field> = generateSequence(type) { it.superclass }
        .takeWhile { it != Any::class.java }.flatMap { it.declaredFields.asSequence() }
        .filterNot { Modifier.isStatic(it.modifiers) }.onEach { runCatching { it.isAccessible = true } }.toList()

    internal fun activityOrNull(context: Context): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> activityOrNull(context.baseContext)
        else -> null
    }
}
