package dev.jev.wechatmood.ui

/** Builds a plain-text export for one selected contact, with an explicit general-style fallback note. */
object ArchiveContactExport {
    fun text(contact: ArchiveContact, generalStyle: String): String = buildString {
        appendLine("言外 · 联系人档案")
        appendLine("联系人：${contact.displayName}")
        contact.rawName.takeIf { it.isNotBlank() && it != contact.displayName }?.let { appendLine("原名：$it") }
        contact.wxid.takeIf { it.isNotBlank() && it != contact.displayName }?.let { appendLine("微信号：$it") }
        appendLine()
        appendLine("档案")
        if (contact.facts.isEmpty()) appendLine("（暂无档案记录）")
        contact.facts.forEachIndexed { index, fact ->
            appendLine("${index + 1}. ${fact.topic.ifBlank { "档案" }}：${fact.text}")
        }
        appendLine()
        appendLine("口吻")
        when {
            contact.personalStyle.isNotBlank() -> {
                appendLine("专属口吻：")
                appendLine(contact.personalStyle.trim())
            }
            generalStyle.isNotBlank() -> {
                appendLine("该联系人没有单独设置口吻，以下为通用口吻兜底：")
                appendLine(generalStyle.trim())
            }
            else -> appendLine("该联系人没有单独设置口吻，当前也没有可用的通用口吻兜底。")
        }
    }.trimEnd()
}
