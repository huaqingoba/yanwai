package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsExportHistoryTest {
    @Test fun recordsAndReadsExportMetadataUnderSnsId() {
        val store = MemoryStore()
        val history = MomentsExportHistory(store) { 1_798_000_000_000L }
        val directory = "/storage/emulated/0/Download/言外/吴霞/帖子"

        assertTrue(history.record("sns-1", directory, 3))
        assertEquals(setOf("sns-1"), store.values.keys)
        assertEquals(MomentsExportHistoryEntry(1_798_000_000_000L, directory, 3), history.get("sns-1"))
        assertTrue(history.isExported("sns-1"))
        assertTrue(store.values.getValue("sns-1").contains("\"lastExportedAt\""))
    }

    @Test fun unexportedSelectionReturnsOnlyMomentsWithoutHistory() {
        val history = MomentsExportHistory(MemoryStore()) { 100L }
        val first = moment("sns-1")
        val second = moment("sns-2")
        val blank = moment("")
        history.record(first.snsId, "/export/first", 2)

        assertEquals(listOf(second, blank), history.unexported(listOf(first, second, blank)))
        assertFalse(history.record("", "/export/blank", 0))
        assertNull(history.get(""))
        assertEquals("yanwai_export_history", MomentsExportHistory.PREFERENCES_NAME)
    }

    @Test fun canonicalWritesAreReadableFromBothSnsIdForms() {
        val store = MemoryStore()
        val history = MomentsExportHistory(store) { 123L }
        assertTrue(history.record(" sns_table_-42 ", "/export/42", 3))
        assertEquals(setOf("-42"), store.values.keys)
        assertEquals(history.get("-42"), history.get("sns_table_-42"))
        assertTrue(history.isExported(moment("sns_table_-42")))
        assertTrue(history.unexported(listOf(moment("-42"), moment("sns_table_-42"))).isEmpty())
        assertFalse(history.record("sns_table_", "/export/blank", 0))
        assertNull(history.get(" sns_table_ "))
    }

    @Test fun legacyPrefixedKeysRemainReadableAndCanonicalEntriesTakePrecedence() {
        val store = MemoryStore()
        val history = MomentsExportHistory(store) { 123L }
        store.put("sns_table_-42", """{"lastExportedAt":1,"directory":"/legacy","mediaCount":2}""")
        assertEquals("/legacy", history.get("-42")?.directory)
        assertEquals("/legacy", history.get("sns_table_-42")?.directory)
        history.record("-42", "/canonical", 3)
        assertEquals("/canonical", history.get("sns_table_-42")?.directory)
    }

    @Test fun corruptCanonicalEntryCanFallBackToLegacyMetadata() {
        val store = MemoryStore()
        store.put("42", "invalid json")
        store.put("sns_table_42", """{"lastExportedAt":1,"directory":"/legacy","mediaCount":2}""")
        assertEquals("/legacy", MomentsExportHistory(store).get("42")?.directory)
    }

    private fun moment(snsId: String) = SavedMoment(snsId, MomentsAuthor("wxid", "昵称"), 1L, "正文", false)

    private class MemoryStore : MomentsExportHistory.Store {
        val values = LinkedHashMap<String, String>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String) { values[key] = value }
    }
}
