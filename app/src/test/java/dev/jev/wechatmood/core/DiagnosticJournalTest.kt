package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DiagnosticJournalTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun overflowCreatesShardsAndDeletesOldestWithinTotalBudget() {
        val file = File(temp.root, "log")
        val journal = DiagnosticJournal(file, maxFiles = 3, maxTotalBytes = 120)
        val lines = (0..9).map { "record-${it.toString().padStart(2, '0')} 中文\n" }
        lines.forEach(journal::append)
        journal.flush()
        val files = temp.root.listFiles()!!.sortedBy { it.name }
        assertEquals(listOf("log", "log.1", "log.2"), files.map { it.name })
        assertTrue(files.all { it.length() <= 40 })
        assertTrue(files.sumOf { it.length() } <= 120)
        assertTrue(file.readText().contains("record-09"))
        assertFalse(files.joinToString { it.readText() }.contains("record-00"))
        val disk = listOf("log.2", "log.1", "log").joinToString("") { File(temp.root, it).readText() }
        assertEquals(disk, DiagnosticJournal(file, maxFiles = 3, maxTotalBytes = 120).read())
    }

    @Test fun appendWritesOnlyNewBytesRegardlessOfExistingFileSize() {
        val small = File(temp.root, "small.log").apply { writeText("a".repeat(10)) }
        val large = File(temp.root, "large.log").apply { writeText("a".repeat(900_000)) }
        for (file in listOf(small, large)) {
            val before = file.length()
            val journal = DiagnosticJournal(file)
            repeat(100) { journal.append("中文\n") }
            journal.flush()
            assertEquals(700L, journal.bytesWritten)
            assertEquals(100L, journal.appendOperations)
            assertEquals(before + 700L, file.length())
        }
    }

    @Test fun callerQueuesWithoutDiskIoAndExportIncludesPendingRecords() {
        val tasks = mutableListOf<() -> Unit>()
        val file = File(temp.root, "log")
        val journal = DiagnosticJournal(file, dispatch = { tasks += it })
        repeat(20) { journal.append("line-$it\n") }
        assertFalse(file.exists())
        assertEquals(1, tasks.size)
        assertTrue(journal.read().endsWith("line-19\n"))
        tasks.removeAt(0).invoke()
        assertEquals(journal.read(), file.readText())
    }

    @Test fun boundedQueueKeepsLatestAndCountsDroppedRecords() {
        val tasks = mutableListOf<() -> Unit>()
        val file = File(temp.root, "log")
        val journal = DiagnosticJournal(file, maxPendingBytes = 20, dispatch = { tasks += it })
        repeat(10) { journal.append("line-$it\n") }
        assertTrue(journal.droppedLines > 0)
        assertTrue(journal.read().contains("line-0"))
        tasks.removeAt(0).invoke()
        assertTrue(file.length() <= 20)
        assertTrue(file.readText().endsWith("line-9\n"))
    }

    @Test fun failedWriteKeepsMemoryAndLaterAppendRecoversWithoutRewritingWindow() {
        val parent = File(temp.root, "parent").apply { writeText("blocks directory") }
        val file = File(parent, "log")
        val journal = DiagnosticJournal(file)
        journal.append("failed evidence\n")
        journal.flush()
        assertNotNull(journal.diskFailure)
        assertTrue(journal.read().contains("failed evidence"))
        assertTrue(parent.delete()); assertTrue(parent.mkdir())
        journal.append("recovered\n")
        journal.flush()
        assertNull(journal.diskFailure)
        assertEquals("recovered\n", file.readText())
        assertEquals("failed evidence\nrecovered\n", journal.read())
    }

    @Test fun concurrentAppendersRetainCompleteRecordsAndPerWriterOrder() {
        val file = File(temp.root, "log")
        val journal = DiagnosticJournal(file)
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(4) { writer -> pool.submit { repeat(100) { journal.append("$writer:$it\n") } } }
        } finally {
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
        journal.flush()
        val lines = file.readLines()
        assertEquals(400, lines.size)
        repeat(4) { writer -> assertEquals((0..99).toList(), lines.filter { it.startsWith("$writer:") }.map { it.substringAfter(':').toInt() }) }
    }

    @Test fun budgetReductionCleansExcessShardsAndOversizedUtf8EntriesStayValid() {
        val file = File(temp.root, "log")
        file.writeText("old".repeat(100))
        File(temp.root, "log.4").writeText("old shard")
        val journal = DiagnosticJournal(file, maxFiles = 2, maxTotalBytes = 40)
        journal.append("中文😀".repeat(20) + "\n")
        journal.flush()
        assertFalse(File(temp.root, "log.4").exists())
        assertTrue(temp.root.listFiles()!!.sumOf { it.length() } <= 40)
        assertFalse(file.readText().contains('\uFFFD'))
        assertTrue(file.readText().endsWith("\n"))
    }
}
