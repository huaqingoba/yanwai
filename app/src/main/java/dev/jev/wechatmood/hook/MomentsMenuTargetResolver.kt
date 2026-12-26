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
import android.text.Spanned
import android.text.style.DynamicDrawableSpan
import android.text.style.ImageSpan
import android.widget.*
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.analysis.AnalysisRouter
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.memory.HostMemory
import dev.jev.wechatmood.memory.HostVoiceStyle
import kotlinx.coroutines.*
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

internal object MomentsMenuTargetResolver {
    private val diagnosedCommentTrees = linkedSetOf<String>()
    private var commentTreeLogDay = ""
    private var commentTreeLogsToday = 0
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
        val typeFlag = (invokeNoArg(snsInfo, "getTypeFlag") as? Number)?.toInt()
            ?: (invokeNoArg(snsInfo, "getType") as? Number)?.toInt()
        val hasVideo = containsVideo(row)
        val imageViews = MediaImage.momentsImageViewsIn(row)
        val images = imageViews.map(MediaImage.MomentsImageRef::ViewRef)
        val image = imageViews.firstOrNull()
        val time = ((invokeNoArg(snsInfo, "getCreateTime") as? Number)?.toLong() ?: 0L) * 1000L
        val spanDiagnostics = mutableListOf<String>()
        val commentContent = runCatching { commentContent(row, author, body, imageViews, snsId, spanDiagnostics) }
            .getOrElse {
                val fallbackComments = visibleComments(row, author, body)
                CommentContent(fallbackComments, emptyList(), fallbackComments.mapIndexed { index, text ->
                MomentsCommentEntry("comment-$index-text", MomentsCommentKind.TEXT, text, commentIndex = index)
                })
            }
        if (spanDiagnostics.isNotEmpty())
            MoodLog.i("MOMENTS_COMMENT_SPANS snsId=$snsId ${spanDiagnostics.joinToString(" | ")}")
        val comments = commentContent.comments
        MoodLog.i("MOMENTS_COMMENTS snsId=$snsId count=${comments.size} items=${comments.joinToString(" | ") { it.take(48) }}")
        logCommentTree(snsId, row, (row.parent as? ListView)?.takeIf { viewIdName(it) == "p7" }, imageViews)
        val commentImageCount = commentContent.images.size
        MoodLog.i("MOMENTS_COMMENT_IMAGES snsId=$snsId count=$commentImageCount items=" +
            commentContent.images.joinToString(",") { ref ->
                val view = ref.view
                if (view != null) "${view.javaClass.simpleName}[${viewIdName(view)},${view.width}x${view.height}]"
                else (ref as MediaImage.MomentsImageRef.DrawableRef).drawable.let {
                    "${it.javaClass.simpleName}[${it.intrinsicWidth}x${it.intrinsicHeight}]"
                }
            })
        logImageScan(snsId, row, imageViews, hasVideo)
        val hasPhoto = images.isNotEmpty()
        if (!hasPhoto && !hasVideo) MoodLog.w("MOMENTS_IMAGE_DETECT_EMPTY snsId=$snsId row=${row.javaClass.name} " +
            "childCount=${(row as? ViewGroup)?.childCount ?: 0} typeFlag=$typeFlag reason=no_post_media_view")
        MoodLog.i("MOMENTS_IMAGE_DETECT snsId=$snsId hasPhoto=$hasPhoto candidates=${images.size} " +
            "classes=${imageViews.joinToString(",") { view -> "${view.javaClass.simpleName}[${view.width}x${view.height},id=${viewIdName(view)}]" }}" +
            " hasVideo=$hasVideo typeFlag=$typeFlag" + if (images.isEmpty() && hasVideo) " reason=video" else "")
        val post = MomentsContext(snsId, author, body, comments, time, hasPhoto, authorId,
            images.size, commentImageCount, commentContent.entries,
            interactions = MomentsInteractionEvidence.capture(snsInfo, timeline), hasVideo = hasVideo)
        if (authorId.isBlank()) MoodLog.w("MOMENTS_PROFILE_BOUND snsId=$snsId author=empty talker=${post.talker} hasProfile=false hasVoiceStyle=false")
        return MomentsMenu.BoundTarget(activity, anchor, row, image, images, commentContent.images, post,
            popupAnchor = MomentsMenuPopup.capturePopupAnchor(anchor, activity, popupKind))
    }

    private fun containsVideo(row: View): Boolean {
        var found = false
        visitCommentViews(row) { view ->
            if (view.javaClass.name.contains("ImproveVideoFrameLayout") ||
                view.javaClass.name.contains("SnsTimelineVideoView") ||
                view.javaClass.name.contains("ThumbPlayerVideoView")) found = true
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
                    val videoView = className.contains("ImproveVideoFrameLayout") || className.contains("SnsTimelineVideoView") ||
                        className.contains("ThumbPlayerVideoView")
                    val reason = when {
                        accepted.any { it === view } && MediaImage.isVideoCoverCandidate(view) -> "accept:video_cover"
                        !view.isShown -> "not_shown"
                        view.alpha <= 0f -> "transparent"
                        accepted.any { it === view } -> "accepted"
                        MomentsImageCandidatePolicy.acceptsLivePhotoWrapper(className, id, description,
                            view.width / density, view.height / density) -> "wrapper_bounds"
                        else -> MomentsImageCandidatePolicy.rejectionReason(className, id, description,
                            view.width / density, view.height / density, visible = view.isShown,
                            insideVideo = MediaImage.isInsideVideoLayout(view), gone = view.visibility == View.GONE,
                            alpha = view.alpha) ?: "overlap_deduplicated"
                    }
                    val visibility = when (view.visibility) {
                        View.VISIBLE -> "VISIBLE"
                        View.INVISIBLE -> "INVISIBLE"
                        else -> "GONE"
                    }
                    candidates += "${view.javaClass.simpleName}[${view.width}x${view.height},id=$id,vis=$visibility," +
                        "shown=${view.isShown},alpha=${view.alpha},desc=${description.take(24)}," +
                        if (videoView) "role=video_view]" else "accepts=$reason]"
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

    private data class CommentImageSource(
        val image: MediaImage.MomentsImageRef,
        val commentIndex: Int? = null,
        val owner: View? = null,
        val spanStart: Int? = null,
        val spanEnd: Int? = null,
        val useLastComment: Boolean = true,
    )
    private data class DrawableCommentSpan(
        val drawable: Drawable,
        val className: String,
        val position: MomentsCommentSpanPosition,
    )
    private data class CommentSource(val comments: List<String>, val images: List<CommentImageSource>, val label: String)
    private data class StructuredComments(
        val foundContainer: Boolean,
        val comments: List<String>,
        val sources: List<CommentSource> = emptyList(),
    )

    private fun visibleComments(
        row: View,
        author: String,
        body: String,
        knownDetail: StructuredComments? = null,
        knownTimeline: StructuredComments? = null,
    ): List<String> {
        // rowFor() stops immediately below a ListView/RecyclerView. On SnsCommentDetailUI this
        // makes row the post header item; comments live in sibling c8b items under list id p7.
        val detail = knownDetail ?: (row.parent as? ListView)
            ?.takeIf { viewIdName(it) == "p7" }
            ?.let { detailPageComments(it) }
            ?: StructuredComments(foundContainer = false, comments = emptyList())
        // Timeline rows keep each ImproveCommentView below row, including views inflated from a stub.
        val timeline = knownTimeline ?: improveTimelineComments(row)
        val structuredCandidates = if (detail.foundContainer || timeline.foundContainer) {
            detail.comments + timeline.comments
        } else {
            null
        }
        val fallbackCandidates = if (structuredCandidates == null) buildList {
            addAll(textViews(row, excludePostMetadata = true))
            // Older host layouts may not expose either known comment container. Preserve the
            // compatibility scan only in that case, including visible detail-list siblings.
            (row.parent as? ListView)?.let { list ->
                for (index in 0 until list.childCount) {
                    val sibling = list.getChildAt(index)
                    if (sibling !== row && sibling.isShown) addAll(textViews(sibling, excludePostMetadata = true))
                }
            }
        } else {
            emptyList()
        }
        return MomentsCommentExtraction.visibleCandidates(
            structuredCandidates, fallbackCandidates, author, body,
        )
    }

    private fun detailPageComments(list: ListView, postImages: List<View> = emptyList(), snsId: String? = null,
        spanDiagnostics: MutableList<String> = mutableListOf()): StructuredComments {
        var foundContainer = false
        val comments = mutableListOf<String>()
        val sources = mutableListOf<CommentSource>()
        val commentContainers = mutableListOf<View>()
        for (index in 0 until list.childCount) {
            val item = list.getChildAt(index)
            if (viewIdName(item) != "c8b") continue
            foundContainer = true
            commentContainers += item
            if (!item.isShown) continue
            runCatching {
                val nickname = textById(item, "p_").orEmpty()
                val bodyView = textViewById(item, "p2")
                val rawBody = bodyView?.text?.toString().orEmpty()
                val commentBody = textById(item, "p2") ?: rawBody.replace("\uFFFC", "").trim()
                val comment = MomentsCommentExtraction.detailComment(nickname, commentBody)
                val images = commentImageViews(item, postImages).map { view ->
                    CommentImageSource(MediaImage.MomentsImageRef.ViewRef(view), owner = view)
                } + bodyView?.let {
                    commentSpanImages(it, snsId, comments.size + 1, rawBody, spanDiagnostics)
                }.orEmpty()
                if (comment != null) {
                    comments += comment
                    if (images.isNotEmpty()) sources += CommentSource(listOf(comment), images, "详情评论")
                } else if (images.isNotEmpty()) {
                    sources += CommentSource(emptyList(), images, "详情评论")
                }
            }
        }
        val detachedImages = interactionAreaRoots(list).flatMap { commentImageViews(it, postImages) }
            .filter { image -> commentContainers.none { isDescendantOrSelf(it, image) } }
            .distinctBy { System.identityHashCode(it) }
        if (detachedImages.isNotEmpty()) sources += CommentSource(emptyList(), detachedImages.map { view ->
            CommentImageSource(MediaImage.MomentsImageRef.ViewRef(view), owner = view)
        }, "详情评论区")
        return StructuredComments(foundContainer, comments, sources)
    }

    private fun improveTimelineComments(row: View, postImages: List<View> = emptyList(), snsId: String? = null,
        spanDiagnostics: MutableList<String> = mutableListOf()): StructuredComments {
        var foundContainer = false
        val comments = mutableListOf<String>()
        val sources = mutableListOf<CommentSource>()
        val commentContainers = mutableListOf<View>()
        visitCommentViews(row) { view ->
            if (!view.javaClass.name.endsWith("ImproveCommentView")) return@visitCommentViews
            foundContainer = true
            commentContainers += view
            if (!view.isShown) return@visitCommentViews
            runCatching {
                val commentTextView = textViewById(view, "c6p")
                val rawText = commentTextView?.text?.toString().orEmpty()
                val lines = MomentsCommentExtraction.listCommentLines(textById(view, "c6p").orEmpty())
                val images = commentImageViews(view, postImages).map { image ->
                    CommentImageSource(MediaImage.MomentsImageRef.ViewRef(image), owner = image)
                } + commentTextView?.let {
                    commentSpanImages(it, snsId, comments.size + 1, rawText, spanDiagnostics)
                }.orEmpty()
                comments += lines
                if (lines.isNotEmpty() || images.isNotEmpty()) sources += CommentSource(lines, images, "列表评论")
            }
        }
        val detachedImages = interactionAreaRoots(row).flatMap { commentImageViews(it, postImages) }
            .filter { image -> commentContainers.none { isDescendantOrSelf(it, image) } }
            .distinctBy { System.identityHashCode(it) }
        if (detachedImages.isNotEmpty()) sources += CommentSource(emptyList(), detachedImages.map { image ->
            CommentImageSource(MediaImage.MomentsImageRef.ViewRef(image), owner = image)
        }, "列表评论区")
        return StructuredComments(foundContainer, comments, sources)
    }

    private fun interactionAreaRoots(root: View): List<View> {
        val candidates = mutableListOf<View>()
        visitCommentViews(root) { view ->
            val className = view.javaClass.name
            val id = viewIdName(view)
            if (className.contains("ImproveInteractionLayout") || id == "n94" || id == "r33") candidates += view
        }
        return candidates.distinctBy { System.identityHashCode(it) }.filter { candidate ->
            generateSequence(candidate.parent as? View) { it.parent as? View }
                .none { ancestor -> candidates.any { it === ancestor } }
        }
    }

    private fun isDescendantOrSelf(root: View, candidate: View): Boolean {
        var current: View? = candidate
        while (current != null) {
            if (current === root) return true
            current = current.parent as? View
        }
        return false
    }

    private fun commentSpanImages(
        textView: TextView,
        snsId: String?,
        commentNumber: Int,
        rawText: String,
        spanDiagnostics: MutableList<String>,
    ): List<CommentImageSource> {
        val spanned = textView.text as? Spanned ?: return emptyList()
        val spans = spanned.getSpans(0, spanned.length, Any::class.java).mapNotNull { span ->
            val start = spanned.getSpanStart(span)
            val end = spanned.getSpanEnd(span)
            val drawable = spanDrawable(span, start) ?: return@mapNotNull null
            if (!MomentsCommentSpanPolicy.hasValidDrawable(drawable.intrinsicWidth, drawable.intrinsicHeight))
                return@mapNotNull null
            DrawableCommentSpan(drawable, span.javaClass.name,
                MomentsCommentSpanPosition(MomentsCommentSpanPolicy.commentIndex(rawText, start, end), start, end))
        }
        if (snsId != null) {
            val descriptions = spans.joinToString(",") { span ->
                "${span.className}:${span.drawable.javaClass.name}:${span.drawable.intrinsicWidth}x${span.drawable.intrinsicHeight}"
            }
            spanDiagnostics += "comment=$commentNumber view=${viewIdName(textView).ifBlank { textView.javaClass.simpleName }} " +
                "spans=[$descriptions]"
        }
        return MomentsCommentSpanPolicy.orderedByPosition(spans) { it.position }
            .filterNot { MomentsCommentSpanPolicy.isEmojiSpanClass(it.className) }
            .map { span ->
                CommentImageSource(MediaImage.MomentsImageRef.DrawableRef(span.drawable),
                    commentIndex = span.position.commentIndex, owner = textView,
                    spanStart = span.position.start, spanEnd = span.position.end, useLastComment = false)
            }
    }

    private fun spanDrawable(span: Any, start: Int): Drawable? {
        val methods = runCatching { span.javaClass.methods.toList() }.getOrDefault(emptyList())
        val direct = when (span) {
            is ImageSpan -> span.drawable
            is DynamicDrawableSpan -> span.drawable
            else -> null
        } ?: methods.firstOrNull { it.name == "getDrawable" && it.parameterCount == 0 }
            ?.let { runCatching { it.invoke(span) as? Drawable }.getOrNull() }
        if (direct != null) return direct
        val indexed = methods.firstOrNull { method ->
            method.name == "getDrawable" && method.parameterTypes.singleOrNull()?.let {
                it == Int::class.javaPrimitiveType || it == Int::class.javaObjectType
            } == true
        }?.let { runCatching { it.invoke(span, start) as? Drawable }.getOrNull() }
        if (indexed != null) return indexed
        return fields(span.javaClass).firstOrNull { it.name.equals("drawable", ignoreCase = true) }
            ?.let { runCatching { it.get(span) as? Drawable }.getOrNull() }
    }

    private fun commentImageViews(root: View, postImages: List<View> = emptyList()): List<View> = runCatching {
        val density = root.resources.displayMetrics.density.coerceAtLeast(1f)
        val found = mutableListOf<View>()
        visitCommentViews(root) { view ->
            runCatching {
                val className = view.javaClass.name
                val imageLike = isImageLike(className, view)
                if (!imageLike) return@runCatching
                val id = viewIdName(view)
                val description = view.contentDescription?.toString().orEmpty()
                if (MomentsCommentImagePolicy.accepts(className, id, description, view.width / density,
                        view.height / density, view.isShown, view.alpha, isPostMedia(view, postImages))) found += view
            }
        }
        found.distinctBy { System.identityHashCode(it) }
    }.getOrDefault(emptyList())

    private fun isPostMedia(view: View, postImages: List<View>): Boolean =
        generateSequence(view as View?) { it.parent as? View }.any {
                viewIdName(it) in setOf("n96", "jc5") ||
                    it.javaClass.name.contains("ImproveVideoFrameLayout") ||
                    it.javaClass.name.contains("SnsTimelineVideoView") ||
                    it.javaClass.name.contains("ThumbPlayerVideoView")
            } || postImages.any { media ->
                isDescendantOrSelf(media, view) || isDescendantOrSelf(view, media)
            }

    private fun logCommentTree(snsId: String, row: View, detailList: ListView?, postImages: List<View>) {
        val day = java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(java.util.Date())
        synchronized(diagnosedCommentTrees) {
            if (commentTreeLogDay != day) {
                commentTreeLogDay = day
                commentTreeLogsToday = 0
                diagnosedCommentTrees.clear()
            }
            if (snsId in diagnosedCommentTrees || commentTreeLogsToday >= 40) return
            diagnosedCommentTrees += snsId
            commentTreeLogsToday++
        }
        val scopes = mutableListOf<Pair<String, View>>()
        fun addScope(label: String, view: View) {
            if (scopes.none { it.first == label && it.second === view }) scopes += label to view
        }
        val commentRoots = mutableListOf<View>()
        visitCommentViews(row) { view ->
            if (view.javaClass.name.endsWith("ImproveCommentView"))
                commentRoots += view
        }
        detailList?.let { list ->
            for (index in 0 until list.childCount) {
                val item = list.getChildAt(index)
                if (viewIdName(item) == "c8b") commentRoots += item
            }
        }
        val uniqueCommentRoots = commentRoots.distinctBy { System.identityHashCode(it) }
        uniqueCommentRoots.forEachIndexed { index, view ->
            addScope("comment=${index + 1}/${uniqueCommentRoots.size} id=${viewIdName(view).ifBlank { view.javaClass.simpleName }}", view)
        }
        interactionAreaRoots(row).forEach { addScope("area:${viewIdName(it).ifBlank { it.javaClass.simpleName }}", it) }
        detailList?.let { addScope("area:${viewIdName(it).ifBlank { "detailList" }}", it) }
        scopes.forEach { (label, root) ->
            val density = root.resources.displayMetrics.density.coerceAtLeast(1f)
            val candidates = mutableListOf<String>()
            var nodeCount = 0
            visitAllViews(root) { view ->
                val className = view.javaClass.name
                if (!isImageLike(className, view)) return@visitAllViews
                nodeCount++
                if (candidates.size >= 50) return@visitAllViews
                val id = viewIdName(view)
                val description = view.contentDescription?.toString().orEmpty()
                    .replace(10.toChar(), ' ').replace(13.toChar(), ' ').take(16)
                val visibility = when (view.visibility) {
                    View.VISIBLE -> "VISIBLE"
                    View.INVISIBLE -> "INVISIBLE"
                    else -> "GONE"
                }
                val reason = MomentsCommentImagePolicy.rejectionReason(className, id, description,
                    view.width / density, view.height / density, view.isShown, view.alpha,
                    isPostMedia(view, postImages))
                candidates += "$className[id=$id,${view.width}x${view.height},vis=$visibility,shown=${view.isShown}," +
                    "alpha=${"%.2f".format(Locale.US, view.alpha)},desc=$description,reject=${reason ?: "accept"}]"
            }
            MoodLog.i("MOMENTS_COMMENT_TREE snsId=$snsId scope=$label nodes=$nodeCount " +
                "items=${candidates.joinToString(";")}${if (nodeCount > candidates.size) ";omitted=${nodeCount - candidates.size}" else ""}")
        }
    }

    private fun isImageLike(className: String, view: View): Boolean = view is ImageView ||
        listOf("image", "photo", "picture").any(className.lowercase(Locale.ROOT)::contains)

    private fun visitAllViews(root: View, visit: (View) -> Unit) {
        val visited = Collections.newSetFromMap(java.util.IdentityHashMap<View, Boolean>())
        var count = 0
        fun walk(view: View, depth: Int) {
            if (depth > 24 || ++count > 3000 || !visited.add(view)) return
            visit(view)
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1)
        }
        walk(root, 0)
    }

    private data class CommentContent(
        val comments: List<String>,
        val images: List<MediaImage.MomentsImageRef>,
        val entries: List<MomentsCommentEntry>,
    )

    private fun commentContent(row: View, author: String, body: String, postImages: List<View>, snsId: String,
        spanDiagnostics: MutableList<String>): CommentContent {
        val postImageCount = postImages.size
        val detail = (row.parent as? ListView)?.takeIf { viewIdName(it) == "p7" }
            ?.let { detailPageComments(it, postImages, snsId, spanDiagnostics) }
            ?: StructuredComments(false, emptyList())
        val timeline = improveTimelineComments(row, postImages, snsId, spanDiagnostics)
        val comments = visibleComments(row, author, body, detail, timeline)
        val imageByComment = mutableMapOf<Int, MutableList<Pair<CommentImageSource, String>>>()
        val imageOnly = mutableListOf<Pair<CommentImageSource, String>>()
        val seenMedia = Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        val seenSpanPositions = java.util.IdentityHashMap<View, MutableSet<Pair<Int, Int>>>()
        var mediaCount = 0
        fun isNewImage(image: CommentImageSource): Boolean {
            if (image.owner != null && image.spanStart != null && image.spanEnd != null) {
                return seenSpanPositions.getOrPut(image.owner) { mutableSetOf() }
                    .add(image.spanStart to image.spanEnd)
            }
            val key = when (val ref = image.image) {
                is MediaImage.MomentsImageRef.ViewRef -> ref.view
                is MediaImage.MomentsImageRef.DrawableRef -> ref.drawable
            }
            return seenMedia.add(key)
        }
        (detail.sources + timeline.sources).forEach { source ->
            val valid = source.comments.mapIndexedNotNull { sourceIndex, comment ->
                comment.trim().takeIf { MomentsCommentFilter.isVisibleComment(it, author, body) }
                    ?.let { sourceIndex to comments.indexOf(it) }
            }
            val targetIndex = valid.lastOrNull()?.second?.takeIf { it >= 0 }
            source.images.forEach imageLoop@ { image ->
                val owner = image.owner ?: image.image.view
                if (owner != null && isPostMedia(owner, postImages)) return@imageLoop
                if (mediaCount >= MAX_MOMENTS_IMAGES || !isNewImage(image)) return@imageLoop
                mediaCount++
                val associatedIndex = image.commentIndex?.let { sourceIndex ->
                    valid.firstOrNull { it.first == sourceIndex }?.second?.takeIf { it >= 0 }
                } ?: if (image.commentIndex == null && image.useLastComment) targetIndex else null
                if (associatedIndex != null)
                    imageByComment.getOrPut(associatedIndex, ::mutableListOf) += image to source.label
                else imageOnly += image to source.label
            }
        }
        val entries = mutableListOf<MomentsCommentEntry>()
        val images = mutableListOf<MediaImage.MomentsImageRef>()
        comments.forEachIndexed { commentIndex, comment ->
            entries += MomentsCommentEntry("comment-$commentIndex-text", MomentsCommentKind.TEXT,
                comment, commentIndex = commentIndex)
            imageByComment[commentIndex].orEmpty().forEach { (image, label) ->
                val imageIndex = postImageCount + images.size
                images += image.image
                entries += MomentsCommentEntry("comment-$commentIndex-image-${images.size}", MomentsCommentKind.IMAGE,
                    "评论图片 ${images.size}", label, commentIndex, imageIndex)
            }
        }
        imageOnly.forEach { (image, label) ->
            val imageIndex = postImageCount + images.size
            images += image.image
            entries += MomentsCommentEntry("comment-image-only-${images.size}", MomentsCommentKind.IMAGE,
                "评论图片 ${images.size}", label, imageIndex = imageIndex)
        }
        return CommentContent(comments, images.take(MAX_MOMENTS_IMAGES), entries.filter { entry ->
            entry.kind == MomentsCommentKind.TEXT || entry.imageIndex?.let {
                it in postImageCount until (postImageCount + images.size)
            } == true
        })
    }

    private fun textById(root: View, entryName: String): String? {
        return textViewById(root, entryName)?.text?.toString()?.replace("\uFFFC", "")
            ?.trim()?.takeIf(String::isNotBlank)
    }

    private fun textViewById(root: View, entryName: String): TextView? {
        var result: TextView? = null
        visitCommentViews(root) { view ->
            if (result == null && view.isShown && viewIdName(view) == entryName) result = view as? TextView
        }
        return result
    }

    private fun textViews(root: View, excludePostMetadata: Boolean = false): List<String> = buildList {
        visitCommentViews(root) { view ->
            if (excludePostMetadata && isPostMetadata(view)) return@visitCommentViews
            if (size <= 1000 && view.isShown) {
                (view as? TextView)?.text?.toString()?.trim()?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }

    /** The compatibility scan must not turn author/body/time or post-media captions into comments. */
    private fun isPostMetadata(view: View): Boolean = isPostMedia(view, emptyList()) ||
        generateSequence(view as View?) { it.parent as? View }.any {
            viewIdName(it) in setOf("kbq", "cut", "n93")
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
        if (view.tag is MomentsInlineAnalysisCard || view is MomentsMenuBar ||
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
