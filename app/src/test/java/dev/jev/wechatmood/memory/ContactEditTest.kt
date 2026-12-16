package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ContactEditTest {
    private fun fact(id: Long, topic: String = "饮食") =
        MemoryFact(topic, "原记录$id", "原话$id", "群成员 · $id", id, id * 100)

    @Test fun styleEditsKeepOriginalOnConflictOrOverflowAndAccept600Characters() {
        val row = JSONObject().put("ownStyle", "第1行\n第2行").put("ownSamples", JSONArray(listOf("本人原话")))
        val original = row.toString()
        assertThrows(IllegalStateException::class.java) { MemoryStorage.editStyle(row, "旧口吻", "草稿") }
        assertThrows(IllegalArgumentException::class.java) { MemoryStorage.editStyle(row, "第1行\n第2行", "字".repeat(601)) }
        assertEquals(original, row.toString())
        val full = "字".repeat(599) + "。"
        assertEquals(full, MemoryStorage.editStyle(row, "第1行\n第2行", full))
        assertEquals(full, row.getString("ownStyle"))
        assertEquals("本人原话", row.getJSONArray("ownSamples").getString(0))
    }

    @Test fun singleSaveProtectsEditedFactAndKeepsOtherDraftsOffDisk() {
        val a = fact(1)
        val b = fact(2)
        val book = MemoryBook(mutableMapOf(a.key to a, b.key to b))
        val drafts = listOf(FactEdit(a, "少放糖"), FactEdit(b, "不吃辣"))
        assertTrue(book.correct(drafts.take(1)))
        val restored = MemoryBook.read(book.json())
        restored.apply(listOf(MemoryChange(a.copy(text = "自动改写", messageId = 3, time = 300)),
            MemoryChange(a.copy(messageId = 4, time = 400), remove = true)), listOf(3, 4))
        assertEquals("少放糖", restored.facts[a.key]?.text)
        assertTrue(restored.facts[a.key]?.manual == true)
        assertEquals("原记录1", restored.facts[a.key]?.versions?.first()?.text)
        assertEquals(b, restored.facts[b.key])
    }

    @Test fun saveAllRejectsStaleOrInvalidEditsWithoutPartialWrites() {
        val a = fact(1)
        val b = fact(2)
        val latest = b.copy(text = "刚刚整理出的内容")
        val book = MemoryBook(mutableMapOf(a.key to a, b.key to latest))
        val original = book.json()
        assertFalse(book.correct(listOf(FactEdit(a, "改动一"), FactEdit(b, "改动二"))))
        assertEquals(original, book.json())
        for (invalid in listOf("   ", "字".repeat(121))) {
            assertThrows(IllegalArgumentException::class.java) {
                book.correct(listOf(FactEdit(a, "改动一"), FactEdit(latest, invalid)))
            }
            assertEquals(original, book.json())
        }
        val edits = listOf(FactEdit(a, "改动一"), FactEdit(latest, "改动二"))
        assertTrue(book.correct(edits.map { FactEdit.read(JSONObject(it.json().toString())) }))
        assertEquals(listOf("改动一", "改动二"), listOf(book.facts[a.key]?.text, book.facts[b.key]?.text))
        assertTrue(book.facts.values.all { it.manual && it.versions.size == 2 })
    }

    @Test fun deleteRetiresOnlyTheConfirmedFactAndPreservesOtherTopics() {
        val a = fact(1)
        val b = fact(2)
        val book = MemoryBook(mutableMapOf(a.key to a, b.key to b))
        val deletion = FactEdit.read(JSONObject(FactEdit(a, null).json().toString()))
        assertEquals(a, book.facts[a.key])
        assertTrue(book.correct(listOf(deletion)))
        val restored = MemoryBook.read(book.json())
        restored.apply(listOf(MemoryChange(a)), listOf(a.messageId))
        assertEquals(mapOf(b.key to b), restored.facts)
        assertTrue(a.key in restored.retired)
    }
}
