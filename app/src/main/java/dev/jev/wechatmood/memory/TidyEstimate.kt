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

internal data class TidySizePage(val rows: List<TidySize>, val available: Boolean, val chatCount: Long? = null, val failure: String? = null)

internal class TidyChoices(queued: List<TidySize>, history: Collection<TidySize>, val track: LearningTrack,
    private val reserved: Set<Long> = emptySet(), databaseAvailable: Boolean = true,
    private val reviewableFacts: Int = 0) {
    private val pending = queued.filterNot { it.id in reserved }.sortedByDescending { it.id }
    private val all = run {
        val local = queued.associateBy { it.id }
        val read = history.associateBy { it.id }
        val primary = if (databaseAvailable) read else local
        val fallback = if (databaseAvailable) local else read
        ManualTidy.prioritizedIds(primary.keys, fallback.keys).map { id ->
            val queuedRow = local[id]
            val row = read[id]
            when {
                queuedRow == null -> requireNotNull(row)
                row == null -> queuedRow
                databaseAvailable || (queuedRow.flags and TidySize.INCOMPLETE != 0 && row.flags and TidySize.INCOMPLETE == 0) ->
                    row.withCaptureMetadata(queuedRow)
                else -> queuedRow
            }
        }
    }

    fun full(exclude: Set<Long> = emptySet()): TidyEstimate {
        val rows = all.filterNot { it.id in exclude }
        return TidyEstimate.of(rows, track, reviewableFacts).copy(skipped = all.size - rows.size)
    }

    fun recentIds(limit: Int) = all.asSequence().map { it.id }.filterNot { it in reserved }.take(limit).toList()

    fun estimate(limit: Int): TidyEstimate {
        val rows = if (limit == 0) pending else all.asSequence().filterNot { it.id in reserved }.take(limit).toList()
        return TidyEstimate.of(rows, track, reviewableFacts)
    }

    companion object {
        /** Publish local prices before the first host read, then price history-backed choices in pages. */
        suspend fun load(queued: List<TidySize>, track: LearningTrack, reserved: Set<Long> = emptySet(), readPage: suspend (Long) -> TidySizePage,
            reviewableFacts: Int = 0, publish: (TidyChoices, Boolean) -> Unit): TidyChoices {
            val local = TidyChoices(queued, emptyList(), track, reserved, reviewableFacts = reviewableFacts)
            publish(local, false)
            val history = mutableListOf<TidySize>()
            var through = Long.MAX_VALUE
            do {
                val page = readPage(through)
                if (!page.available && through == Long.MAX_VALUE) {
                    return TidyChoices(queued, page.rows, track, reserved, databaseAvailable = false,
                        reviewableFacts = reviewableFacts).also { publish(it, false) }
                }
                check(page.available) { page.failure ?: "历史暂不可用" }
                history.addAll(page.rows)
                if (through == Long.MAX_VALUE) {
                    val first = TidyChoices(queued, history, track, reserved, reviewableFacts = reviewableFacts)
                    publish(first, true)
                    if (page.rows.size < TidySize.PAGE) return first
                }
                if (page.rows.size < TidySize.PAGE) break
                through = page.rows.minOf { it.id } - 1
            } while (through > 0)
            return withContext(Dispatchers.Default) { TidyChoices(queued, history, track, reserved,
                reviewableFacts = reviewableFacts) }
        }
    }
}

/** Only lengths, IDs and prompt variants are needed to price a menu in another process. */
internal data class TidySize(val id: Long, val chars: Int, val wireChars: Int, val flags: Int, val captureMetadataChars: Int = 0) {
    /** A database original can also carry the queue's observed predecessor or edited-candidate evidence. */
    fun withCaptureMetadata(queued: TidySize): TidySize {
        if (queued.captureMetadataChars == 0) return this
        return copy(wireChars = wireChars + queued.captureMetadataChars, flags = flags or (queued.flags and EDIT),
            chars = if (queued.flags and EDIT != 0) maxOf(chars, queued.chars) else chars)
    }

    companion object {
        const val GROUP = 1
        const val VOICE = 2
        const val IMAGE = 4
        const val EDIT = 8
        const val INCOMPLETE = 16
        const val PAGE = 1000

        fun of(message: MemoryMessage, track: LearningTrack, authored: Boolean = message.speaker == "我"): TidySize {
            val edit = message.candidateBeforeEdit?.takeIf { track == LearningTrack.STYLE && authored && message.complete }
            val flags = (if (message.speaker.startsWith("群成员")) GROUP else 0) or
                (if (message.voice) VOICE else 0) or (if (message.image != null) IMAGE else 0) or
                (if (edit != null) EDIT else 0) or (if (!message.complete) INCOMPLETE else 0)
            val row = ConversationBatchProtocol.compactRow(message, authored && !message.voice && message.image == null, track)
            val imageIdChars = if (message.image == null) 0 else message.id.toString().length + 1
            // Reserve the encoded fields that a queued copy can add to the database row in ManualTidy.select.
            val metadata = row.optJSONObject(4)
            val capture = if (metadata == null) 0 else JSONObject().apply {
                for (key in listOf("previous_id", "authored", "candidate_before_edit")) if (metadata.has(key)) put(key, metadata.get(key))
            }.let { if (it.length() == 0) 0 else it.toString().length + 1 }
            return TidySize(message.id, message.text.length + (edit?.length ?: 0),
                row.toString().length + 1 + imageIdChars, flags, capture)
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
            if (rows.any { it.captureMetadataChars > 0 }) bundle.putIntArray("captureMetadataChars",
                IntArray(rows.size) { rows[it].captureMetadataChars })
        }

        fun get(bundle: Bundle): List<TidySize> {
            val ids = requireNotNull(bundle.getLongArray("sizeIds"))
            val data = requireNotNull(bundle.getIntArray("sizeData"))
            val capture = bundle.getIntArray("captureMetadataChars")
            require(data.size == ids.size * 3)
            require(capture == null || capture.size == ids.size)
            return ids.mapIndexed { i, id -> TidySize(id, data[i * 3], data[i * 3 + 1], data[i * 3 + 2], capture?.get(i) ?: 0) }
        }
    }
}

/** One frozen ID range. Verify its membership again when loading its text. */
internal data class TidyWindow(val upTo: Long, val count: Int, val signature: Long) {
    fun json() = JSONArray().put(upTo).put(count).put(signature)
    companion object {
        fun membership(ids: Collection<Long>) = if (ids.isEmpty()) null else of(ids.sorted())
        fun of(sortedIds: List<Long>): TidyWindow {
            val bytes = ByteBuffer.allocate(sortedIds.size * Long.SIZE_BYTES)
            sortedIds.forEach(bytes::putLong)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes.array())
            return TidyWindow(sortedIds.last(), sortedIds.size, ByteBuffer.wrap(digest).long)
        }
        fun read(j: JSONArray) = TidyWindow(j.getLong(0), j.getInt(1), j.getLong(2))
    }
}

internal data class TidyEstimate(val windows: List<TidyWindow>, val tokens: Long, val skipped: Int = 0,
    val outputTokens: Long = 0) {
    val count get() = windows.sumOf { it.count }

    fun label(price: ModelPrice?, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(),
        costFirst: Boolean = false): String {
        val cost = price?.calculate(now, TokenUsage(input = tokens, output = outputTokens), zone)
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
        const val BATCH_MESSAGES = 2_000
        const val BATCH_CHARS = 60_000
        const val PROFILE_BATCH_MESSAGES = 20
        const val PROFILE_BATCH_CHARS = 16_000
        private const val CONTEXT_AND_HEADERS = 3_200

        fun of(rows: List<TidySize>, track: LearningTrack, reviewableFacts: Int = 0): TidyEstimate {
            val maxMessages = if (track == LearningTrack.PROFILE) PROFILE_BATCH_MESSAGES else BATCH_MESSAGES
            val maxChars = if (track == LearningTrack.PROFILE) PROFILE_BATCH_CHARS else BATCH_CHARS
            val windows = mutableListOf<TidyWindow>()
            val prompts = mutableMapOf<Int, Int>()
            fun prompt(flags: Int) = prompts.getOrPut(flags) {
                ConversationBatchProtocol.systemPrompt(track, flags and TidySize.GROUP != 0,
                    flags and TidySize.VOICE != 0, flags and TidySize.IMAGE != 0, flags and TidySize.EDIT != 0).length
            }
            var chars = 0L
            var metadata = 0L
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
                if (ids.size == maxMessages || wire + row.wireChars + prompt(flags or row.flags) + CONTEXT_AND_HEADERS > maxChars ||
                    (image && images == ContactModelRequest.MANUAL_IMAGES)) finish()
                chars += row.chars
                metadata += row.wireChars - row.chars
                wire += row.wireChars
                flags = flags or row.flags
                if (image) images++
                ids += row.id
            }
            finish()
            val candidates = if (track == LearningTrack.PROFILE) reviewableFacts.coerceIn(0, 5) else 0
            val reviewInput = if (candidates == 0) 0L else 180L + candidates * 100L
            // Conservative output ceiling for the bounded review JSON; real usage is usually lower.
            val reviewOutput = if (candidates == 0) 0L else 100L + candidates * 120L
            return TidyEstimate(windows,
                (chars * 1.2 + metadata * 0.4).roundToLong() + reviewInput * windows.size,
                outputTokens = reviewOutput * windows.size)
        }
    }
}
