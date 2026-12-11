package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.AnalysisCacheKey

/** Explicitly saved editor text, independent of the last generated reply's evidence. */
class ReplyInstructionDraft(account: String?, talker: String, read: (String) -> String?,
    private val write: (String, String?) -> Boolean) {
    private val key = storageKey(account, talker)
    private var savedText = key?.let(read).orEmpty()
    var text = savedText
    val hasChanges: Boolean get() = text != savedText
    val hasContent: Boolean get() = text.isNotEmpty() || savedText.isNotEmpty()

    fun save() {
        val target = checkNotNull(key) { "账号或联系人尚未确认，请重新打开面板" }
        require(text.length <= MAX_LENGTH) { "本次补充最多 $MAX_LENGTH 字" }
        check(write(target, text)) { "写入本地存储失败，请重试" }
        savedText = text
    }

    fun clear() {
        key?.let { check(write(it, null)) { "删除本地存储失败，请重试" } }
        savedText = ""
        text = ""
    }

    companion object {
        const val MAX_LENGTH = 2000

        fun storageKey(account: String?, talker: String): String? {
            if (account == null || !account.matches(Regex("[0-9a-f]{64}")) ||
                !talker.matches(Regex("[A-Za-z0-9_@.\\-]{1,256}"))) return null
            return "reply_instruction_" + AnalysisCacheKey.digest(account, talker)
        }
    }
}
