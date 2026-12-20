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
        val type = (invokeNoArg(snsInfo, "getTypeFlag") as? Number)?.toInt()
        val hasVideo = containsVideo(row)
        val images = if (hasVideo) emptyList() else MediaImage.momentsImageViewsIn(row)
        val image = images.firstOrNull()
        val time = ((invokeNoArg(snsInfo, "getCreateTime") as? Number)?.toLong() ?: 0L) * 1000L
        val comments = visibleComments(row, author, body)
        MoodLog.i("MOMENTS_COMMENTS snsId=$snsId count=${comments.size} items=${comments.joinToString(" | ") { it.take(48) }}")
        val commentContent = runCatching { commentContent(row, author, body, images.size) }
            .getOrElse { CommentContent(comments, emptyList(), comments.mapIndexed { index, text ->
                MomentsCommentEntry("comment-$index-text", MomentsCommentKind.TEXT, text, commentIndex = index)
            }) }
        val commentImageCount = commentContent.images.size
        MoodLog.i("MOMENTS_COMMENT_IMAGES snsId=$snsId count=$commentImageCount items=" +
            commentContent.images.joinToString(",") { view ->
                "${view.javaClass.simpleName}[${viewIdName(view)},${view.width}x${view.height}]"
            })
        logImageScan(snsId, row, images, hasVideo)
        val hasPhoto = images.isNotEmpty() && !hasVideo
        if (!hasPhoto && !hasVideo) MoodLog.w("MOMENTS_IMAGE_DETECT_EMPTY snsId=$snsId row=${row.javaClass.name} " +
            "childCount=${(row as? ViewGroup)?.childCount ?: 0} typeFlag=$type reason=no_post_media_view")
        MoodLog.i("MOMENTS_IMAGE_DETECT snsId=$snsId hasPhoto=$hasPhoto candidates=${images.size} " +
            "classes=${images.joinToString(",") { view -> "${view.javaClass.simpleName}[${view.width}x${view.height},id=${viewIdName(view)}]" }}" +
            if (hasVideo) " reason=video" else "")
        val post = MomentsContext(snsId, author, body, comments, time, hasPhoto, authorId,
            images.size, commentImageCount, commentContent.entries)
        if (authorId.isBlank()) MoodLog.w("MOMENTS_PROFILE_BOUND snsId=$snsId author=empty talker=${post.talker} hasProfile=false hasVoiceStyle=false")
        return MomentsMenu.BoundTarget(activity, anchor, row, image, images, commentContent.images, post,
            popupAnchor = MomentsMenuPopup.capturePopupAnchor(anchor, activity, popupKind))
    }

    private fun containsVideo(row: View): Boolean {
        var found = false
        visitCommentViews(row) { view ->
            if (view.javaClass.name.contains("ImproveVideoFrameLayout") ||
                view.javaClass.name.contains("SnsTimelineVideoView")) found = true
        }
        return found
    }

    private fun logImageScan(snsId: String, row: View, accepted: List<View>, hasVideo: Boolean) {
        val density = row.resources.displayMetrics.density.coerceAtLeast(1f)
        val candidates = mutableListOf<String>()
        visitCommentViews(row) { view ->
            runCatching {
                val className = view.javaClass.name
                val isCandidate = view is ImageView || className.contains("Image") || className.contains("Photo") ||
                    className.contains("MaskImage") || className.contains("LivePhoto") ||
                    className.contains("SnsTimelineVideoView") || className.contains("ImproveVideoFrameLayout")
                if (isCandidate) {
                    val id = viewIdName(view)
                    val description = view.contentDescription?.toString().orEmpty()
                    val reason = when {
                        className.contains("ImproveVideoFrameLayout") || className.contains("SnsTimelineVideoView") -> "video_view"
                        !view.isShown -> "not_shown"
                        view.alpha <= 0f -> "transparent"
                        accepted.any { it === view } -> "accepted"
                        MomentsImageCandidatePolicy.acceptsLivePhotoWrapper(className, id, description,
                            view.width / density, view.height / density) -> "wrapper_bounds"
                        else -> MomentsImageCandidatePolicy.rejectionReason(className, id, description,
                            view.width / density, view.height / density) ?: "overlap_deduplicated"
                    }
                    val visibility = when (view.visibility) {
                        View.VISIBLE -> "VISIBLE"
                        View.INVISIBLE -> "INVISIBLE"
                        else -> "GONE"
                    }
                    candidates += "${view.javaClass.simpleName}[${view.width}x${view.height},id=$id,vis=$visibility," +
                        "shown=${view.isShown},alpha=${view.alpha},desc=${description.take(24)},accepts=$reason]"
                }
            }
        }
        MoodLog.i("MOMENTS_IMAGE_SCAN snsId=$snsId row=${row.javaClass.name} " +
            "childCount=${(row as? ViewGroup)?.childCount ?: 0} hasVideo=$hasVideo items=${candidates.joinToString(";")}")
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

    private data class CommentSource(val comments: List<String>, val images: List<View>, val label: String)
    private data class StructuredComments(
        val foundContainer: Boolean,
        val comments: List<String>,
        val sources: List<CommentSource> = emptyList(),
    )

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
        val comments = mutableListOf<String>()
        val sources = mutableListOf<CommentSource>()
        for (index in 0 until list.childCount) {
            val item = list.getChildAt(index)
            if (viewIdName(item) != "c8b") continue
            foundContainer = true
            if (!item.isShown) continue
            runCatching {
                val nickname = textById(item, "p_").orEmpty()
                val commentBody = textById(item, "p2").orEmpty()
                val comment = MomentsCommentExtraction.detailComment(nickname, commentBody)
                val images = commentImageViews(item)
                if (comment != null) {
                    comments += comment
                    if (images.isNotEmpty()) sources += CommentSource(listOf(comment), images, "详情评论")
                } else if (images.isNotEmpty()) {
                    sources += CommentSource(emptyList(), images, "详情评论")
                }
            }
        }
        return StructuredComments(foundContainer, comments, sources)
    }

    private fun improveTimelineComments(row: View): StructuredComments {
        var foundContainer = false
        val comments = mutableListOf<String>()
        val sources = mutableListOf<CommentSource>()
        visitCommentViews(row) { view ->
            if (!view.javaClass.name.endsWith("ImproveCommentView")) return@visitCommentViews
            foundContainer = true
            if (!view.isShown) return@visitCommentViews
            runCatching {
                val lines = MomentsCommentExtraction.listCommentLines(textById(view, "c6p").orEmpty())
                val images = commentImageViews(view)
                comments += lines
                if (lines.isNotEmpty() || images.isNotEmpty()) sources += CommentSource(lines, images, "列表评论")
            }
        }
        return StructuredComments(foundContainer, comments, sources)
    }

    private fun commentImageViews(root: View): List<View> = runCatching {
        val density = root.resources.displayMetrics.density.coerceAtLeast(1f)
        val found = mutableListOf<View>()
        visitCommentViews(root) { view ->
            runCatching {
                val className = view.javaClass.name
                val imageLike = view is ImageView || className.contains("ImageView") || className.contains("ImageButton") ||
                    className.contains("PhotoView") || className.contains("MaskImage") || className.contains("QImage")
                if (!imageLike) return@runCatching
                val id = viewIdName(view)
                val description = view.contentDescription?.toString().orEmpty()
                if (MomentsCommentImagePolicy.accepts(className, id, description, view.width / density,
                        view.height / density, view.isShown, view.alpha)) found += view
            }
        }
        found.distinctBy { System.identityHashCode(it) }
    }.getOrDefault(emptyList())

    private data class CommentContent(
        val comments: List<String>,
        val images: List<View>,
        val entries: List<MomentsCommentEntry>,
    )

    private fun commentContent(row: View, author: String, body: String, postImageCount: Int): CommentContent {
        val detail = (row.parent as? ListView)?.takeIf { viewIdName(it) == "p7" }?.let(::detailPageComments)
            ?: StructuredComments(false, emptyList())
        val timeline = improveTimelineComments(row)
        val comments = visibleComments(row, author, body)
        val imageByComment = mutableMapOf<Int, MutableList<Pair<View, String>>>()
        val imageOnly = mutableListOf<Pair<View, String>>()
        (detail.sources + timeline.sources).forEach { source ->
            val valid = source.comments.map(String::trim)
                .filter { MomentsCommentFilter.isVisibleComment(it, author, body) }
            val targetIndex = valid.lastOrNull()?.let(comments::indexOf)?.takeIf { it >= 0 }
            if (targetIndex != null) source.images.forEach { image ->
                imageByComment.getOrPut(targetIndex, ::mutableListOf) += image to source.label
            } else source.images.forEach { image -> imageOnly += image to source.label }
        }
        val entries = mutableListOf<MomentsCommentEntry>()
        val images = mutableListOf<View>()
        comments.forEachIndexed { commentIndex, comment ->
            entries += MomentsCommentEntry("comment-$commentIndex-text", MomentsCommentKind.TEXT,
                comment, commentIndex = commentIndex)
            imageByComment[commentIndex].orEmpty().forEach { (image, label) ->
                val imageIndex = postImageCount + images.size
                images += image
                entries += MomentsCommentEntry("comment-$commentIndex-image-${images.size}", MomentsCommentKind.IMAGE,
                    "评论图片 ${images.size}", label, commentIndex, imageIndex)
            }
        }
        imageOnly.forEach { (image, label) ->
            val imageIndex = postImageCount + images.size
            images += image
            entries += MomentsCommentEntry("comment-image-only-${images.size}", MomentsCommentKind.IMAGE,
                "评论图片 ${images.size}", label, imageIndex = imageIndex)
        }
        return CommentContent(comments, images.take(MAX_MOMENTS_IMAGES), entries.filter { entry ->
            entry.kind == MomentsCommentKind.TEXT || entry.imageIndex != null &&
                entry.imageIndex < postImageCount + MAX_MOMENTS_IMAGES
        })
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
        val className = view.javaClass.name.lowercase()
        val label = "$className $id ${view.contentDescription?.toString().orEmpty()}".lowercase()
        return view.javaClass.name.endsWith("SnsLikesTextView") || id == "hbr" || id == "n9v" ||
            listOf("snsavatarimageview", "headimg", "head_img", "portrait", "avatar", "like_icon",
                "comment_icon", "comment_button", "location_icon", "menu_icon", "more_icon", "reply_icon",
                "arrow_small", "red_dot", "reddot", "头像", "头像", "点赞", "回复", "小箭头", "红点")
                .any(label::contains)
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
