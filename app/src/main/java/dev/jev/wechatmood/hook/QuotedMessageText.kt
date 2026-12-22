package dev.jev.wechatmood.hook

/** A description of the referenced media, never its opaque payload or inferred image/voice contents. */
internal object QuotedMessageText {
    fun describe(type: Int?, content: String?): String? = when (type) {
        3 -> "[图片]"
        34 -> "[语音]"
        43 -> "[视频]"
        62 -> "[短视频]"
        47 -> "[表情]"
        50 -> "[音视频通话]"
        42 -> {
            val root = content?.let(MessageXml::parse)?.takeIf { it.name == "msg" }
            DescriptiveText.label("[名片]", root?.attributes?.get("nickname"))
        }
        48 -> {
            val root = content?.let(MessageXml::parse)
            val location = if (root?.name == "location") root else root?.takeIf { it.name == "msg" }?.child("location")
            val poi = DescriptiveText.clean(location?.attributes?.get("poiname"))?.takeUnless { it == "[位置]" }
            DescriptiveText.label("[位置]", poi ?: location?.attributes?.get("label"))
        }
        5 -> appLabel(content, "[链接]")
        6 -> appLabel(content, "[文件]")
        33, 36 -> appLabel(content, "[小程序]")
        49, 822083633 -> {
            val root = content?.let(MessageXml::parse)
            val app = if (root?.name == "appmsg") root else root?.takeIf { it.name == "msg" }?.child("appmsg")
            val label = when (app?.child("type")?.value()?.trim()?.toIntOrNull()) {
                5 -> "[链接]"
                6 -> "[文件]"
                33, 36 -> "[小程序]"
                57 -> "[引用消息]"
                else -> "[卡片消息]"
            }
            DescriptiveText.label(label, app?.child("title")?.value())
        }
        null, 1 -> null
        else -> "[非文本消息]"
    }

    private fun appLabel(content: String?, label: String): String {
        val root = content?.let(MessageXml::parse)
        val app = if (root?.name == "appmsg") root else root?.takeIf { it.name == "msg" }?.child("appmsg")
        return DescriptiveText.label(label, app?.child("title")?.value())
    }
}
