package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.MomentsCommentKind
import dev.jev.wechatmood.hook.ContactIdentity
import dev.jev.wechatmood.hook.MomentsContext
import dev.jev.wechatmood.memory.normalizeWxid
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

/** Local export snapshot. Media bytes live in private files after persistence, never in history preferences. */
data class ExportMedia(val kind: String = "image", val caption: String = "", val dataUri: String? = null,
    val file: String? = null)
data class ExportEntry(val speaker: String = "", val text: String = "", val createdAt: Long = 0L,
    val after: Boolean = false, val quoted: String = "")

data class ExportIdentity(val id: String = "", val name: String = "", val alias: String = "",
    val groupName: String = "")

data class AnalysisExportContent(
    val kind: String = "chat", val title: String = "聊天分析", val talker: String = "",
    val alias: String = "", val speaker: String = "",
    val createdAt: Long = 0L, val zoneId: String = "", val text: String = "",
    val quotedName: String = "", val quotedText: String = "", val quotedType: String = "",
    val quotedUnavailable: String = "", val context: List<ExportEntry> = emptyList(),
    val extraLines: List<String> = emptyList(), val media: List<ExportMedia> = emptyList(),
    val scope: String = "", val supplement: String = "",
    val participants: List<ExportIdentity> = emptyList(),
    val groupName: String = "",
) {
    fun bounded(): AnalysisExportContent {
        val notes = buildList {
            if (context.size > MAX_CONTEXT) add("另有 ${context.size - MAX_CONTEXT} 条上下文…（已截断）")
            if (extraLines.size > MAX_EXTRA_LINES) add("另有 ${extraLines.size - MAX_EXTRA_LINES} 条附注…（已截断）")
            if (media.size > MAX_MEDIA) add("另有 ${media.size - MAX_MEDIA} 项媒体…（已截断）")
            addAll(extraLines)
        }
        val safeNotes = if (notes.size > MAX_EXTRA_LINES) notes.take(MAX_EXTRA_LINES - 1) +
            ExportText.limit("另有 ${notes.size - MAX_EXTRA_LINES + 1} 条附注…（已截断）", 500, force = true)
            else notes
        val isGroupChat = kind == "chat" && talker.endsWith("@chatroom")
        return copy(text = ExportText.limit(text, 8000),
            context = context.take(MAX_CONTEXT).mapIndexed { index, entry -> entry.copy(
                speaker = ExportText.limit(entry.speaker, 500), text = ExportText.limit(entry.text, 1000,
                    force = index == MAX_CONTEXT - 1 && context.size > MAX_CONTEXT),
                quoted = ExportText.limit(entry.quoted, 1000)) },
            extraLines = safeNotes.map { ExportText.limit(it, 500) }, media = media.take(MAX_MEDIA).map { item ->
                val caption = ExportText.limit(item.caption, 500)
                val uri = item.dataUri
                if (uri != null && uri.length > MAX_DATA_URI_CHARACTERS)
                    item.copy(kind = "missing", caption = caption, dataUri = null, file = null)
                else item.copy(caption = caption)
            },
            quotedName = ExportText.limit(quotedName, 500), quotedText = ExportText.limit(quotedText, 8000),
            quotedUnavailable = ExportText.limit(quotedUnavailable, 1000),
            title = ExportText.limit(title, 500), talker = ExportText.limit(talker, 500),
            alias = ExportText.limit(alias, 200),
            groupName = if (isGroupChat) ExportText.limit(groupName.trim(), 200) else "",
            participants = participants.take(MAX_PARTICIPANTS).map { member -> ExportIdentity(
                ExportText.limit(member.id, 200), ExportText.limit(member.name, 200), ExportText.limit(member.alias, 200),
                ExportText.limit(member.groupName.trim(), 200)) },
            speaker = ExportText.limit(speaker, 500), scope = ExportText.limit(scope, 1000),
            supplement = ExportText.limit(supplement, 8000))
    }

    fun toJson(): String = bounded().let { value ->
        JSONObject().put("kind", value.kind).put("title", value.title).put("talker", value.talker)
            .put("alias", value.alias).put("groupName", value.groupName).put("speaker", value.speaker)
            .put("createdAt", value.createdAt).put("zoneId", value.zoneId)
            .put("text", value.text).put("quotedName", value.quotedName).put("quotedText", value.quotedText)
            .put("quotedType", value.quotedType).put("quotedUnavailable", value.quotedUnavailable)
            .put("scope", value.scope).put("supplement", value.supplement)
            .put("context", JSONArray().also { rows -> value.context.forEach { row ->
                rows.put(JSONObject().put("speaker", row.speaker).put("text", row.text)
                    .put("createdAt", row.createdAt).put("after", row.after).put("quoted", row.quoted))
            } })
            .put("participants", JSONArray().also { members -> value.participants.forEach { member ->
                members.put(JSONObject().put("id", member.id).put("name", member.name).put("alias", member.alias)
                    .put("groupName", member.groupName))
            } })
            .put("extraLines", JSONArray(value.extraLines))
            .put("media", JSONArray().also { items -> value.media.forEach { item ->
                items.put(JSONObject().put("kind", item.kind).put("caption", item.caption)
                    .put("dataUri", item.dataUri).put("file", item.file))
            } }).toString()
    }

    companion object {
        const val MAX_CONTEXT = 60
        const val MAX_PARTICIPANTS = 60
        const val MAX_EXTRA_LINES = 40
        const val MAX_MEDIA = 12
        const val MAX_DATA_URI_CHARACTERS = ((2 * 1024 * 1024 + 2) / 3) * 4 + 32

        fun fromJson(text: String?): AnalysisExportContent? {
            if (text.isNullOrBlank()) return null
            return runCatching {
                val json = JSONObject(text)
                fun string(key: String, default: String = "") = json.opt(key) as? String ?: default
                val rows = json.optJSONArray("context")
                val extra = json.optJSONArray("extraLines")
                val media = json.optJSONArray("media")
                val participants = json.optJSONArray("participants")
                AnalysisExportContent(kind = string("kind", "chat"), title = string("title", "聊天分析"),
                    talker = string("talker"), alias = string("alias"), speaker = string("speaker"), createdAt = json.optLong("createdAt"),
                    zoneId = string("zoneId"), text = string("text"), quotedName = string("quotedName"),
                    quotedText = string("quotedText"), quotedType = string("quotedType"),
                    quotedUnavailable = string("quotedUnavailable"), scope = string("scope"),
                    supplement = string("supplement"), groupName = string("groupName"),
                    participants = (0 until minOf(participants?.length() ?: 0, MAX_PARTICIPANTS)).mapNotNull { index ->
                        participants?.optJSONObject(index)?.let { member ->
                            ExportIdentity(member.string("id"), member.string("name"), member.string("alias"),
                                member.string("groupName")) }
                    },
                    context = (0 until minOf(rows?.length() ?: 0, MAX_CONTEXT + 1)).mapNotNull { index ->
                        rows?.optJSONObject(index)?.let { row -> ExportEntry(row.string("speaker"), row.string("text"),
                            row.optLong("createdAt"), row.optBoolean("after"), row.string("quoted")) }
                    }, extraLines = (0 until minOf(extra?.length() ?: 0, MAX_EXTRA_LINES + 1)).mapNotNull { index ->
                        extra?.opt(index) as? String
                    }, media = (0 until minOf(media?.length() ?: 0, MAX_MEDIA + 1)).mapNotNull { index ->
                        media?.optJSONObject(index)?.let { item -> ExportMedia(item.string("kind", "image"),
                            item.string("caption"), item.opt("dataUri") as? String, item.opt("file") as? String) }
                    }).bounded()
            }.getOrNull()
        }
        private fun JSONObject.string(key: String, default: String = "") = opt(key) as? String ?: default
    }
}

/** Counts Unicode code points, including the visible truncation marker in the bound. */
internal object ExportText {
    const val MARKER = "…（已截断）"
    fun limit(text: String, max: Int, force: Boolean = false): String {
        val size = text.codePointCount(0, text.length)
        if (!force && size <= max) return text
        val marker = MARKER.take(max.coerceAtLeast(0))
        val keep = (max - marker.codePointCount(0, marker.length)).coerceAtLeast(0).coerceAtMost(size)
        return text.substring(0, text.offsetByCodePoints(0, keep)) + marker
    }
}

internal object AnalysisExportOrigin {
    fun groupUsernames(input: AnalysisInput): Set<String> = groupUsernames(AnalysisExportContent(
        talker = input.talker, speaker = input.speaker, context = input.context.map { ExportEntry(speaker = it.speaker) }))

    fun groupUsernames(content: AnalysisExportContent): Set<String> {
        if (content.kind != "chat" || !content.talker.endsWith("@chatroom")) return emptySet()
        return buildSet {
            memberId(content.speaker, content.participants)?.let(::add)
            // Stored names have already been resolved; keep their original IDs and order on re-export.
            content.participants.mapNotNull { normalizeWxid(it.id) }.forEach(::add)
            content.context.mapNotNull { memberId(it.speaker, content.participants) }.forEach(::add)
        }
    }

    private fun memberId(speaker: String, participants: List<ExportIdentity>): String? {
        val value = speaker.trim()
        if (participants.any { it.name == value && it.name != it.id }) return null
        return normalizeWxid(value)
    }

    fun enrichIdentity(content: AnalysisExportContent, speakerName: String = "", alias: String = "",
        identities: Map<String, ContactIdentity> = emptyMap(), groupName: String = "",
        memberGroupNames: Map<String, String> = emptyMap()): AnalysisExportContent {
        if (content.kind == "chat" && content.talker.endsWith("@chatroom"))
            return enrichGroupIdentity(content, speakerName, identities, groupName, memberGroupNames)
        val name = speakerName.trim()
        val shown = if (content.kind == "chat" && (content.speaker == "对方" || content.speaker.isBlank()) &&
            name.isNotEmpty()) name else content.speaker
        val replaceContext = content.kind == "chat" && !content.talker.endsWith("@chatroom") &&
            shown.isNotBlank() && shown != "对方" && shown != "我"
        val shownAlias = alias.trim().takeIf { content.alias.isBlank() && it.isNotEmpty() } ?: content.alias
        return content.copy(speaker = shown, alias = shownAlias,
            context = if (replaceContext) content.context.map { row ->
                if (row.speaker == "对方") row.copy(speaker = shown) else row
            } else content.context)
    }

    private fun enrichGroupIdentity(content: AnalysisExportContent, speakerName: String,
        identities: Map<String, ContactIdentity>, groupName: String = "",
        memberGroupNames: Map<String, String> = emptyMap()): AnalysisExportContent {
        val saved = content.participants.filter { normalizeWxid(it.id) != null }.distinctBy { it.id }.associateBy { it.id }
        fun resolved(speaker: String): String {
            val id = memberId(speaker, content.participants) ?: return speaker
            return identities[id]?.speakerName?.takeIf(String::isNotBlank)
                ?: saved[id]?.name?.takeIf(String::isNotBlank) ?: speaker
        }
        val targetId = memberId(content.speaker, content.participants)
        val target = resolved(content.speaker).let { shown ->
            if (shown == content.speaker && content.speaker != "我" &&
                (targetId != null || content.speaker == "对方" || content.speaker.isBlank()))
                speakerName.trim().takeIf { it.isNotEmpty() && it != "我" } ?: shown else shown
        }
        val members = groupUsernames(content).take(AnalysisExportContent.MAX_PARTICIPANTS).map { id ->
            val identity = identities[id]
            ExportIdentity(id, identity?.speakerName?.takeIf(String::isNotBlank)
                ?: saved[id]?.name?.takeIf(String::isNotBlank)
                ?: target.takeIf { id == targetId && it.isNotBlank() } ?: id,
                identity?.alias?.takeIf(String::isNotBlank) ?: saved[id]?.alias.orEmpty(),
                saved[id]?.groupName?.trim()?.takeIf(String::isNotEmpty)
                    ?: memberGroupNames[id]?.trim().orEmpty())
        }
        return content.copy(speaker = target, participants = members,
            groupName = content.groupName.trim().ifEmpty { groupName.trim() }, context = content.context.map { row ->
            val shown = resolved(row.speaker)
            if (shown == row.speaker) row else row.copy(speaker = shown)
        })
    }

    fun fromChat(input: AnalysisInput, images: List<String> = input.selectedImageDataUris,
        emoji: Boolean = input.imageIsEmoji, mediaNotes: List<String> = emptyList(),
        speakerName: String = "", alias: String = "",
        identities: Map<String, ContactIdentity> = emptyMap(), groupName: String = "",
        memberGroupNames: Map<String, String> = emptyMap()): AnalysisExportContent {
        val available = images.filter(String::isNotBlank)
        val media = available.mapIndexed { index, uri -> ExportMedia(if (emoji) "emoji" else "image",
            if (emoji) "表情" else "图片 ${index + 1}", dataUri = uri) }.ifEmpty {
            if (input.imageKey != null) listOf(ExportMedia("missing",
                if (emoji) "表情（原图未能保存，仅保留描述）" else "图片（原图未能保存，仅保留描述）")) else emptyList()
        }
        return enrichIdentity(AnalysisExportContent(talker = input.talker, speaker = input.speaker, createdAt = input.createdAt,
            zoneId = input.zoneId, text = input.text, quotedName = input.quoted?.displayName.orEmpty(),
            quotedText = input.quoted?.text.orEmpty(), quotedType = input.quoted?.type?.toString().orEmpty(),
            quotedUnavailable = input.quoted?.unavailableReason.orEmpty(),
            context = input.context.map { ExportEntry(it.speaker, it.text, it.createdAt, it.isAfterTarget,
                it.quoted?.text.orEmpty()) }, extraLines = mediaNotes.filter(String::isNotBlank), media = media,
            scope = input.analysisScope, supplement = input.supplement), speakerName, alias, identities,
            groupName, memberGroupNames).bounded()
    }

    fun fromMoments(post: MomentsContext, scopeLabel: String, supplement: String,
        captures: List<String?> = emptyList(), hasVideo: Boolean = post.hasVideo,
        alias: String = ""): AnalysisExportContent {
        val count = maxOf(post.totalImageCount, captures.size)
        return AnalysisExportContent(kind = "moments", title = "朋友圈分析",
            talker = post.authorUsername.ifBlank { post.talker }, alias = alias.trim(),
            speaker = post.author, createdAt = post.createdAt,
            zoneId = ZoneId.systemDefault().id, text = post.text.ifBlank { if (hasVideo) "[视频]" else "" },
            extraLines = buildList {
                if (hasVideo && post.text.isNotBlank()) add("[视频]")
                val labels = post.interactions.likeLabels
                if (labels.isNotEmpty()) add("点赞：${labels.joinToString("、")}")
                else post.interactions.likeCount?.takeIf { it > 0 }?.let { add("点赞 $it 人") }
                post.interactions.visibility?.label?.takeIf(String::isNotBlank)?.let { add("可见范围：$it") }
                if (post.commentEntries.isNotEmpty()) post.commentEntries.forEach {
                    add(if (it.kind == MomentsCommentKind.IMAGE) "评论：[图片评论]" else "评论：${it.text}")
                } else post.comments.forEach { add("评论：$it") }
            }, media = (0 until count).map { index ->
                val caption = if (index < post.imageCount) "配图 ${index + 1}" else "评论图片 ${index - post.imageCount + 1}"
                val uri = captures.getOrNull(index)?.takeIf(String::isNotBlank)
                ExportMedia(if (uri == null) "missing" else "image",
                    if (uri == null) "$caption（原图未能保存，仅保留描述）" else caption, dataUri = uri)
            }, scope = scopeLabel, supplement = supplement).bounded()
    }
}
