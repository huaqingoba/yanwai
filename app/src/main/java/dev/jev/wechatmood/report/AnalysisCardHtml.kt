package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.CardDisplaySettings
import dev.jev.wechatmood.core.EmotionDistribution
import dev.jev.wechatmood.core.EmotionIndicator
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.hook.AnalysisCardContent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object AnalysisCardHtml {
    private val headings = listOf("意图解析：", "可能在意：", "情绪倾向：")
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX", Locale.ROOT)
    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val emotionColors = EmotionIndicator.colors
    private val clauseBreak = Regex("(?<=[；;])")
    private val numberedItem = Regex("^\\s*\\d+[.、）)]")
    private val explicitEmotionPrefix = Regex("(?im)^\\s*(?:情绪|emotion|sentiment)\\s*[:：]")

    /** [now] is injectable so exported timestamps can be checked deterministically. */
    fun render(mood: Mood, input: AnalysisInput? = null, now: Long = System.currentTimeMillis(),
        content: AnalysisExportContent? = null): String {
        val origin = content?.bounded()
        val lines = AnalysisCardContent.lines(mood, CardDisplaySettings())
        val sections = headings.map { heading ->
            heading.removeSuffix("：") to sectionText(mood.detail, heading,
                lines.firstOrNull { it.label == heading }?.text?.removePrefix(heading).orEmpty())
        }
        val zone = (input?.zoneId ?: origin?.zoneId)?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
        fun formattedTime(epochMillis: Long, formatter: DateTimeFormatter): String? =
            if (epochMillis <= 0) null else runCatching {
                formatter.format(Instant.ofEpochMilli(epochMillis).atZone(zone))
            }.getOrNull()
        val generatedAt = runCatching { date.format(Instant.ofEpochMilli(now).atZone(zone)) }
            .getOrElse { date.format(Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())) }
        val inputTalker = input?.talker.orEmpty()
        val originTalker = origin?.talker.orEmpty()
        val group = origin?.kind != "moments" &&
            (inputTalker.endsWith("@chatroom") || originTalker.endsWith("@chatroom") || origin?.participants?.isNotEmpty() == true)
        val talker = if (group) inputTalker.takeIf { it.endsWith("@chatroom") } ?: originTalker.ifBlank { inputTalker }
            else if (input != null) inputTalker else originTalker
        val rawContext = input?.context?.map {
            ExportEntry(it.speaker, it.text, it.createdAt, it.isAfterTarget, it.quoted?.text.orEmpty())
        } ?: origin?.context.orEmpty()
        val groupDisplay = if (group) AnalysisExportOrigin.enrichIdentity(
            (origin ?: AnalysisExportContent()).copy(talker = talker,
                speaker = input?.speaker ?: origin?.speaker.orEmpty(), context = rawContext),
            speakerName = origin?.speaker.orEmpty()) else null
        val speaker = groupDisplay?.speaker ?: if (input?.speaker.isNullOrBlank() || input?.speaker == "对方")
            origin?.speaker?.takeIf(String::isNotBlank) ?: input?.speaker.orEmpty()
            else input?.speaker.orEmpty()
        val participants = groupDisplay?.participants.orEmpty()
        val hasObject = participants.isNotEmpty() || talker.isNotBlank()
        val alias = origin?.alias.orEmpty().trim()
        val visibleMetadata = buildList {
            (input?.createdAt ?: origin?.createdAt)?.let { formattedTime(it, date) }?.let { add("消息时间" to it) }
            add("生成时间" to generatedAt)
        }
        val allContext = groupDisplay?.context ?: rawContext.map { row ->
            if (row.speaker == "对方" && origin?.kind != "moments" &&
                speaker.isNotBlank() && speaker != "对方" && speaker != "我") row.copy(speaker = speaker) else row
        }
        val contextRows = allContext.take(30)
        val contextText = contextRows.map { row ->
            row to minOf(row.text.codePointCount(0, row.text.length), 300)
        }
        var remainingContextCodePoints = 6000
        var contextTextWasTruncated = false
        val boundedContext = contextText.map { (row, perRowLimit) ->
            val allowed = minOf(perRowLimit, remainingContextCodePoints)
            val bounded = boundedText(row.text, allowed)
            remainingContextCodePoints -= bounded.sourceCodePoints
            contextTextWasTruncated = contextTextWasTruncated || bounded.truncated
            row to bounded
        }
        val omittedContextCount = allContext.size - contextRows.size
        val coverage = input?.coverage
        val hasCoverage = coverage != null && (input?.context?.isNotEmpty() == true || coverage.scanned > 0 || coverage.omittedMedia > 0 ||
            coverage.unavailable > 0 || coverage.omittedText > 0 || coverage.invalidTime > 0 || coverage.truncated || coverage.unavailableVoice > 0)
        val evidence = buildList {
            input?.text?.takeIf(String::isNotBlank)?.let { add(Evidence("原文（截取）", excerpt(it, 2000))) }
            val notes = lines.filter { !it.emotion && it.label == null && it.text.isNotBlank() }
                .joinToString("\n") { it.text }
            if (notes.isNotBlank()) add(Evidence("卡片附注", excerpt(notes, 3000)))
            input?.quoted?.let { quote ->
                val quoteParts = buildList {
                    quote.displayName?.takeIf(String::isNotBlank)?.let { add("引用对象：$it") }
                    quote.text?.takeIf(String::isNotBlank)?.let { add(it) }
                    quote.type?.let { add("内容类型：$it") }
                    quote.unavailableReason?.takeIf(String::isNotBlank)?.let { add("无法读取：$it") }
                }
                if (quoteParts.isNotEmpty()) add(Evidence("引用内容", excerpt(quoteParts.joinToString("\n"), 2000)))
            }
            if (input == null) {
                origin?.scope?.takeIf(String::isNotBlank)?.let { add(Evidence("分析范围", it)) }
                origin?.supplement?.takeIf(String::isNotBlank)?.let { add(Evidence("本次补充", it)) }
            }
            if (input != null && input.messageId > 0) add(Evidence("消息 ID", input.messageId.toString()))
            input?.analysisScope?.takeIf(String::isNotBlank)?.let { add(Evidence("分析范围", excerpt(it, 300))) }
            if (hasCoverage) add(Evidence("上下文覆盖", coverageDescription(requireNotNull(coverage))))
            input?.let {
                val limits = buildList {
                    if (it.contextBeforeLimit > 0) add("目标之前最多 ${it.contextBeforeLimit} 条")
                    if (it.contextAfterLimit > 0) add("目标之后最多 ${it.contextAfterLimit} 条")
                }
                if (limits.isNotEmpty()) add(Evidence("上下文范围", limits.joinToString(" · ")))
                val images = buildList {
                    if (it.imageExpectedCount > 0) add("配图数量：${it.imageExpectedCount}")
                    if (it.imageUnavailable) add("图片未能读取，解读需结合此限制。")
                }
                if (images.isNotEmpty()) add(Evidence("图片信息", images.joinToString("\n")))
                it.supplement.takeIf(String::isNotBlank)?.let { value ->
                    add(Evidence("本次补充", excerpt(value, 2000)))
                }
                it.contactProfile.takeIf(String::isNotBlank)?.let { value ->
                    add(Evidence("参考背景（来自本机档案）", excerpt(value, 2000)))
                }
                it.contactVoiceStyle.takeIf(String::isNotBlank)?.let { value ->
                    add(Evidence("表达风格参考（来自本机档案）", excerpt(value, 1200)))
                }
                it.background.text.takeIf(String::isNotBlank)?.let { value ->
                    add(Evidence("用户填写的长期背景（本机保存）", excerpt(value, 2000)))
                }
            }
        }
        val hasEmotionData = mood.emotions.isNotEmpty() ||
            EmotionDistribution.canonicalLabel(mood.label)?.let { it != "不明确" } == true ||
            explicitEmotionPrefix.containsMatchIn(mood.detail)
        val nonZeroEmotions = if (hasEmotionData) mood.distribution.mapIndexedNotNull { index, emotion ->
            val percent = emotion.percent.coerceIn(0, 100)
            if (percent <= 0) null else DisplayEmotion(emotion.label, percent, index)
        }.sortedByDescending(DisplayEmotion::percent) else emptyList()
        val zeroLabels = if (hasEmotionData) mood.distribution.filter { it.percent <= 0 }.map { it.label } else emptyList()
        val mainTendencies = nonZeroEmotions.take(2).joinToString(" · ") { "${it.label} ${it.percent}%" }
        val detailSummary = mood.detail.trim().takeIf { it.isNotEmpty() && it != mood.label.trim() }
            ?.let { excerpt(it, 600) }
        val sourceMessage = input?.text?.takeIf(String::isNotBlank)?.let { excerpt(it, 1200) }

        return buildString {
            append("""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>言外 · 分析卡</title><style>""")
            append(style)
            append("</style></head><body><main><article>")
            append("<header class=\"hero\"><div class=\"hero-inner\"><p class=\"eyebrow\"><span class=\"eyebrow-mark\">◆</span> 离线解读 · 仅供参考</p>")
            append("<h1>言外 · 分析卡</h1>")
            append("<div class=\"hero-badges\"><span class=\"mood-badge\"><span class=\"badge-dot\">●</span>主情绪 · ")
                .append(escape(mood.label)).append("</span>")
            if (mood.risk > 0) append("<span class=\"risk-badge\">风险提示 · 等级 ").append(mood.risk).append("</span>")
            if (mood.intentFailed) append("<span class=\"incomplete-badge\">解读不完整 · 仅供参考</span>")
            append("</div>")
            if (mainTendencies.isNotBlank()) append("<p class=\"dominant\">主要倾向：").append(escape(mainTendencies)).append("</p>")
            else append("<p class=\"dominant muted\">主要倾向：信息不足</p>")
            detailSummary?.let { append("<p class=\"detail-summary\">").append(escape(it)).append("</p>") }
            sourceMessage?.let { append("<blockquote class=\"message-quote\">").append(escape(it)).append("</blockquote>") }
            if (visibleMetadata.isNotEmpty()) {
                append("<dl class=\"metadata\">")
                visibleMetadata.forEach { (label, value) ->
                    append("<div><dt>").append(escape(label)).append("</dt><dd>").append(escape(value)).append("</dd></div>")
                }
                append("</dl>")
            }
            if (hasObject || speaker.isNotBlank()) {
                append("<details class=\"meta-fold\"><summary><span class=\"meta-fold-title\">发言方与微信 ID</span>")
                append("<span class=\"meta-fold-hint\">点击展开 / 收起</span></summary><dl class=\"metadata identity-metadata\">")
                if (hasObject) {
                    append("<div class=\"identity-id\"")
                    if (group) append(" data-group=\"true\"")
                    append("><input type=\"checkbox\" id=\"hide-wxid\" class=\"wxid-toggle\" aria-label=\"隐藏或显示微信 ID 与微信号\">")
                    append("<dt>对象 <label class=\"wxid-eye\" for=\"hide-wxid\" role=\"button\" tabindex=\"-1\" title=\"隐藏 / 显示微信 ID 与微信号\" aria-label=\"隐藏或显示微信 ID 与微信号\">")
                    append(eyeIcons).append("</label></dt><dd class=\"wxid-fields\">")
                    if (group) {
                        append("<div class=\"group-head\">")
                        origin?.groupName?.takeIf(String::isNotBlank)?.let {
                            append("<span class=\"group-name\">").append(escape(it)).append("</span>")
                        }
                        if (talker.isNotBlank()) append("<span class=\"wxid-value group-room-id\">")
                            .append(escape(talker)).append("</span>")
                        append("</div><div class=\"wxid-members\">")
                        participants.forEach { member ->
                            append("<div class=\"wxid-member\">")
                            if (member.groupName.isNotBlank()) append("<span class=\"wxid-group-name\">")
                                .append(escape(member.groupName)).append("</span> · ")
                            append("<span class=\"wxid-name\">").append(escape(member.name)).append("</span>")
                            append("<span class=\"wxid-value\">").append(escape(member.id)).append("</span>")
                            if (member.alias.isNotBlank()) append("<span class=\"wxid-alias\">微信号：").append(escape(member.alias)).append("</span>")
                            append("</div>")
                        }
                        append("</div>")
                    } else {
                        append("<span class=\"wxid-value\">").append(escape(talker)).append("</span>")
                        if (alias.isNotBlank()) append("<span class=\"wxid-alias\">微信号：").append(escape(alias)).append("</span>")
                    }
                    append("</dd><dd class=\"wxid-hidden\" aria-live=\"polite\">")
                        .append(if (group || alias.isNotBlank())
                            "微信 ID 与微信号已隐藏" else "微信 ID 已隐藏").append("</dd></div>")
                }
                if (speaker.isNotBlank()) append("<div><dt>发言方</dt><dd>").append(escape(speaker)).append("</dd></div>")
                append("</dl></details>")
            }
            append("</div></header>")

            origin?.let { append(originSection(it)) }
            append("<section class=\"distribution-section\"><h2>情绪分布</h2>")
            append("<p class=\"muted section-lead\">比例表示文本倾向的归一化展示，不是经过校准的概率，也不是对真实情绪的确定判断。</p>")
            if (nonZeroEmotions.isEmpty()) {
                append("<p class=\"empty-state\">信息不足，暂无可用情绪分布。</p>")
            } else {
                append("<div class=\"stacked-track\" role=\"meter\" aria-label=\"情绪分布总览\" aria-valuemin=\"0\" aria-valuemax=\"100\" aria-valuenow=\"")
                    .append(nonZeroEmotions.sumOf(DisplayEmotion::percent).coerceAtMost(100)).append("\">")
                nonZeroEmotions.forEach { emotion ->
                    append("<span class=\"stack-segment tone-").append(toneIndex(emotion))
                        .append("\" style=\"width:").append(emotion.percent).append("%\" aria-hidden=\"true\"></span>")
                }
                append("</div><ul class=\"emotions\">")
                nonZeroEmotions.forEachIndexed { index, emotion ->
                    append("<li class=\"").append(if (index == 0) "emotion-row is-leading" else "emotion-row").append("\">")
                    append("<div class=\"emotion-label\"><span><i class=\"emotion-swatch tone-").append(toneIndex(emotion))
                        .append("\" aria-hidden=\"true\"></i>").append(escape(emotion.label)).append("</span><strong>")
                        .append(emotion.percent).append("%</strong></div>")
                    append("<div class=\"emotion-track\" role=\"meter\" aria-label=\"").append(escape(emotion.label))
                        .append("\" aria-valuemin=\"0\" aria-valuemax=\"100\" aria-valuenow=\"").append(emotion.percent)
                        .append("\"><span class=\"emotion-bar tone-").append(toneIndex(emotion)).append("\" style=\"width:")
                        .append(emotion.percent).append("%\"></span></div></li>")
                }
                append("</ul>")
                if (zeroLabels.isNotEmpty()) append("<p class=\"zero-emotions\">其他（0%）：")
                    .append(escape(zeroLabels.joinToString("、"))).append("</p>")
            }
            append("</section>")

            sections.forEachIndexed { index, (title, text) ->
                append("<section class=\"analysis-card accent-").append(index).append("\"><div class=\"analysis-heading\">")
                append("<span class=\"section-index\">0").append(index + 1).append("</span><h2>").append(escape(title))
                    .append("</h2></div>")
                append(sectionContent(text)).append("</section>")
            }

            if (contextRows.isNotEmpty()) {
                append("<section class=\"context-section\"><details class=\"context-fold\"><summary>")
                append("<span class=\"context-fold-title\">参考上下文</span><span class=\"context-fold-meta\">共 ")
                    .append(allContext.size).append(" 条 · 之前 ").append(allContext.count { !it.after })
                    .append(" · 之后 ").append(allContext.count { it.after })
                if (omittedContextCount > 0) append(" · 另有 ").append(omittedContextCount).append(" 条未展示")
                append("</span></summary><div class=\"context-body\">")
                append("<p class=\"muted section-lead\">按原顺序展示目标消息附近的文字；“之后”表示该消息发生在目标之后。</p>")
                append("<ol class=\"context-list\">")
                boundedContext.forEach { (row, bounded) ->
                    append("<li class=\"context-item\"><div class=\"context-meta\"><strong>")
                        .append(escape(row.speaker.ifBlank { "发言方未知" })).append("</strong>")
                    formattedTime(row.createdAt, clock)?.let { append("<time>").append(escape(it)).append("</time>") }
                    append("<span class=\"context-position").append(if (row.after) " after" else "")
                        .append("\">").append(if (row.after) "之后" else "之前").append("</span></div>")
                    if (bounded.text.isNotEmpty()) append("<p>").append(escape(bounded.text)).append("</p>")
                    else append("<p class=\"muted\">文本因总量上限未展示</p>")
                    if (row.quoted.isNotBlank()) append("<blockquote class=\"quoted\">引用：")
                        .append(escape(row.quoted)).append("</blockquote>")
                    append("</li>")
                }
                append("</ol>")
                if (omittedContextCount > 0) append("<p class=\"context-note\">另有 ").append(omittedContextCount).append(" 条未展示。</p>")
                if (contextTextWasTruncated) append("<p class=\"context-note\">部分上下文文本已截断，以控制页面长度。</p>")
                if (hasCoverage || input?.analysisScope?.isNotBlank() == true || input != null) {
                    append("<details class=\"scope-details\"><summary>分析范围与覆盖情况</summary><div class=\"scope-body\">")
                    input?.analysisScope?.takeIf(String::isNotBlank)?.let {
                        append("<p><strong>本次范围：</strong>").append(escape(excerpt(it, 300))).append("</p>")
                    }
                    if (hasCoverage) append("<p><strong>上下文覆盖：</strong>").append(escape(coverageDescription(requireNotNull(coverage)))).append("</p>")
                    input?.let {
                        append("<p><strong>上下文上限：</strong>目标之前 ").append(it.contextBeforeLimit.coerceAtLeast(0))
                            .append(" 条 · 目标之后 ").append(it.contextAfterLimit.coerceAtLeast(0)).append(" 条</p>")
                    }
                    append("</div></details>")
                }
                append("</div></details></section>")
            }

            append("<section class=\"evidence-section\"><h2>证据 / 附注</h2>")
            if (evidence.isEmpty()) append("<p class=\"empty-state muted\">信息不足，暂无可用证据或附注。</p>")
            else {
                append("<details class=\"evidence-panel\" open><summary>查看证据与附注 <span>")
                    .append(evidence.size).append(" 项</span></summary><div class=\"evidence-list\">")
                evidence.forEach { item ->
                    append("<details class=\"evidence-item\"><summary>").append(escape(item.title))
                        .append("</summary><div class=\"evidence-body\">").append(paragraphs(item.text, 1000))
                        .append("</div></details>")
                }
                append("</div></details>")
            }
            append("</section><footer><p>仅依据已有消息与分析结果生成，不代表对方的真实想法。请保管好含私人消息的文件。</p>")
            append("<p class=\"footer-brand\">言外 · 离线网页版 <span>生成于 ").append(escape(generatedAt)).append("</span></p>")
            append("</footer></article></main></body></html>")
        }
    }

    private val eyeIcons = """<svg class="eye-icon eye-open" viewBox="0 0 24 24" aria-hidden="true" focusable="false"><path d="M12 5.2C6.9 5.2 2.8 9 1.8 12c1 3 5.1 6.8 10.2 6.8S21.2 15 22.2 12C21.2 9 17.1 5.2 12 5.2Z" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round"/><circle cx="12" cy="12" r="3.1" fill="currentColor"/></svg><svg class="eye-icon eye-closed" viewBox="0 0 24 24" aria-hidden="true" focusable="false"><path d="M12 5.2C6.9 5.2 2.8 9 1.8 12c1 3 5.1 6.8 10.2 6.8S21.2 15 22.2 12C21.2 9 17.1 5.2 12 5.2Z" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round"/><circle cx="12" cy="12" r="3.1" fill="currentColor"/><path d="M3.5 3.5 20.5 20.5" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>"""

    private fun originSection(content: AnalysisExportContent): String = buildString {
        val summary = buildList {
            add("原文 ${content.text.codePointCount(0, content.text.length)} 字")
            add("媒体 ${content.media.size} 项")
            if (content.extraLines.isNotEmpty()) add("附注 ${content.extraLines.size} 条")
        }.joinToString(" · ")
        append("<section class=\"origin-section\"><details class=\"origin-fold\"><summary>")
        append("<span class=\"origin-title\">原文与媒体</span><span class=\"origin-meta\">")
            .append(escape(summary)).append("</span></summary><div class=\"origin-body\">")
        append("<p class=\"muted section-lead\">")
            .append(if (content.kind == "moments") "朋友圈原文" else "聊天原文").append("</p>")
        append("<p class=\"origin-text\">").append(escape(content.text.ifBlank { "（无文字内容）" })).append("</p>")
        val quote = buildList {
            content.quotedName.takeIf(String::isNotBlank)?.let { add("引用对象：$it") }
            content.quotedText.takeIf(String::isNotBlank)?.let(::add)
            content.quotedType.takeIf(String::isNotBlank)?.let { add("内容类型：$it") }
            content.quotedUnavailable.takeIf(String::isNotBlank)?.let { add("无法读取：$it") }
        }
        if (quote.isNotEmpty()) append("<blockquote class=\"quoted\">引用\n")
            .append(escape(quote.joinToString("\n"))).append("</blockquote>")
        if (content.extraLines.isNotEmpty()) {
            append("<ul class=\"origin-notes\">")
            content.extraLines.forEach { append("<li>").append(escape(it)).append("</li>") }
            append("</ul>")
        }
        var embedded = 0
        var characters = 0L
        var omitted = 0
        if (content.media.isNotEmpty()) append("<div class=\"media-grid\">")
        content.media.forEach { media ->
            val uri = media.dataUri
            val caption = media.caption.ifBlank { "图片（原图未能保存，仅保留描述）" }
            if (media.kind == "missing" || !AnalysisExportMediaStore.validImageDataUri(uri)) {
                append("<p class=\"media-missing\">").append(escape(caption)).append("</p>")
            } else if (embedded >= 4 || uri!!.length > 1536 * 1024 || characters + uri.length > 2560 * 1024) {
                omitted++
            } else {
                embedded++
                characters += uri.length
                append("<figure class=\"media-item\"><img src=\"").append(uri)
                    .append("\" alt=\"").append(escape(caption)).append("\" loading=\"lazy\"><figcaption>")
                    .append(escape(caption)).append("</figcaption></figure>")
            }
        }
        if (content.media.isNotEmpty()) append("</div>")
        if (omitted > 0) append("<p class=\"media-note\">另有 ").append(omitted)
            .append(" 项媒体未内嵌，可在「导出图片」或原消息查看。</p>")
        append("</div></details></section>")
    }

    private data class Evidence(val title: String, val text: String)
    private data class DisplayEmotion(val label: String, val percent: Int, val index: Int)
    private data class BoundedText(val text: String, val sourceCodePoints: Int, val truncated: Boolean)

    private fun toneIndex(emotion: DisplayEmotion): Int = emotionColors.keys.indexOf(emotion.label)
        .takeIf { it >= 0 } ?: (emotion.index % emotionColors.size)

    private fun coverageDescription(coverage: dev.jev.wechatmood.core.ContextCoverage): String = buildList {
        add("扫描 ${coverage.scanned.coerceAtLeast(0)} 条")
        if (coverage.omittedMedia > 0) add("省略图片 ${coverage.omittedMedia}")
        if (coverage.omittedText > 0) add("文本省略 ${coverage.omittedText}")
        if (coverage.unavailable > 0) add("不可用 ${coverage.unavailable}")
        if (coverage.unavailableVoice > 0) add("语音未转写 ${coverage.unavailableVoice}")
        if (coverage.invalidTime > 0) add("时间无效 ${coverage.invalidTime}")
        add("截断 ${if (coverage.truncated) "是" else "否"}")
        coverage.source.takeIf(String::isNotBlank)?.let { add("来源：$it") }
    }.joinToString(" · ")

    private fun sectionText(detail: String, heading: String, fallback: String): String {
        val aliases = when (heading) {
            "意图解析：" -> listOf("意图解析：", "意图：")
            "可能在意：" -> listOf("可能在意：")
            else -> listOf("情绪倾向：")
        }
        val rawLines = detail.lines()
        val start = rawLines.indexOfFirst { line -> aliases.any(line::startsWith) }
        if (start >= 0) {
            val first = rawLines[start]
            val marker = aliases.first { first.startsWith(it) }
            val content = buildList {
                first.removePrefix(marker).takeIf(String::isNotEmpty)?.let(::add)
                for (line in rawLines.drop(start + 1)) {
                    if (headings.any(line::startsWith) || line.startsWith("意图：") ||
                        line.startsWith("仅供参考") || line.startsWith("语音转写：") ||
                        line.startsWith("分析失败：") || line.startsWith("智能分析失败")) break
                    add(line)
                }
            }.joinToString("\n").trim()
            if (content.isNotBlank()) return content
        }
        if (heading == "可能在意：") {
            val legacy = rawLines.dropWhile { !it.startsWith("事件：") }.takeWhile { !it.startsWith("建议：") }
                .joinToString(" ").removePrefix("事件：").trim()
            if (legacy.isNotBlank()) return legacy
        }
        return fallback.trim().ifBlank { "信息不足" }
    }

    private fun sectionContent(value: String): String {
        if (value.isBlank()) return "<p class=\"muted\">信息不足</p>"
        return paragraphs(value, 1800)
    }

    /** Preserve every visible character while turning lines and semicolon-separated clauses into readable blocks. */
    private fun paragraphs(value: String, limit: Int): String {
        val bounded = excerpt(value, limit)
        val blocks = bounded.split(Regex("\\r\\n|\\n|\\r")).flatMap { line ->
            if (line.isEmpty()) emptyList() else line.split(clauseBreak).filter(String::isNotEmpty)
        }
        if (blocks.isEmpty()) return "<p class=\"muted\">信息不足</p>"
        return buildString {
            var index = 0
            while (index < blocks.size) {
                val listKind = listKind(blocks[index])
                if (listKind != null) {
                    append(if (listKind == "ol") "<ol class=\"answer-list\">" else "<ul class=\"answer-list\">")
                    while (index < blocks.size && listKind(blocks[index]) == listKind) {
                        append("<li>").append(escape(blocks[index])).append("</li>")
                        index++
                    }
                    append(if (listKind == "ol") "</ol>" else "</ul>")
                } else {
                    append("<p>").append(escape(blocks[index])).append("</p>")
                    index++
                }
            }
        }
    }

    private fun listKind(value: String): String? = when {
        numberedItem.containsMatchIn(value) -> "ol"
        value.trimStart().startsWith("- ") || value.trimStart().startsWith("· ") || value.trimStart().startsWith("• ") -> "ul"
        else -> null
    }

    private fun boundedText(text: String, limit: Int): BoundedText {
        val total = text.codePointCount(0, text.length)
        val count = limit.coerceAtLeast(0).coerceAtMost(total)
        val prefix = if (count == total) text else text.substring(0, text.offsetByCodePoints(0, count))
        val truncated = count < total
        return BoundedText(if (truncated) "$prefix…（已截断）" else prefix, count, truncated)
    }

    private fun excerpt(text: String, limit: Int): String = boundedText(text, limit).text

    private fun escape(text: String): String = buildString {
        text.forEach { character ->
            append(when (character) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&#39;"
                else -> character.toString()
            })
        }
    }.replace(Regex("url\\(", RegexOption.IGNORE_CASE)) { it.value.dropLast(1) + "&#40;" }
        .replace(Regex("https?://", RegexOption.IGNORE_CASE)) { it.value.substringBeforeLast(":") + "&#58;//" }

    private val style = """
        :root {
          color-scheme: light dark;
          --page: #edf3ef; --page-glow: #dcece4; --card: #ffffff; --ink: #1e332c;
          --muted: #53675d; --line: #d8e3dc; --track: #e5eee8; --accent: #176b53;
          --accent-soft: #e9f4ee; --note: #f5f8f6; --shadow: rgba(30, 62, 48, .13);
          --hero-ink: #123d31; --risk-bg: #fff1e8; --risk-ink: #713b19; --after-bg: #edf1ff;
          --member-bg: rgba(255, 255, 255, .5);
        }
        * { box-sizing: border-box; }
        body {
          margin: 0; color: var(--ink); background: radial-gradient(ellipse at 15% 0%, var(--page-glow), transparent 46%),
          linear-gradient(145deg, var(--page), #e8f0ed 55%, #f4f5f1);
          font: 16px/1.75 system-ui, -apple-system, "PingFang SC", "Noto Sans CJK SC", "Microsoft YaHei", sans-serif;
          letter-spacing: .01em; overflow-wrap: anywhere;
        }
        main { max-width: 800px; margin: 0 auto; padding: 32px 18px; }
        article { max-width: 760px; margin: 0 auto; overflow: hidden; background: var(--card); border: 1px solid var(--line); border-radius: 24px;
          box-shadow: 0 22px 70px var(--shadow); }
        .hero { position: relative; padding: 30px 32px 26px; background: linear-gradient(125deg, #e4f3e9, #f5faf6 66%, #eaf4f1); }
        .hero::before { position: absolute; inset: 0 0 auto; height: 5px; content: "";
          background: linear-gradient(90deg, #247c62, #6ab89a 55%, #b3d7bc); }
        .hero-inner { max-width: 100%; }
        .eyebrow { display: inline-flex; align-items: center; gap: 7px; margin: 0 0 9px; color: #315d4c;
          font-size: 12px; font-weight: 700; letter-spacing: .08em; }
        .eyebrow-mark { color: #238160; font-size: 10px; }
        h1 { margin: 0 0 17px; color: var(--hero-ink); font-size: clamp(28px, 6vw, 38px); line-height: 1.25; letter-spacing: -.035em; }
        h2 { position: relative; margin: 0 0 10px; padding-left: 13px; font-size: 19px; line-height: 1.45; letter-spacing: -.01em; }
        h2::before { position: absolute; left: 0; top: .25em; bottom: .25em; width: 4px; border-radius: 5px;
          background: var(--accent); content: ""; }
        h3 { margin: 0; font-size: 15px; }
        p { margin: 0; white-space: pre-wrap; }
        .hero-badges { display: flex; flex-wrap: wrap; gap: 8px; }
        .mood-badge, .risk-badge, .incomplete-badge { display: inline-flex; align-items: center; gap: 6px; min-height: 30px;
          padding: 3px 11px; border: 1px solid #b8d8c5; border-radius: 99px; background: #f7fcf8;
          color: #194c37; font-size: 13px; font-weight: 700; }
        .badge-dot { color: #25805e; font-size: 10px; }
        .risk-badge { border-color: #edc5a9; background: var(--risk-bg); color: var(--risk-ink); }
        .incomplete-badge { border-color: #d9c9a5; background: #fff9e9; color: #66501c; }
        .dominant { margin-top: 13px; color: #245d47; font-size: 15px; font-weight: 750; }
        .detail-summary { margin-top: 11px; padding-left: 12px; border-left: 2px solid #9fc9af; color: #40594c; font-size: 14px; }
        .message-quote { margin: 17px 0 0; padding: 12px 15px; border: 1px solid #d6e8dc; border-radius: 13px;
          background: rgba(255, 255, 255, .65); color: #263f33; font-size: 15px; }
        .metadata { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 9px 12px; margin: 20px 0 0; }
        .metadata > div { min-width: 0; padding: 10px 12px; border: 1px solid #dce9e0; border-radius: 12px; background: rgba(255, 255, 255, .68); }
        .meta-fold { margin: 16px 0 0; border: 1px solid var(--line); border-radius: 12px; background: var(--note); }
        .meta-fold > summary { display: flex; align-items: center; justify-content: space-between; gap: 10px;
          padding: 10px 13px; cursor: pointer; list-style: none; color: var(--ink); font-size: 13px; font-weight: 650; }
        .meta-fold-title { flex: 1; min-width: 0; }
        .meta-fold-hint { color: var(--muted); font-size: 11px; font-weight: 500; }
        .meta-fold > summary::-webkit-details-marker, .origin-fold > summary::-webkit-details-marker, .context-fold > summary::-webkit-details-marker { display: none; }
        .meta-fold > summary::after, .origin-fold > summary::after, .context-fold > summary::after { content: "▸"; flex: 0 0 auto; color: var(--accent);
          transition: transform .15s ease; }
        .meta-fold[open] > summary::after, .origin-fold[open] > summary::after, .context-fold[open] > summary::after { transform: rotate(90deg); }
        .meta-fold[open] > summary { border-bottom: 1px solid var(--line); }
        .meta-fold > summary:focus-visible, .origin-fold > summary:focus-visible, .context-fold > summary:focus-visible { outline: 2px solid var(--accent); outline-offset: -3px; border-radius: inherit; }
        .identity-metadata { margin: 0; padding: 10px 12px 12px; background: transparent; }
        .identity-id { position: relative; }
        .wxid-toggle { position: absolute; opacity: 0; width: 1px; height: 1px; }
        .wxid-eye { cursor: pointer; display: inline-flex; align-items: center; justify-content: center;
          margin-left: 6px; min-width: 28px; min-height: 28px; border-radius: 8px; vertical-align: middle;
          color: var(--ink); }
        .wxid-eye:hover, .wxid-toggle:focus-visible ~ dt .wxid-eye { background: var(--accent-soft); color: var(--accent); }
        .wxid-eye svg { width: 18px; height: 18px; display: block; }
        .wxid-eye .eye-closed{display:none}
        .wxid-toggle:checked ~ dt .eye-open{display:none}
        .wxid-toggle:checked ~ dt .eye-closed{display:inline-flex}
        .wxid-toggle:checked ~ .wxid-fields{display:none}
        .wxid-hidden{display:none}
        .wxid-toggle:checked ~ .wxid-hidden{display:block;color:var(--muted);font-size:12px;font-weight:500;margin:0}
        .wxid-value { display: block; word-break: break-all; }
        .identity-id[data-group] { grid-column: 1 / -1; }
        .group-head { display: flex; flex-wrap: wrap; align-items: baseline; gap: 4px 8px;
          padding-bottom: 8px; margin-bottom: 8px; border-bottom: 1px dashed var(--line); }
        .group-name { font-weight: 750; color: var(--ink); font-size: 13px; }
        .wxid-members { display: grid; gap: 10px; min-width: 0; }
        .wxid-member { min-width: 0; padding: 8px 10px; border: 1px solid var(--line); border-radius: 10px; background: var(--member-bg); }
        .wxid-group-name, .wxid-name { color: var(--ink); font-weight: 650; }
        .wxid-member .wxid-value, .group-room-id { display: block; color: var(--muted); font: 12px/1.6 ui-monospace, monospace; word-break: break-all; }
        .wxid-alias { display: block; margin-top: 4px; color: var(--muted); font-size: 12px; font-weight: 500; }
        .wxid-toggle:focus-visible ~ dt .wxid-eye { outline: 2px solid var(--accent); outline-offset: 2px; }
        dt { margin-bottom: 2px; color: var(--muted); font-size: 12px; font-weight: 600; }
        dd { margin: 0; color: var(--ink); font-size: 13px; font-weight: 650; }
        section { margin: 0 27px; padding: 24px 0; border-bottom: 1px solid var(--line); }
        .section-lead { margin: 0 0 16px; }
        .muted, .zero-emotions, .context-note { color: var(--muted); font-size: 13px; }
        .stacked-track { display: flex; width: 100%; height: 13px; overflow: hidden; margin: 17px 0 16px; border: 1px solid rgba(31, 55, 45, .12);
          border-radius: 99px; background: var(--track); }
        .stack-segment { display: block; height: 100%; min-width: 0; }
        .emotions { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px 18px; margin: 0; padding: 0; list-style: none; }
        .emotion-row { min-width: 0; padding: 10px 12px; border: 1px solid var(--line); border-radius: 12px; background: var(--note); }
        .emotion-row.is-leading { border-color: #8dbda2; background: var(--accent-soft); box-shadow: inset 0 0 0 1px rgba(31, 111, 78, .08); }
        .emotion-label { display: flex; align-items: center; justify-content: space-between; gap: 12px; font-size: 14px; }
        .emotion-label span { display: inline-flex; align-items: center; gap: 7px; min-width: 0; }
        .emotion-label strong { font-variant-numeric: tabular-nums; font-size: 14px; font-weight: 650; }
        .is-leading .emotion-label { font-weight: 750; }
        .emotion-swatch { width: 9px; height: 9px; flex: 0 0 auto; border-radius: 50%; }
        .emotion-track { height: 7px; overflow: hidden; margin-top: 8px; border-radius: 8px; background: var(--track); }
        .emotion-bar { display: block; height: 100%; border-radius: inherit; }
        .zero-emotions { margin-top: 14px; }
        .empty-state { padding: 16px; border: 1px dashed var(--line); border-radius: 13px; background: var(--note); }
        .analysis-card { padding-top: 22px; padding-bottom: 22px; }
        .analysis-heading { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; }
        .analysis-heading h2 { margin: 0; padding: 0; }
        .analysis-heading h2::before { display: none; }
        .section-index { display: inline-grid; width: 31px; height: 31px; place-items: center; flex: 0 0 auto; border-radius: 10px;
          background: var(--accent-soft); color: var(--accent); font-size: 12px; font-weight: 800; }
        .accent-1 .section-index { background: #f3edf8; color: #674b7b; }
        .accent-2 .section-index { background: #edf1fa; color: #405c88; }
        .analysis-card > p, .analysis-card > ul, .analysis-card > ol { margin: 7px 0 0; }
        .answer-list { padding-left: 23px; }
        .answer-list li { margin: 5px 0; padding-left: 3px; }
        .origin-fold, .context-fold { overflow: hidden; margin-bottom: 4px; border: 1px solid var(--line); border-radius: 16px; background: var(--note); }
        .origin-fold > summary, .context-fold > summary { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between;
          gap: 8px 12px; padding: 13px 16px; cursor: pointer; list-style: none; }
        .origin-title, .context-fold-title { flex: 1; font-size: 17px; font-weight: 750; color: var(--ink); }
        .origin-meta, .context-fold-meta { color: var(--muted); font-size: 12px; }
        .origin-body, .context-body { padding: 0 16px 16px; }
        .origin-text { padding: 15px; border: 1px solid var(--line); border-radius: 14px; background: var(--note); }
        .quoted { white-space: pre-wrap; margin: 14px 0; padding: 12px 16px; border-left: 3px solid var(--accent);
          border-radius: 0 12px 12px 0; background: var(--accent-soft); color: var(--ink); }
        .origin-notes { padding-left: 23px; margin: 14px 0; }
        .origin-notes li { white-space: pre-wrap; }
        .media-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 240px), 1fr)); gap: 14px; margin-top: 16px; }
        .media-item { min-width: 0; margin: 0; }
        .media-item img { display: block; max-width: 100%; height: auto; border-radius: 14px; border: 1px solid var(--line); }
        figcaption, .media-note, .media-missing { margin-top: 7px; color: var(--muted); font-size: 13px; }
        .media-missing { padding: 15px; background: var(--note); border: 1px dashed var(--line); border-radius: 14px; }
        .context-list { display: grid; gap: 10px; margin: 0; padding: 0; list-style: none; counter-reset: context; }
        .context-item { padding: 12px 14px; border: 1px solid var(--line); border-radius: 13px; background: var(--note); }
        .context-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 7px 10px; margin-bottom: 5px; font-size: 13px; }
        .context-meta strong { color: var(--ink); }
        .context-meta time { color: var(--muted); font-variant-numeric: tabular-nums; }
        .context-position { padding: 1px 8px; border-radius: 99px; background: var(--accent-soft); color: #24583f; font-size: 11px; font-weight: 700; }
        .context-position.after { background: var(--after-bg); color: #3b4d79; }
        .context-item > p { font-size: 14px; }
        .context-note { margin-top: 11px; }
        .scope-details { margin-top: 17px; border: 1px solid var(--line); border-radius: 12px; background: var(--note); }
        details > summary { cursor: pointer; }
        .scope-details > summary { padding: 11px 13px; color: var(--accent); font-size: 13px; font-weight: 700; }
        .scope-body { display: grid; gap: 6px; padding: 0 13px 13px; color: var(--muted); font-size: 13px; }
        .scope-body strong { color: var(--ink); }
        .evidence-panel { overflow: hidden; border: 1px solid var(--line); border-radius: 14px; background: var(--note); }
        .evidence-panel > summary { display: flex; justify-content: space-between; gap: 12px; padding: 13px 15px; color: var(--accent); font-size: 14px; font-weight: 750; }
        .evidence-panel > summary span { color: var(--muted); font-size: 12px; font-weight: 600; }
        .evidence-list { display: grid; gap: 8px; padding: 0 10px 10px; }
        .evidence-item { overflow: hidden; border: 1px solid var(--line); border-radius: 10px; background: var(--card); }
        .evidence-item > summary { padding: 10px 12px; color: var(--ink); font-size: 13px; font-weight: 700; }
        .evidence-body { padding: 0 12px 12px; color: var(--muted); font-size: 13px; }
        .evidence-body p + p { margin-top: 7px; }
        footer { margin: 0 27px; padding: 18px 0 23px; color: var(--muted); font-size: 12px; }
        .footer-brand { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 4px 14px; margin-top: 11px; color: var(--accent); font-weight: 750; }
        .footer-brand span { color: var(--muted); font-weight: 500; }
        .tone-0 { background: #a97a12; } .tone-1 { background: #28785e; } .tone-2 { background: #665b88; }
        .tone-3 { background: #89517a; } .tone-4 { background: #a14842; } .tone-5 { background: #26717b; }
        .tone-6 { background: #875227; } .tone-7 { background: #5c4a98; } .tone-8 { background: #805b13; }
        .tone-9 { background: #59656c; }
        @media (prefers-color-scheme: dark) {
          :root {
            --page: #101815; --page-glow: #1b3328; --card: #19251f; --ink: #e3eee7;
            --muted: #b3c3b9; --line: #35483d; --track: #2c4035; --accent: #8bd0ad;
            --accent-soft: #233b2e; --note: #202e26; --shadow: rgba(0, 0, 0, .36);
            --hero-ink: #e6f4e9; --risk-bg: #4a3023; --risk-ink: #ffd2b0; --after-bg: #2c3652;
            --member-bg: rgba(18, 31, 22, .48);
          }
          body { background: radial-gradient(ellipse at 15% 0%, var(--page-glow), transparent 46%), linear-gradient(145deg, #101815, #17231d 60%, #121a17); }
          .hero { background: linear-gradient(125deg, #20372b, #1c2b23 66%, #20332a); }
          .eyebrow { color: #c0dec9; } .eyebrow-mark { color: #9cdbb5; }
          .mood-badge { border-color: #3d684d; background: #243b2c; color: #d4eddb; }
          .badge-dot, .dominant { color: #a5dfba; }
          .incomplete-badge { border-color: #6d5a32; background: #3d3522; color: #f2dfae; }
          .detail-summary { color: #bfd0c4; border-color: #52775e; }
          .message-quote { border-color: #385344; background: rgba(13, 25, 18, .48); color: #e2eee6; }
          .metadata > div { border-color: #3b5143; background: rgba(18, 31, 22, .48); }
          .emotion-row.is-leading { border-color: #58876c; background: #20382a; }
          .context-position { background: #294333; color: #c1e3cc; }
          .context-position.after { background: #303a56; color: #d0d9ff; }
          .tone-0 { background: #e7bd53; } .tone-1 { background: #71c7a0; } .tone-2 { background: #b5a7df; }
          .tone-3 { background: #e2a3d1; } .tone-4 { background: #f18b82; } .tone-5 { background: #74c9d2; }
          .tone-6 { background: #edb17c; } .tone-7 { background: #baa6f0; } .tone-8 { background: #d5b45d; }
          .tone-9 { background: #b2bdc3; }
        }
        @media (max-width: 420px) {
          main { padding: 12px 8px; }
          article { border-radius: 18px; }
          .hero { padding: 25px 18px 20px; }
          section { margin: 0 17px; padding: 20px 0; }
          footer { margin: 0 17px; }
          .metadata { grid-template-columns: 1fr 1fr; gap: 7px; }
          .metadata > div { padding: 8px 9px; }
          .meta-fold > summary { flex-wrap: wrap; gap: 6px 8px; padding: 10px 11px; }
          .meta-fold-title { flex-basis: calc(100% - 24px); }
          .meta-fold-hint { order: 1; flex-basis: 100%; }
          .origin-fold > summary, .context-fold > summary { gap: 4px 8px; padding: 12px; }
          .origin-title, .context-fold-title { flex-basis: calc(100% - 24px); }
          .origin-meta, .context-fold-meta { order: 1; flex-basis: 100%; }
          .origin-body, .context-body { padding: 0 12px 12px; }
          .emotions { grid-template-columns: 1fr; gap: 8px; }
          .detail-summary { font-size: 13px; }
        }
        @media print {
          body { background: #fff; color: #17251e; }
          main { max-width: none; padding: 0; }
          article { max-width: none; border: 0; border-radius: 0; box-shadow: none; }
          details:not([open]) > :not(summary) { display: block; }
          .hero { background: #eff6f0; }
          section, footer { break-inside: avoid; }
          .evidence-panel, .scope-details { border-color: #b9c7bd; }
          .evidence-panel > summary, .scope-details > summary { list-style: none; }
        }
    """.trimIndent()
}
