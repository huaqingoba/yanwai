package dev.jev.wechatmood.hook

/** Small, testable paging state machine used while reading each SnsInfo database handle. */
internal object MomentsDbIndexPaging {
    const val MAX_ROWS_PER_RUN = 60_000
    const val PAGE_SIZE = 2_000
    const val TIMEOUT_MS = 60_000L

    data class Key(val createTimeSeconds: Long, val snsId: String)

    enum class Stop { EXHAUSTED, ROW_LIMIT, TIMEOUT, FAILED, CANCELLED, STALLED }

    data class Chunk(
        val scanned: Int,
        val after: Key?,
        val readable: Boolean,
        val stop: Stop,
    ) {
        val truncated: Boolean get() = stop != Stop.EXHAUSTED
        val canContinue: Boolean
            get() = scanned > 0 && after != null && stop in setOf(Stop.ROW_LIMIT, Stop.TIMEOUT, Stop.FAILED)
    }

    /** Streams each row into its owner; neither pages nor their original BLOBs are retained. */
    fun <T> readKeysetChunk(
        after: Key? = null,
        maxRows: Int = MAX_ROWS_PER_RUN,
        pageSize: Int = PAGE_SIZE,
        deadlineReached: () -> Boolean,
        cancelled: () -> Boolean = { false },
        keyOf: (T) -> Key,
        onRow: (T) -> Unit,
        readPage: (after: Key?, limit: Int, consume: (T) -> Boolean) -> Unit,
        onPageFailure: (after: Key?, error: Exception) -> Unit = { _, _ -> },
    ): Chunk {
        require(maxRows > 0)
        require(pageSize > 0)
        var scanned = 0
        var key = after
        var readable = false
        fun result(stop: Stop) = Chunk(scanned, key, readable, stop)
        while (scanned < maxRows) {
            if (cancelled()) return result(Stop.CANCELLED)
            if (deadlineReached()) return result(Stop.TIMEOUT)
            val previousKey = key
            val limit = minOf(pageSize, maxRows - scanned)
            var pageRows = 0
            var interrupted: Stop? = null
            try {
                readPage(key, limit) { row ->
                    interrupted = when {
                        cancelled() -> Stop.CANCELLED
                        deadlineReached() -> Stop.TIMEOUT
                        else -> null
                    }
                    if (interrupted != null) false else {
                        onRow(row)
                        key = keyOf(row)
                        pageRows++
                        scanned++
                        readable = true
                        true
                    }
                }
                readable = true
            } catch (error: Exception) {
                onPageFailure(key, error)
                return result(Stop.FAILED)
            }
            interrupted?.let { return result(it) }
            if (pageRows < limit) return result(Stop.EXHAUSTED)
            if (key == previousKey) return result(Stop.STALLED)
        }
        return result(Stop.ROW_LIMIT)
    }

    internal data class Result<T>(
        val rows: List<T>,
        val scanned: Int,
        val readable: Boolean,
        val truncated: Boolean,
    )

    fun <T> readHandle(
        scannedBefore: Int,
        maxRows: Int,
        pageSize: Int,
        deadlineReached: () -> Boolean,
        readPage: (offset: Int, limit: Int) -> List<T>,
        onPageFailure: (offset: Int, error: Exception) -> Unit = { _, _ -> },
    ): Result<T> {
        require(scannedBefore >= 0)
        require(maxRows > 0)
        require(pageSize > 0)

        val rows = ArrayList<T>()
        var scanned = scannedBefore
        var offset = 0
        var readable = false
        var truncated = false
        while (scanned < maxRows && !deadlineReached()) {
            val limit = minOf(pageSize, maxRows - scanned)
            try {
                val page = readPage(offset, limit)
                readable = true
                rows += page
                scanned += page.size
                if (page.size < limit) break
                offset += page.size
            } catch (error: Exception) {
                onPageFailure(offset, error)
                truncated = true
                break
            }
        }
        if (deadlineReached() || scanned >= maxRows) truncated = true
        return Result(rows, scanned, readable, truncated)
    }
}
