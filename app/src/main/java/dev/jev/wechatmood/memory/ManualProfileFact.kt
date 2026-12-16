package dev.jev.wechatmood.memory

import java.util.UUID

/** User facts live in the fact book, independently of the free-form contact background. */
internal object ManualProfileFact {
    const val MAX_TOPIC_CHARS = 32

    fun add(book: MemoryBook, entryId: String, topic: String, text: String, important: Boolean, longTerm: Boolean,
        now: Long = System.currentTimeMillis()): MemoryFact {
        require(runCatching { UUID.fromString(entryId).toString() == entryId }.getOrDefault(false)) { "新增事实标识无效" }
        val title = topic.trim()
        val content = text.trim()
        require(title.length in 1..MAX_TOPIC_CHARS && !title.any(Char::isISOControl)) { "主题需为 1～$MAX_TOPIC_CHARS 字" }
        require(content.length in 1..FactEdit.MAX_CHARS && !content.any(Char::isISOControl)) { "事实需为 1～${FactEdit.MAX_CHARS} 字，且不含换行或控制字符" }
        val fact = MemoryFact(title, content, "", "用户录入", 0, now, manual = true, support = 0,
            important = important, longTerm = longTerm, entryId = entryId)
        book.facts[fact.key]?.let { saved ->
            check(saved.entryId == entryId && saved.topic == title && saved.text == content &&
                saved.important == important && saved.longTerm == longTerm) { "这条新增事实已保存且有变化，请重新查看" }
            return saved // A retried Binder request must not duplicate an already saved entry.
        }
        check(fact.key !in book.retired) { "这条新增事实已删除，请重新新增" }
        book.facts[fact.key] = fact
        return fact
    }
}
