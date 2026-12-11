package dev.jev.wechatmood.core

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Bounded memory tail plus a bounded queue drained by one process-wide file writer. */
class DiagnosticJournal(private val file: File, private val limit: Int = 128 * 1024,
    private val maxFiles: Int = 5, maxTotalBytes: Long = 5L * 1024 * 1024,
    private val maxPendingBytes: Int = 256 * 1024,
    private val dispatch: (() -> Unit) -> Unit = { writer.execute(it) }) {
    private val segmentBytes = maxTotalBytes / maxFiles.coerceAtLeast(1)
    @Volatile var diskFailure: String? = null
        private set
    @Volatile var droppedLines = 0L
        private set
    @Volatile internal var bytesWritten = 0L
        private set
    @Volatile internal var appendOperations = 0L
        private set
    private val memory = CharArray(limit)
    private var memoryStart = 0
    private var memoryChars = 0
    private val pending = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private var scheduled = false

    init {
        require(limit > 0 && maxFiles > 0 && segmentBytes > 0 && maxPendingBytes > 0)
        runCatching {
            // Import only a bounded tail of each shard, oldest first. No disk reads on append/read.
            for (index in maxFiles - 1 downTo 0) {
                val source = shard(index)
                if (!source.exists()) continue
                RandomAccessFile(source, "r").use {
                    val count = minOf(it.length(), limit.toLong() * 4).toInt()
                    val bytes = ByteArray(count)
                    it.seek(it.length() - count)
                    it.readFully(bytes)
                    remember(utf8Tail(bytes, count).toString(Charsets.UTF_8))
                }
            }
        }.onFailure { diskFailure = it.javaClass.simpleName }
    }

    @Synchronized fun append(text: String) {
        if (text.isEmpty()) return
        remember(text)
        val bytes = utf8Tail(text.toByteArray(Charsets.UTF_8), minOf(segmentBytes, maxPendingBytes.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        while (pendingBytes + bytes.size > maxPendingBytes && pending.isNotEmpty()) {
            pendingBytes -= pending.removeFirst().size
            droppedLines++
        }
        pending.addLast(bytes)
        pendingBytes += bytes.size
        if (!scheduled) {
            scheduled = true
            runCatching { dispatch(::drain) }.onFailure {
                scheduled = false
                diskFailure = it.javaClass.simpleName
            }
        }
    }

    private fun remember(text: String) {
        for (index in (text.length - limit).coerceAtLeast(0) until text.length) {
            if (memoryChars < limit) {
                memory[(memoryStart + memoryChars) % limit] = text[index]
                memoryChars++
            } else {
                memory[memoryStart] = text[index]
                memoryStart = (memoryStart + 1) % limit
            }
        }
    }

    @Synchronized fun read(): String = buildString(memoryChars) {
        val first = minOf(memoryChars, limit - memoryStart)
        append(memory, memoryStart, first)
        append(memory, 0, memoryChars - first)
    }

    private fun drain() {
        while (true) {
            val batch = synchronized(this) {
                if (pending.isEmpty()) { scheduled = false; return }
                pending.toList().also { pending.clear(); pendingBytes = 0 }
            }
            runCatching {
                cleanup()
                for (bytes in batch) {
                    if (file.length() + bytes.size > segmentBytes) rotate()
                    // Only new bytes are written. Rotation renames files, never copies the window.
                    file.appendBytes(bytes)
                    bytesWritten += bytes.size
                    appendOperations++
                }
                diskFailure = null
            }.onFailure { error ->
                diskFailure = error.javaClass.simpleName
                synchronized(this) { droppedLines += batch.size }
            }
        }
    }

    private fun shard(index: Int) = if (index == 0) file else File(file.parentFile, "${file.name}.$index")

    private fun delete(source: File) {
        if (source.exists() && !source.delete()) throw IOException("Log shard cleanup failed")
    }

    private fun cleanup() {
        file.parentFile?.listFiles()?.filter { candidate ->
            candidate.name.startsWith("${file.name}.") &&
                candidate.name.removePrefix("${file.name}.").toIntOrNull()?.let { it >= maxFiles } == true
        }?.forEach(::delete)
        // An old file or a reduced budget may exceed the new shard cap. Its tail is in memory.
        for (index in 0 until maxFiles) if (shard(index).length() > segmentBytes) delete(shard(index))
    }

    private fun rotate() {
        delete(shard(maxFiles - 1))
        for (index in maxFiles - 2 downTo 0) {
            val source = shard(index)
            if (source.exists() && !source.renameTo(shard(index + 1))) throw IOException("Log rotation failed")
        }
    }

    /** Tests can await durability; ordinary appends and exports never wait. */
    internal fun flush() {
        val done = CountDownLatch(1)
        dispatch { done.countDown() }
        check(done.await(10, TimeUnit.SECONDS)) { "Log writer did not finish" }
    }

    private fun utf8Tail(bytes: ByteArray, size: Int): ByteArray {
        var start = (bytes.size - size).coerceAtLeast(0)
        while (start < bytes.size && (bytes[start].toInt() and 0xc0) == 0x80) start++
        return bytes.copyOfRange(start, bytes.size)
    }

    private companion object {
        val writer = Executors.newSingleThreadExecutor { task -> Thread(task, "yanwai-log-writer").apply { isDaemon = true } }
    }
}
