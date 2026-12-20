package dev.jev.wechatmood.hook

internal object MomentsExportDocumentsBuilder {
    private val rawUrlPattern = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val commentAuthorPattern = Regex("""^([^:：]{1,80})[:：]\s*(.*)$""")

    fun build(
        moment: SavedMoment,
        identity: String,
        resources: List<MomentsExportResource>,
        mediaFiles: List<MomentsExportMediaFile>,
        failures: List<MomentsExportFailure>,
    ): MomentsExportDocuments {
        val links = (MomentsExportNaming.extractUrls(moment.body) + moment.mediaUrls +
            moment.comments.flatMap(MomentsExportNaming::extractUrls)).distinct()
        val imageCount = resources.count { it.kind == MediaKind.IMAGE }
        val videoCount = resources.count { it.kind == MediaKind.VIDEO }
        val textType = listOfNotNull(
            imageCount.takeIf { it > 0 }?.let { "图片 x$it" },
            videoCount.takeIf { it > 0 }?.let { "视频 x$it" },
        ).joinToString(" / ").ifBlank { "未识别媒体" }
        val markdownType = listOfNotNull(
            imageCount.takeIf { it > 0 }?.let { "图片 $it 张" },
            videoCount.takeIf { it > 0 }?.let { "视频 $it 个" },
        ).joinToString(" / ").ifBlank { if (links.isEmpty()) "无媒体" else "链接" }
        return MomentsExportDocuments(
            text(moment, identity, links, textType, resources, mediaFiles, failures),
            markdown(moment, links, markdownType, resources, mediaFiles, failures),
        )
    }

    private fun text(
        moment: SavedMoment,
        identity: String,
        links: List<String>,
        type: String,
        resources: List<MomentsExportResource>,
        media: List<MomentsExportMediaFile>,
        failures: List<MomentsExportFailure>,
    ): String = buildString {
        appendLine("snsId：${moment.snsId}")
        appendLine("导出标识：$identity")
        appendLine("作者：${moment.author.name.ifBlank { moment.author.id }} (${moment.author.id})")
        appendLine("时间：${MomentsExportNaming.dateTimeText(moment.createdAt)}")
        appendLine("类型：$type")
        append("查看链接：")
        if (links.isEmpty()) appendLine("无") else {
            appendLine()
            links.forEach(::appendLine)
        }
        appendLine()
        appendLine("正文：")
        appendLine(moment.body.ifBlank { "（无正文）" })
        if (moment.comments.isNotEmpty()) {
            appendLine()
            appendLine("评论：")
            moment.comments.forEachIndexed { index, raw ->
            val (author, body) = parseComment(raw)
            val attachments = resources.filter { it.commentIndex == index }
            val cleanBody = attachments.fold(body) { result, item -> result.replace(item.url, "").trim() }
            val note = attachments.mapNotNull { item ->
                val file = media.firstOrNull { it.resource == item }
                val failure = failures.firstOrNull { it.resource == item }
                when {
                    file != null -> "评论图 ${item.commentNumber} (${file.fileName})"
                    failure != null -> "评论图 ${item.commentNumber}（下载失败：${failureDescription(failure.reason)}）"
                    else -> null
                }
            }
            append("- $author：${cleanBody.ifBlank { "（图片评论）" }}")
            if (note.isNotEmpty()) append(" ${note.joinToString(" ")}")
            appendLine()
            }
        }
        appendLine()
        if (resources.isEmpty()) appendLine("媒体：未找到") else appendLine("媒体：")
        var imageNumber = 0
        var videoNumber = 0
        media.forEach { item ->
            val label = if (item.resource.commentIndex != null) "评论图 ${item.resource.commentNumber}"
            else if (item.resource.kind == MediaKind.IMAGE) "图 ${++imageNumber}" else "视频 ${++videoNumber}"
            appendLine("- $label：${item.fileName}")
        }
        failures.forEach { failure ->
            appendLine("- ${failureLabel(failure.resource)}：下载失败（${failureDescription(failure.reason)}） 链接: ${failure.resource.url}")
        }
    }

    private fun markdown(
        moment: SavedMoment,
        links: List<String>,
        type: String,
        resources: List<MomentsExportResource>,
        media: List<MomentsExportMediaFile>,
        failures: List<MomentsExportFailure>,
    ): String = buildString {
        val nickname = moment.author.name.takeIf { it.isNotBlank() && it != moment.author.id }
        val title = if (nickname == null) moment.author.id.ifBlank { "未知作者" }
        else "$nickname（${moment.author.id.ifBlank { "未知账号" }}）"
        appendLine("# $title")
        appendLine()
        appendLine("- 时间：${MomentsExportNaming.dateTimeText(moment.createdAt)}")
        appendLine("- snsId：${moment.snsId.ifBlank { "未知" }}")
        appendLine("- 类型：$type")
        appendLine()
        appendLine("## 正文")
        appendLine()
        appendLine(markdownLinks(moment.body).ifBlank { "（无正文）" })
        appendLine()
        appendLine("## 评论")
        appendLine()
        if (moment.comments.isEmpty()) appendLine("无") else moment.comments.forEachIndexed { index, raw ->
            val (author, body) = parseComment(raw)
            val attachments = resources.filter { it.commentIndex == index }
            val cleanBody = attachments.fold(body) { result, item -> result.replace(item.url, "").trim() }
            val note = attachments.mapNotNull { item ->
                media.firstOrNull { it.resource == item }?.let { "[评论图 ${item.commentNumber}](${it.fileName})" }
                    ?: failures.firstOrNull { it.resource == item }?.let {
                        "评论图 ${item.commentNumber}（下载失败：${failureDescription(it.reason)}）"
                    }
            }
            val bodyText = listOf(markdownLinks(cleanBody), note.joinToString(" "))
                .filter(String::isNotBlank).joinToString(" ").ifBlank { "（图片评论）" }
            appendLine("- **$author**：$bodyText")
        }
        appendLine()
        appendLine("## 链接")
        appendLine()
        if (links.isEmpty()) appendLine("无") else links.forEachIndexed { index, url -> appendLine("- [链接 ${index + 1}]($url)") }
        appendLine()
        appendLine("## 媒体")
        appendLine()
        val primary = media.filter { it.resource.commentIndex == null }
        if (primary.isEmpty() && resources.isEmpty()) appendLine("无")
        var imageNumber = 0
        var videoNumber = 0
        primary.forEach { item ->
            if (item.resource.kind == MediaKind.IMAGE) appendLine("![图 ${++imageNumber}](${item.fileName})")
            else appendLine("[视频 ${++videoNumber}](${item.fileName})")
        }
        failures.filter { it.resource.commentIndex == null }.forEach { failure ->
            appendLine("- ${failureLabel(failure.resource)}：下载失败（${failureDescription(failure.reason)}） 链接: ${failure.resource.url}")
        }
    }

    private fun failureLabel(resource: MomentsExportResource): String = when {
        resource.commentIndex != null -> "评论图 ${resource.commentNumber}"
        resource.kind == MediaKind.IMAGE -> "图 ${resource.fileStem.toIntOrNull() ?: "?"}"
        resource.kind == MediaKind.VIDEO -> "视频 ${resource.fileStem.toIntOrNull() ?: "?"}"
        else -> "媒体"
    }

    private fun failureDescription(reason: String): String = when (reason) {
        MomentsMediaValidation.PLACEHOLDER_120 -> "占位图，未导出"
        MomentsMediaValidation.SMALL_ICON -> "小图标（不大于 64×64），未导出"
        else -> reason
    }

    private fun parseComment(value: String): Pair<String, String> {
        val match = commentAuthorPattern.matchEntire(value.trim())
        return if (match == null) "未知用户" to value.trim() else match.groupValues[1].trim() to match.groupValues[2].trim()
    }

    private fun markdownLinks(text: String): String = rawUrlPattern.replace(text) { match ->
        val raw = match.value
        val url = raw.trimEnd('.', ',', ';', ':', ')', ']', '}', '，', '。', '；', '：', '！', '？')
        val suffix = raw.removePrefix(url)
        val before = text.substring(0, match.range.first)
        if (before.endsWith("](")) "$url$suffix" else "[链接]($url)$suffix"
    }
}
