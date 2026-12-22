package dev.jev.wechatmood.hook

/** 8.0.78 wire sysmsg and stored revoke/pat encodings, independent of Android and contact lookup. */
internal object SystemNoticeText {
    private val revokeTypes = setOf(268445456, 268445458, 285222674)
    private val patTypes = setOf(889192497, 922746929)
    private val systemTypes = setOf(10000, 10002)
    private val parameter = Regex("\\$\\{([^\\}]+)\\}")
    private val statusIcon = Regex("\\$[\\[\\{][^\\}\\]]+@textstatusicon[\\}\\]]")
    private val revokeMarker = Regex("<sysmsg\\s+[^>]*type\\s*=\\s*['\"](?:revokemsg|revokemsgcontent)['\"]")
    private val patMarker = Regex("<sysmsg\\s+[^>]*type\\s*=\\s*['\"]pat['\"]|<patMsg(?:\\s|>)")

    fun supports(type: Int): Boolean = type in revokeTypes || type in patTypes || type in systemTypes

    fun descriptiveText(type: Int, content: String): String? {
        if (!supports(type)) return null
        val fallback = when {
            type in revokeTypes -> "[撤回了一条消息]"
            type in patTypes -> "[拍一拍]"
            else -> null
        }
        if (content.length > 65_536) return fallback
        val raw = content.trim()
        if (!raw.startsWith('<')) {
            val text = DescriptiveText.clean(raw) ?: return fallback
            return when {
                type in patTypes && "拍了拍" in text || type in systemTypes && "拍了拍" in text -> patLine(text)
                type in revokeTypes || type in systemTypes && "撤回了一条消息" in text ->
                    if ("撤回" in text) revokeLine(text, null) else fallback
                else -> fallback
            }
        }
        val root = MessageXml.parse(raw) ?: return fallback ?: when {
            revokeMarker.containsMatchIn(raw) -> "[撤回了一条消息]"
            patMarker.containsMatchIn(raw) -> "[拍一拍]"
            else -> null
        }
        if (root.name == "sysmsg") return when (root.attributes["type"]) {
            "revokemsg" -> {
                val revoke = root.child("revokemsg")
                revokeLine(revoke?.child("replacemsg")?.value(),
                    revoke?.child("msgtype")?.value() ?: revoke?.child("type")?.value())
            }
            "revokemsgcontent" -> {
                val revoke = root.child("revokemsgcontent")
                revokeLine(revoke?.child("text")?.value() ?: revoke?.at("link", "stringContent")?.value(),
                    revoke?.at("link", "reEditType")?.value())
            }
            "invokeMessage" -> {
                val revoke = root.child("invokeMessage")
                val text = revoke?.child("text")?.value()
                if (type in revokeTypes || text?.contains("撤回了一条消息") == true)
                    revokeLine(text, revoke?.child("type")?.value()) else null
            }
            "pat" -> root.child("pat")?.let { pat(it, "fromusername", "pattedusername") } ?: "[拍一拍]"
            else -> fallback
        }
        val pat = when (root.name) {
            "patMsg" -> root
            "msg" -> root.child("appmsg")?.takeIf { it.child("type")?.value()?.trim() == "62" }?.child("patMsg")
            else -> null
        } ?: return fallback
        val records = pat.child("records")?.children?.filter { it.name == "record" }.orEmpty()
        return records.map { pat(it, "fromUser", "pattedUser").removePrefix("[拍一拍] ") }
            .filter { it != "[拍一拍]" }.takeIf { it.isNotEmpty() }?.joinToString("；")?.let(::patLine) ?: "[拍一拍]"
    }

    private fun revokeLine(raw: String?, rawType: String?): String {
        val text = DescriptiveText.clean(raw) ?: return "[撤回了一条消息]"
        val original = when (rawType?.trim()?.toIntOrNull()) {
            1 -> "文字"
            3 -> "图片"
            34 -> "语音"
            42 -> "名片"
            43, 62 -> "视频"
            47 -> "表情"
            48 -> "位置"
            49, 822083633 -> "卡片消息"
            50 -> "音视频通话"
            else -> null
        }
        val suffix = original?.let { "（原为$it）" }.orEmpty()
        return DescriptiveText.bound("[撤回] ${text.removePrefix("[撤回] ")}", 120 - suffix.length) + suffix
    }

    private fun pat(record: MessageXml.Node, fromField: String, targetField: String): String {
        val from = DescriptiveText.clean(record.child(fromField)?.value())
        val target = DescriptiveText.clean(record.child(targetField)?.value())
        val template = sequenceOf("template", "templete", "text", "exposed")
            .mapNotNull { record.child(it)?.value()?.takeIf(String::isNotBlank) }.firstOrNull()
        val text = template?.replace(statusIcon) { match ->
            val key = match.value.substring(2).substringBefore("@textstatusicon")
            "${'$'}{$key}"
        }?.replace(parameter) { match ->
            when (val key = match.groupValues[1]) {
                "fromusername", "fromUser" -> from.orEmpty()
                "pattedusername", "pattedUser" -> target.orEmpty()
                else -> key
            }
        }?.replace("%1${'$'}s", target.orEmpty())?.replace("%2${'$'}s", "")?.let(DescriptiveText::clean)
        return patLine(when {
            text == null || text == "拍了拍" -> if (from != null && target != null) "$from 拍了拍 $target" else text
            from != null && target != null && text.contains("拍了拍") -> {
                val suffix = text.substringAfter("拍了拍").trim().trim('"', '\'', '“', '”')
                val tail = suffix.removePrefix(target).trim()
                "$from 拍了拍 $target${tail.takeIf(String::isNotEmpty)?.let { " $it" }.orEmpty()}"
            }
            else -> text
        })
    }

    private fun patLine(raw: String?): String {
        val text = DescriptiveText.clean(raw) ?: return "[拍一拍]"
        return DescriptiveText.bound("[拍一拍] ${text.removePrefix("[拍一拍] ")}", 80)
    }
}
