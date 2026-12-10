package dev.jev.wechatmood.memory

import android.os.Bundle
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.PriceFormatter
import dev.jev.wechatmood.usage.TokenUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToLong

internal data class TidySizePage(val rows: List<TidySize>, val available: Boolean)

internal class TidyChoices(queued: List<TidySize>, history: Collection<TidySize>, val track: LearningTrack) {
    private val pending = queued.sortedByDescending { it.id }
    private val all = (queued + history).distinctBy { it.id }.sortedByDescending { it.id }

    fun full(exclude: Set<Long> = emptySet()): TidyEstimate {
        val rows = all.filterNot { it.id in exclude }
        return TidyEstimate.of(rows, track).copy(skipped = all.size - rows.size)
    }

    fun estimate(limit: Int, queueOnly: Boolean = false): TidyEstimate {
        val rows = when {
            limit == 0 -> pending
            queueOnly || pending.size >= limit -> pending.take(limit)
            else -> all.take(limit)
        }
        return TidyEstimate.of(rows, track)
    }

    companion object {
        /** Publish local prices before the first host read, then price history-backed choices in pages. */
        suspend fun load(queued: List<TidySize>, track: LearningTrack, readPage: suspend (Long) -> TidySizePage,
            publish: (TidyChoices, Boolean) -> Unit): TidyChoices {
            val local = TidyChoices(queued, emptyList(), track)
            publish(local, false)
            val history = mutableListOf<TidySize>()
            var through = Long.MAX_VALUE
            do {
                val page = readPage(through)
                check(page.available) { "历史暂不可用" }
                history.addAll(page.rows)
                if (through == Long.MAX_VALUE) {
                    val first = TidyChoices(queued, history, track)
                    publish(first, true)
                    if (page.rows.size < TidySize.PAGE) return first
                }
                if (page.rows.size < TidySize.PAGE) break
                through = page.rows.minOf { it.id } - 1
            } while (through > 0)
            return withContext(Dispatchers.Default) { TidyChoices(queued, history, track) }
        }
    }
}

/** Only lengths, IDs and prompt variants are needed to price a menu in another process. */
internal data class TidySize(val id: Long, val chars: Int, val wireChars: Int, val flags: Int) {
    companion object {
        const val GROUP = 1
        const val VOICE = 2
        const val IMAGE = 4
        const val EDIT = 8
        const val PAGE = 1000

        fun of(message: MemoryMessage, track: LearningTrack): TidySize {
            val edit = message.candidateBeforeEdit?.takeIf { track == LearningTrack.STYLE && message.complete }
            val flags = (if (message.speaker.startsWith("群成员")) GROUP else 0) or
                (if (message.voice) VOICE else 0) or (if (message.image != null) IMAGE else 0) or
                (if (edit != null) EDIT else 0)
            // The evidence JSON is itself a string in the request JSON. Include both levels of escaping.
            fun escaped(text: String) = JSONObject.quote(JSONObject.quote(text)).length
            return TidySize(message.id, message.text.length + (edit?.length ?: 0),
                128 + message.speaker.length + escaped(message.text) + (edit?.let(::escaped) ?: 0), flags)
        }

        fun put(bundle: Bundle, rows: List<TidySize>) {
            bundle.putLongArray("sizeIds", rows.map { it.id }.toLongArray())
            bundle.putIntArray("sizeData", IntArray(rows.size * 3).also { values ->
                rows.forEachIndexed { i, row ->
                    values[i * 3] = row.chars
                    values[i * 3 + 1] = row.wireChars
                    values[i * 3 + 2] = row.flags
                }
            })
        }

        fun get(bundle: Bundle): List<TidySize> {
            val ids = requireNotNull(bundle.getLongArray("sizeIds"))
            val data = requireNotNull(bundle.getIntArray("sizeData"))
            require(data.size == ids.size * 3)
            return ids.mapIndexed { i, id -> TidySize(id, data[i * 3], data[i * 3 + 1], data[i * 3 + 2]) }
        }
    }
}

/** One frozen ID range. Verify its membership again when loading its text. */
internal data class TidyWindow(val upTo: Long, val count: Int, val signature: Long) {
    fun json() = JSONArray().put(upTo).put(count).put(signature)
    companion object {
        fun of(sortedIds: List<Long>): TidyWindow {
            val bytes = ByteBuffer.allocate(sortedIds.size * Long.SIZE_BYTES)
            sortedIds.forEach(bytes::putLong)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes.array())
            return TidyWindow(sortedIds.last(), sortedIds.size, ByteBuffer.wrap(digest).long)
        }
        fun read(j: JSONArray) = TidyWindow(j.getLong(0), j.getInt(1), j.getLong(2))
    }
}

internal data class TidyEstimate(val windows: List<TidyWindow>, val tokens: Long, val skipped: Int = 0) {
    val count get() = windows.sumOf { it.count }

    fun label(price: ModelPrice?, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(),
        costFirst: Boolean = false): String {
        val cost = price?.calculate(now, TokenUsage(input = tokens), zone)
        val amount = when {
            cost == null -> "未设单价"
            cost.cost > 0 && cost.cost < 0.01 -> PriceFormatter.format(cost.currency, cost.cost)
            else -> cost.currency.symbol + String.format(Locale.US, "%.2f", cost.cost)
        }
        val number = if (tokens < 1000) tokens.toString() else
            String.format(Locale.US, "%.1f", tokens / 1000.0).removeSuffix(".0") + "K"
        val batches = if (windows.size > 1) "共 ${windows.size} 批 · " else ""
        val usage = "${batches}约 $number token"
        return if (costFirst) "$amount · $usage" else "$usage · $amount"
    }

    companion object {
        fun of(rows: List<TidySize>, track: LearningTrack): TidyEstimate {
            val windows = mutableListOf<TidyWindow>()
            val prompts = mutableMapOf<Int, Int>()
            fun prompt(flags: Int) = prompts.getOrPut(flags) {
                ConversationBatchProtocol.systemPrompt(track, flags and TidySize.GROUP != 0,
                    flags and TidySize.VOICE != 0, flags and TidySize.IMAGE != 0, flags and TidySize.EDIT != 0).length
            }
            var chars = 0L
            var wire = 0
            var flags = 0
            var images = 0
            val ids = mutableListOf<Long>()
            fun finish() {
                if (ids.isEmpty()) return
                windows += TidyWindow.of(ids)
                chars += prompt(flags)
                wire = 0
                flags = 0
                images = 0
                ids.clear()
            }
            for (row in rows.sortedBy { it.id }) {
                val image = row.flags and TidySize.IMAGE != 0
                // Leave room for the existing contact context and the request envelope.
                if (wire + row.wireChars + prompt(flags or row.flags) + 2600 > ContactModelRequest.MAX_CHARS ||
                    (image && images == ContactModelRequest.MAX_IMAGES)) finish()
                chars += row.chars
                wire += row.wireChars
                flags = flags or row.flags
                if (image) images++
                ids += row.id
            }
            finish()
            return TidyEstimate(windows, (chars * 1.2).roundToLong())
        }
    }
}
