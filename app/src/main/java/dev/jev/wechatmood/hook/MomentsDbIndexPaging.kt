package dev.jev.wechatmood.hook

/** Small, testable paging state machine used while reading each SnsInfo database handle. */
internal object MomentsDbIndexPaging {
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
