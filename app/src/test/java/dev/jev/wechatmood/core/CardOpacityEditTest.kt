package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class CardOpacityEditTest {
    @Test fun zeroCommitsAndRemainsTheSavedRollbackValue() {
        val commits = mutableListOf<Int>()
        val previews = mutableListOf<Int>()
        var accepted = true
        val edit = CardOpacityEdit(88, { commits += it; accepted }, previews::add, {})
        edit.start(); (87 downTo 0).forEach(edit::change); edit.finish(); edit.finish()
        assertEquals(listOf(0), commits)
        assertEquals(0, edit.saved)
        accepted = false
        edit.change(1)
        assertEquals(0, edit.saved)
        assertEquals(0, edit.value)
        assertEquals(0, previews.last())
        assertEquals(0, CardOpacityEdit(0, { true }, {}, {}).saved)
    }

    @Test fun fortyDragChangesCommitOnlyFinalValueOnce() {
        val commits = mutableListOf<Int>()
        val previews = mutableListOf<Int>()
        val results = mutableListOf<Boolean>()
        val edit = CardOpacityEdit(60, { commits.add(it); true }, previews::add, results::add)
        edit.start()
        (61..100).forEach(edit::change)
        assertTrue(commits.isEmpty())
        assertEquals((61..100).toList(), previews)
        edit.finish()
        edit.finish() // A later page/lifecycle stop cannot submit twice.
        assertEquals(listOf(100), commits)
        assertEquals(listOf(true), results)
        assertEquals(100, edit.saved)
    }

    @Test fun failedCommitRollsBackToLastSuccessfulValue() {
        var accepted = true
        val previews = mutableListOf<Int>()
        val results = mutableListOf<Boolean>()
        val edit = CardOpacityEdit(88, { accepted }, previews::add, results::add)
        edit.start(); edit.change(92); edit.finish()
        accepted = false
        edit.start(); (93..100).forEach(edit::change); edit.finish()
        assertEquals(92, edit.saved)
        assertEquals(92, edit.value)
        assertEquals(92, previews.last())
        assertEquals(listOf(true, false), results)
    }

    @Test fun unchangedGestureSkipsWriteAndNonTouchStepsCommit() {
        val commits = mutableListOf<Int>()
        val edit = CardOpacityEdit(88, { commits.add(it); true }, {}, {})
        edit.start(); edit.change(90); edit.change(88); edit.finish()
        assertTrue(commits.isEmpty())
        edit.change(89)
        assertEquals(listOf(89), commits)
    }

    @Test fun failedWriterExceptionRestoresPreview() {
        var preview = 0
        val edit = CardOpacityEdit(88, { error("disk failed") }, { preview = it }, { assertFalse(it) })
        edit.start(); edit.change(100); edit.finish()
        assertEquals(88, preview)
    }
}
