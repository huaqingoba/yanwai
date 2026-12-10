package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class BatchCheckpoint(val lastBatchUpTo: Long, val lastBatchAt: Long,
    val batches: Int, val totalBatches: Int, val messages: Int) {
    fun fresh(now: Long) = lastBatchUpTo > 0 && lastBatchAt > 0 && now >= lastBatchAt &&
        now - lastBatchAt < 24 * 60 * 60_000L

    fun json() = JSONObject().put("lastBatchUpTo", lastBatchUpTo).put("lastBatchAt", lastBatchAt)
        .put("batches", batches).put("totalBatches", totalBatches).put("messages", messages)

    companion object {
        fun read(data: JSONObject) = BatchCheckpoint(data.getLong("lastBatchUpTo"), data.getLong("lastBatchAt"),
            data.getInt("batches"), data.getInt("totalBatches"), data.getInt("messages"))
    }
}

/** Only ID boundaries survive between windows. The ordinary manual queue holds the current window's text. */
internal data class FullTidy(val windows: List<TidyWindow>, val after: Long, val reserved: Set<Long>,
    val runId: String = UUID.randomUUID().toString()) {
    fun selection(queue: ConversationQueue, history: List<ContactSample>): ManualTidy? {
        val window = windows.first()
        fun eligible(id: Long) = id > after && id <= window.upTo && id !in reserved
        val frozen = queue.flush(0, reserved)
        val work = ManualTidy.select(frozen.copy(manualIds = frozen.manualIds.filterTo(linkedSetOf(), ::eligible)),
            history.filter { eligible(it.sent.id) }, ManualTidy.ALL_HISTORY_LIMIT, reserved)
        val ids = (work.queue.manualIds + work.history.map { it.sent.id }).sorted()
        return work.takeIf { ids.size == window.count && TidyWindow.of(ids) == window }
    }

    fun save(row: JSONObject, track: LearningTrack) {
        row.put(track.planField, JSONObject().put("windows", JSONArray(windows.map { it.json() }))
            .put("after", after).put("reserved", JSONArray(reserved.toList())).put("runId", runId))
    }

    /** Called in the same storage commit as the model result and removal of its submitted rows. */
    fun finished(row: JSONObject, track: LearningTrack, ids: List<Long>, rest: ManualTidy, now: Long) {
        val upTo = ids.max()
        val current = windows.first()
        check(ids.size + rest.count == current.count && ids.all { it > after && it <= current.upTo })
        val remaining = windows.drop(1).toMutableList()
        if (rest.count > 0) {
            val outstanding = (rest.queue.manualIds + rest.history.map { it.sent.id }).sorted()
            check(outstanding.first() > upTo && outstanding.last() == current.upTo)
            remaining.add(0, TidyWindow.of(outstanding))
        }
        if (remaining.isEmpty()) {
            row.remove(track.planField)
            row.remove(track.checkpointField)
            return
        }
        val previous = checkpoint(row, track)
        val done = (previous?.batches ?: 0) + 1
        val progress = BatchCheckpoint(upTo, now, done, done + remaining.size, (previous?.messages ?: 0) + ids.size)
        row.put(track.checkpointField, progress.json())
        copy(windows = remaining, after = upTo).save(row, track)
    }

    companion object {
        fun interrupt(row: JSONObject, track: LearningTrack, queue: ConversationQueue): ConversationQueue {
            row.remove(track.planField)
            row.remove(track.historyField)
            return queue.copy(manualIds = emptySet())
        }

        fun checkpoint(row: JSONObject, track: LearningTrack) = row.optJSONObject(track.checkpointField)?.let(BatchCheckpoint::read)

        fun windows(data: JSONArray) = (0 until data.length()).map { TidyWindow.read(data.getJSONArray(it)) }

        fun read(row: JSONObject, track: LearningTrack) = row.optJSONObject(track.planField)?.let {
            FullTidy(windows(it.getJSONArray("windows")), it.getLong("after"), it.getJSONArray("reserved").ids().toSet(),
                it.getString("runId"))
        }

        fun start(row: JSONObject, track: LearningTrack, windows: List<TidyWindow>, reserved: Set<Long>,
            resume: Boolean, shownUpTo: Long, shownAt: Long, now: Long): FullTidy {
            val saved = checkpoint(row, track)?.takeIf { it.fresh(now) }
            check(shownUpTo == (saved?.lastBatchUpTo ?: 0L) && shownAt == (saved?.lastBatchAt ?: 0L)) {
                "整理断点已变化，请重新选择"
            }
            val after = if (resume) requireNotNull(saved).lastBatchUpTo else 0L
            var last = after
            for (window in windows) {
                require(window.upTo > last && window.count in 1..ManualTidy.ALL_HISTORY_LIMIT)
                last = window.upTo
            }
            if (!resume || windows.isEmpty()) row.remove(track.checkpointField)
            row.remove(track.historyField)
            row.remove(track.planField)
            return FullTidy(windows, after, reserved).also { if (windows.isNotEmpty()) it.save(row, track) }
        }
    }
}
