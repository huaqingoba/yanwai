package dev.jev.wechatmood.memory

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.reply.ReplyContactKey
import dev.jev.wechatmood.reply.ReplyContext
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.util.UUID

/** Uses the persisted global consent epoch plus a process-local generation for each track. */
internal class MemoryTaskGate {
    data class Ticket(val key: String, val track: LearningTrack, val since: Long, val generation: String)
    private var globalGeneration = UUID.randomUUID()
    private val generations = mutableMapOf<String, Long>()
    private val jobs = mutableMapOf<String, MutableSet<Job>>()
    private fun id(key: String, track: LearningTrack) = "$key:${track.name}"

    @Synchronized fun generation(key: String, track: LearningTrack) =
        "$globalGeneration/${generations[id(key, track)] ?: 0L}"

    @Synchronized fun begin(key: String, track: LearningTrack, since: Long, job: Job? = null): Ticket {
        check(since > 0) { "整理已禁用：请先打开「口吻与档案」总开关。关闭后仍可查看已有结果。" }
        job?.let { jobs.getOrPut(id(key, track)) { mutableSetOf() }.add(it) }
        return Ticket(key, track, since, generation(key, track))
    }

    @Synchronized fun requireCurrent(ticket: Ticket, since: Long) {
        if (since <= 0 || ticket.since != since || ticket.generation != generation(ticket.key, ticket.track))
            throw CancellationException("整理授权已撤销或记录已清空")
    }

    @Synchronized fun finish(key: String, track: LearningTrack, job: Job) {
        val id = id(key, track)
        jobs[id]?.let { if (it.remove(job) && it.isEmpty()) jobs.remove(id) }
    }

    @Synchronized fun revoke(key: String, track: LearningTrack) {
        val id = id(key, track)
        generations[id] = (generations[id] ?: 0L) + 1
        jobs.remove(id)?.toList()?.forEach { it.cancel() }
    }

    @Synchronized fun revokeAll() {
        globalGeneration = UUID.randomUUID()
        generations.clear()
        val active = jobs.values.flatMap { it.toList() }
        jobs.clear()
        active.forEach { it.cancel() }
    }
}

/** All read-modify-write operations on contact documents use the same lock in the module process. */
object MemoryStorage {
    const val FILE = "conversation_memory_v1"
    const val STYLE_MAX_CHARS = 600
    private const val SINCE = "contact_learning_since"
    private const val LAST_EPOCH = "contact_learning_epoch"
    private const val LEGACY_CAPTURE = "captureSince"
    private const val PREVIEW_AFTER_TIDY = "preview_after_tidy"
    internal val taskGate = MemoryTaskGate()
    private var backend: MemoryBackend? = null
    fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private fun storage(ctx: Context): MemoryBackend = backend ?: run {
        val app = ctx.applicationContext
        MemoryBackend(PreferenceMemoryStore(prefs(app)), open = {
            val helper = MemoryDatabase(app)
            try { helper.store() } catch (error: Exception) {
                runCatching { helper.close() }
                throw error
            }
        }, global = { prefs(app).getLong(SINCE, 0) }, log = MoodLog::w).also { backend = it }
    }
    @Synchronized fun migrateIfNeeded(ctx: Context) { storage(ctx).migrateIfNeeded() }
    @Synchronized internal fun contactKeys(ctx: Context): List<String> = storage(ctx).keys()
    @Synchronized internal fun profileDocuments(ctx: Context, key: String, row: JSONObject,
        additional: Set<String> = emptySet()): List<ProfileDocument> {
        val ids = WxidProfiles.members(row, additional)
        val account = row.optString("account")
        val related = if (ids.isEmpty() || account.isBlank()) emptyList() else storage(ctx).rowsForWxids(account, ids)
        return (related.map { (contactKey, contactRow) -> ProfileDocument(contactKey, contactRow) } +
            ProfileDocument(key, row)).distinctBy { it.key }
    }
    @Synchronized internal fun saveDocuments(ctx: Context, rows: Map<String, JSONObject>) {
        check(storage(ctx).saveAll(rows)) { "写入本地存储失败" }
    }
    /** Snapshot used by the portable privacy backup. Keys are opaque hashes, never filesystem paths. */
    @Synchronized internal fun backupRows(ctx: Context): List<Pair<String, JSONObject>> =
        contactKeys(ctx).mapNotNull { key -> row(ctx, key)?.let { key to JSONObject(it.toString()) } }

    /** Restore one opaque contact document after the backup layer has validated its key. */
    @Synchronized internal fun restoreRow(ctx: Context, key: String, value: JSONObject) {
        require(key.matches(Regex("book\\.[0-9a-f]{64}"))) { "档案键无效" }
        save(ctx, key, JSONObject(value.toString()))
    }
    @Synchronized internal fun contactSummaries(ctx: Context, track: LearningTrack): List<MemoryContactSummary> =
        storage(ctx).summaries(track)
    @Synchronized internal fun agreementItems(ctx: Context): List<AgreementItem> = contactKeys(ctx).flatMap { key ->
        val row = row(ctx, key) ?: return@flatMap emptyList()
        val contact = row.optString("alias").ifBlank { row.optString("name").ifBlank { row.optString("talker") } }
        val saved = AgreementRadar.saved(row)
        val candidates = AgreementRadar.candidates(row).associateBy { it.id }
        val savedIds = saved.mapTo(hashSetOf()) { it.id }
        saved.map { AgreementItem(key, contact, row.optString("account"), it, it.id !in candidates) } +
            candidates.values.filter { it.id !in savedIds }.map { AgreementItem(key, contact, row.optString("account"), it, false) }
    }
    @Synchronized internal fun decideAgreementForContact(ctx: Context, contactKey: String, expected: AgreementEntry,
        status: AgreementStatus, dueAt: Long = expected.dueAt, allDay: Boolean = expected.allDay): AgreementEntry {
        val row = row(ctx, contactKey) ?: error("这个聊天的记忆记录已移除")
        val decided = AgreementRadar.decide(row, expected, status, dueAt, allDay)
        save(ctx, contactKey, row)
        return decided
    }
    internal fun since(ctx: Context): Long { migrateIfNeeded(ctx); return prefs(ctx).getLong(SINCE, 0) }
    fun enabled(ctx: Context) = since(ctx) > 0
    @Synchronized internal fun beginStyleStudy(ctx: Context, key: String, job: Job): MemoryTaskGate.Ticket =
        taskGate.begin(key, LearningTrack.STYLE, since(ctx), job)

    /** The check and the protected read/write share the same lock as disable/clear. */
    @Synchronized internal fun <T> withAuthorization(ctx: Context, ticket: MemoryTaskGate.Ticket, block: () -> T): T {
        taskGate.requireCurrent(ticket, since(ctx))
        return block()
    }
    fun previewAfterTidy(ctx: Context): Boolean { migrateIfNeeded(ctx); return prefs(ctx).getBoolean(PREVIEW_AFTER_TIDY, true) }

    @Synchronized fun setPreviewAfterTidy(ctx: Context, value: Boolean) {
        check(prefs(ctx).edit().putBoolean(PREVIEW_AFTER_TIDY, value).commit()) { "预览设置保存失败" }
    }

    @Synchronized fun enable(ctx: Context, value: Boolean) {
        migrateIfNeeded(ctx)
        val global = since(ctx)
        if (value == (global > 0)) return
        val prefs = prefs(ctx)
        val edit = prefs.edit()
        if (value) {
            val epoch = maxOf(System.currentTimeMillis(), prefs.getLong(LAST_EPOCH, 0) + 1)
            edit.putLong(SINCE, epoch).putLong(LAST_EPOCH, epoch)
        } else {
            edit.remove(SINCE)
            storage(ctx).updateAll { row ->
                row.remove(ProfileTidyPreview.FIELD)
                for (track in LearningTrack.entries) {
                    row.remove(track.queueField)
                    row.remove(track.historyField)
                    row.remove(track.bufferField)
                    row.remove(track.planField)
                    row.remove(track.progressField)
                }
            }
        }
        check(edit.commit())
        if (!value) {
            ContactLearning.cancelAll(ctx)
            contactKeys(ctx).forEach { MemoryImages.prune(ctx, it, ConversationQueue()) }
        }
    }

    internal fun key(uid: Int, account: String?, talker: String?): String {
        if (talker?.endsWith("@chatroom") == true) {
            require(account != null && account.matches(Regex("[a-f0-9]{64}")))
            require(talker.matches(Regex("[A-Za-z0-9_@.\\-]{1,256}")))
            return "book." + AnalysisCacheKey.digest(uid.toString(), "memory-group", account, talker)
        }
        val contact = requireNotNull(ReplyContactKey.of(account, talker))
        return "book." + AnalysisCacheKey.digest(uid.toString(), contact.value)
    }

    @Synchronized internal fun row(ctx: Context, key: String): JSONObject? = storage(ctx).row(key)
    internal fun encodeRow(row: JSONObject, globalSince: Long): String {
        normalizeRow(row, globalSince)
        return row.toString()
    }

    internal fun normalizeRow(row: JSONObject, globalSince: Long) {
        // Markerless legacy contacts followed the global switch, including after it was re-enabled.
        val inherited = row.optLong(LEGACY_CAPTURE, globalSince.coerceAtLeast(1L))
        for (track in LearningTrack.entries) {
            if (!row.has(track.captureField)) row.put(track.captureField, inherited)
        }
        row.remove(LEGACY_CAPTURE)
        row.remove("unprocessedRanges")
        row.optJSONObject("styleProcessed")?.remove("unprocessedRanges")
        row.optString("book").takeIf { it.isNotEmpty() }?.let {
            val current = book(row)
            current.facts.replaceAll { _, fact -> WxidProfiles.bind(row, fact) }
            storeBook(row, current)
        }
    }

    @Synchronized internal fun save(ctx: Context, key: String, row: JSONObject) {
        check(storage(ctx).save(key, row)) { "写入本地存储失败" }
    }
    internal fun book(row: JSONObject) = MemoryBook.read(row.optString("book").takeIf { it.isNotEmpty() }, row)

    internal fun processed(row: JSONObject, track: LearningTrack) = when (track) {
        LearningTrack.PROFILE -> ProcessedMessages.profile(row) { row.optString("book").takeIf { it.isNotEmpty() }?.let(::JSONObject) }
        LearningTrack.STYLE -> ProcessedMessages.read(row.optJSONObject("styleProcessed") ?: JSONObject(), row.optJSONObject(track.queueField))
    }

    internal fun storeBook(row: JSONObject, book: MemoryBook): JSONObject {
        book.processed.write(row)
        return row.put("book", book.contents().toString())
    }

    internal fun applyProfileBatch(row: JSONObject, changes: List<MemoryChange>, consumed: List<Long>,
        now: Long, isGroup: Boolean, fromStart: Boolean = false,
        reviews: List<FactReviewDecision> = emptyList(), batchId: String = ""): List<MemoryChange> {
        val book = book(row)
        val replay = !fromStart && consumed.isNotEmpty() && consumed.all { it in book.processed }
        val attributed = changes.map { change -> change.copy(fact = WxidProfiles.bind(row, change.fact)) }
        val applied = book.apply(attributed, consumed, fromStart, now, batchId)
        book.applyReviews(reviews, now)
        if (!replay || applied.isNotEmpty()) book.compact(now, isGroup)
        storeBook(row, book)
        return applied
    }

    // Existing contacts inherit the original global start time. New contacts opt in individually.
    internal fun captureSince(track: LearningTrack, globalSince: Long, row: JSONObject?): Long {
        if (row == null || globalSince <= 0) return 0
        val local = row.optLong(track.captureField, row.optLong(LEGACY_CAPTURE, globalSince))
        return if (local > 0) maxOf(globalSince, local) else 0
    }

    @Synchronized fun setCapture(ctx: Context, track: LearningTrack, key: String, enabled: Boolean) {
        val row = row(ctx, key) ?: return
        val global = since(ctx)
        if (global <= 0) return
        val changed = updateCapture(track, global, row, enabled, System.currentTimeMillis())
        save(ctx, key, row)
        if (changed) ContactLearning.captureChanged(ctx, key, track, global, row)
    }

    internal fun updateCapture(track: LearningTrack, global: Long, row: JSONObject, enabled: Boolean, now: Long): Boolean {
        if (global <= 0 || (captureSince(track, global, row) > 0) == enabled) return false
        val previous = row.optLong(track.captureField, row.optLong(LEGACY_CAPTURE))
        val start = maxOf(now, global + 1, kotlin.math.abs(previous) + 1)
        row.put(track.captureField, if (enabled) start else -start)
        return true
    }

    internal fun pendingDetails(ctx: Context, key: String, track: LearningTrack = LearningTrack.PROFILE): List<PendingDetail> {
        val learning = row(ctx, key)?.optJSONObject(track.queueField) ?: return emptyList()
        return ConversationQueue.read(learning).pendingDetails()
    }

    data class Contact(val key: String, val label: String, val account: String, val book: MemoryBook,
        val pending: Int, val ownStyle: String, val status: String,
        val lastOrganized: Long, val hasSupplement: Boolean, val captureEnabled: Boolean,
        val group: Boolean = false, val notice: String = "",
        val talker: String = "", val rawName: String = "", val previewId: String = "")

    @Synchronized fun contacts(ctx: Context, track: LearningTrack = LearningTrack.PROFILE): List<Contact> = contactKeys(ctx).mapNotNull { key ->
        val row = row(ctx, key) ?: return@mapNotNull null
        val preview = if (track == LearningTrack.PROFILE) ProfileTidyPreview.result(row) else null
        val learning = row.optJSONObject(track.queueField)
        val otherLearning = row.optJSONObject(
            if (track == LearningTrack.PROFILE) LearningTrack.STYLE.queueField else LearningTrack.PROFILE.queueField
        )
        val book = book(row)
        val pending = learning?.optJSONArray("pending")?.length() ?: 0
        val otherPending = otherLearning?.optJSONArray("pending")?.length() ?: 0
        val own = row.optString("ownStyle")
        val supplements = learning?.optJSONArray("supplement")?.length() ?: 0
        val otherSupplements = otherLearning?.optJSONArray("supplement")?.length() ?: 0
        val lastOrganized = row.optLong(track.lastOrganizedField)
        val anyOrganized = row.optLong(LearningTrack.PROFILE.lastOrganizedField) > 0L ||
            row.optLong(LearningTrack.STYLE.lastOrganizedField) > 0L
        if (book.facts.isEmpty() && pending == 0 && otherPending == 0 && own.isBlank() &&
            supplements == 0 && otherSupplements == 0 && !anyOrganized && !row.has(LEGACY_CAPTURE) &&
            LearningTrack.entries.none { row.has(it.captureField) }) {
            return@mapNotNull null
        }
        val talker = row.optString("talker")
        val rawName = row.optString("name")
        val label = row.optString("alias").ifBlank { rawName.ifBlank { talker } }
        val visibleBook = if (track == LearningTrack.PROFILE) {
            val documents = profileDocuments(ctx, key, row)
            MemoryBook(WxidProfiles.aggregate(key, row, documents).associateBy { it.key }.toMutableMap())
        } else book
        val contact = Contact(key, label, row.getString("account"), visibleBook, pending, own,
            preview?.let { "待确认写入 · ${it.summary}" } ?: learning?.optString("status").orEmpty(),
            lastOrganized, supplements > 0, captureSince(track, since(ctx), row) > 0,
            talker.endsWith("@chatroom"), FullTidy.notice(row, track), talker, rawName, preview?.id.orEmpty())
        contact to maxOf(row.optLong("updated"), visibleBook.facts.values.maxOfOrNull { it.time } ?: 0)
    }.sortedByDescending { it.second }.map { it.first }

    @Synchronized fun rename(ctx: Context, key: String, name: String) {
        val row = row(ctx, key) ?: return
        save(ctx, key, row.put("alias", name.trim().take(64)))
    }

    internal fun applyStyleUpdate(row: JSONObject, text: String?) {
        val cleaned = text?.trim()?.take(STYLE_MAX_CHARS).orEmpty()
        row.remove("peerStyle")
        if (cleaned.isEmpty()) {
            row.remove("ownStyle")
            row.remove("ownSamples")
        } else {
            row.put("ownStyle", cleaned)
        }
    }

    @Synchronized fun updateStyle(ctx: Context, key: String, text: String?) {
        val row = row(ctx, key) ?: return
        applyStyleUpdate(row, text)
        save(ctx, key, row)
    }

    /**
     * 口吻读取（宿主进程调用）：只回传这个联系人已整理出的口吻说明。
     * 总开关关闭时返回空 Bundle，宿主侧不追加任何提示词段落。
     */
    @Synchronized fun styleRead(ctx: Context, uid: Int, account: String?, talker: String?): Bundle {
        if (!enabled(ctx)) return Bundle()
        val key = runCatching { key(uid, account, talker) }.getOrNull() ?: return Bundle()
        val row = row(ctx, key) ?: return Bundle()
        return Bundle().apply {
            putString("style", row.optString("ownStyle"))
            putLong("updated", row.optLong("updated"))
        }
    }

    /** 「口吻与档案」页的清空：只清这一条轨道的队列与结果，不动另一条轨道。 */
    @Synchronized fun clear(ctx: Context, key: String, track: LearningTrack) {
        val row = row(ctx, key) ?: return
        clearTrack(row, track)
        save(ctx, key, row)
        // 正在跑的整理任务会回写同一份文档，清空后必须先让它们停下。
        ContactLearning.trackCleared(ctx, key, track)
        if (track == LearningTrack.PROFILE) MemoryImages.prune(ctx, key, ConversationQueue())
    }

    internal fun clearTrack(row: JSONObject, track: LearningTrack) {
        if (track == LearningTrack.PROFILE) {
            row.remove(ProfileTidyPreview.FIELD)
            row.remove(AgreementRadar.FIELD)
        }
        row.remove(track.queueField)
        row.remove(track.historyField)
        row.remove(track.bufferField)
        row.remove(track.planField)
        row.remove(track.resultField)
        row.remove(track.progressField)
        row.remove(track.checkpointField)
        row.remove(track.lastOrganizedField)
        row.remove(track.noticeField)
        row.remove(track.skippedField)
        if (track == LearningTrack.PROFILE) {
            ProcessedMessages.clear(row)
            row.remove("book")
            row.remove(ProfileEvidenceReview.FIELD)
            row.remove(ProfileFactReview.DECISIONS)
        } else {
            row.remove("styleProcessed")
            row.remove("ownStyle")
            row.remove("ownSamples")
        }
    }

    /**
     * 宿主面板「清空」：面板在微信进程里，拿不到本模块的 prefs，
     * 所以由 Provider 落到模块进程后仍然调用上面这个 [clear]。
     */
    @Synchronized fun dispatchClear(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle {
        require(method == "memory_clear")
        val args = extras ?: Bundle()
        val talker = args.getString("talker")
        val track = LearningTrack.entries.firstOrNull { it.name == args.getString("track") } ?: LearningTrack.PROFILE
        fun result(cleared: Boolean, reason: String = "") = Bundle().apply {
            putBoolean("cleared", cleared); putString("reason", reason)
        }
        if (talker.isNullOrBlank()) return result(false, "联系人未知，请重新打开面板")
        val contactKey = runCatching { key(uid, account, talker) }.getOrNull()
            ?: return result(false, "无法定位这个聊天")
        if (row(ctx, contactKey) == null) return result(false, "这个聊天还没有可清空的记录")
        clear(ctx, contactKey, track)
        return result(true)
    }

    @Synchronized fun correct(ctx: Context, contact: String, expected: MemoryFact, text: String?): Boolean {
        val row = row(ctx, contact) ?: return false
        val book = book(row)
        if (!book.correct(listOf(FactEdit(expected, text)))) return false
        return storage(ctx).save(contact, storeBook(row, book))
    }

    internal fun editStyle(row: JSONObject, expected: String, text: String): String {
        check(row.optString("ownStyle") == expected) { "口吻已更新，请重新查看后再保存" }
        val value = text.trim()
        require(value.length <= STYLE_MAX_CHARS) { "口吻最多 $STYLE_MAX_CHARS 字" }
        if (value != expected) applyStyleUpdate(row, value)
        return row.optString("ownStyle")
    }

    @Synchronized internal fun dispatchEdit(ctx: Context, uid: Int, account: String?, method: String, args: Bundle): Bundle {
        if (!enabled(ctx)) {
            if (method == "memory_edit_get") return Bundle().apply { putBoolean("enabled", false) }
            error("请先打开「口吻与档案」总开关")
        }
        val talker = requireNotNull(args.getString("talker"))
        return try {
            edit(ctx, key(uid, account, talker), method, args) {
                ContactLearning.newContact(uid, requireNotNull(account), talker, args)
            }
        } catch (e: org.json.JSONException) {
            if (method != "memory_edit_get") throw e
            // Binder need not preserve JSONException's type. An enabled reply with no payload is invalid.
            Bundle().apply { putBoolean("enabled", true) }
        }
    }

    @Synchronized internal fun edit(ctx: Context, key: String, method: String, args: Bundle,
        newRow: () -> JSONObject? = { null }): Bundle {
        val row = row(ctx, key) ?: newRow() ?: error("聊天记录已移除，请刷新列表")
        fun sources() = JSONArray(args.getString("sources") ?: "[]").objects().map(ProfileSource::read)
        fun reviewDocuments(items: List<ProfileFactReview.Confirmation>) =
            profileDocuments(ctx, key, row, ProfileFactReview.relatedMembers(row, items))
        // App editor writes omit track; profile mutations still need the same sources as its read.
        val profileDocuments by lazy { profileDocuments(ctx, key, row) }
        return Bundle().apply {
            when (method) {
                "memory_edit_get" -> when (LearningTrack.valueOf(requireNotNull(args.getString("track")))) {
                    LearningTrack.STYLE -> putString("style", row.optString("ownStyle"))
                    LearningTrack.PROFILE -> {
                        putString("facts", JSONArray(WxidProfiles.aggregate(key, row, profileDocuments).map { it.json() }).toString())
                        putString("unconfirmed", JSONArray(ProfileFactReview.candidates(row).map { it.json() }).toString())
                    }
                }
                "memory_style_save" -> {
                    val value = editStyle(row, requireNotNull(args.getString("expected")), requireNotNull(args.getString("text")))
                    save(ctx, key, row)
                    putString("style", value)
                }
                "memory_facts_save" -> {
                    val edits = JSONArray(requireNotNull(args.getString("edits"))).objects().map(FactEdit::read)
                    saveDocuments(ctx, WxidProfiles.edit(key, row, profileDocuments, edits))
                    putBoolean("saved", true)
                }
                "memory_fact_add" -> {
                    val book = book(row)
                    val fact = ManualProfileFact.add(book, requireNotNull(args.getString("entryId")),
                        requireNotNull(args.getString("topic")), requireNotNull(args.getString("text")),
                        args.getBoolean("important"), args.getBoolean("longTerm"))
                    save(ctx, key, storeBook(row, book))
                    putString("fact", fact.json().toString())
                    putBoolean("saved", true)
                }
                "memory_profile_review" -> {
                    val decision = requireNotNull(args.getString("decision"))
                    require(decision == "confirm" || decision == "ignore")
                    val confirm = decision == "confirm"
                    val item = ProfileFactReview.Confirmation(
                        UnconfirmedProfileFact.read(JSONObject(requireNotNull(args.getString("candidate")))),
                        if (confirm) sources() else emptyList())
                    val documents = if (confirm) reviewDocuments(listOf(item)) else emptyList()
                    val changed = ProfileFactReview.change(key, row, documents, item.candidate, confirm, item.sources)
                    if (changed.rows.isNotEmpty()) saveDocuments(ctx, changed.rows)
                    changed.fact?.let { putString("fact", it.json().toString()) }
                    putBoolean("saved", true)
                }
                "memory_profile_review_all" -> {
                    val originals = sources()
                    val values = JSONArray(requireNotNull(args.getString("candidates")))
                    val items = (0 until values.length()).map {
                        ProfileFactReview.Confirmation(UnconfirmedProfileFact.read(values.getJSONObject(it)), originals)
                    }
                    val changed = ProfileFactReview.confirmAll(key, row, reviewDocuments(items), items)
                    if (changed.rows.isNotEmpty()) saveDocuments(ctx, changed.rows)
                    putBoolean("saved", true)
                    putInt("count", changed.confirmed.size)
                    putString("confirmed", JSONArray(changed.confirmed).toString())
                    putString("failures", JSONArray(changed.failures.map { (candidate, reason) ->
                        JSONObject().put("candidate", candidate).put("reason", reason)
                    }).toString())
                }
                "memory_profile_evidence" -> {
                    val fact = args.getString("fact")?.let { MemoryFact.read(JSONObject(it)) }
                    val candidate = args.getString("candidate")?.let { UnconfirmedProfileFact.read(JSONObject(it)) }
                    val evidence = if (fact != null && fact.origins.isNotEmpty()) WxidProfiles.evidence(key, row, profileDocuments, fact)
                        else ProfileFactReview.evidence(row, fact, candidate)
                    putString("evidence", evidence.json().toString())
                }
                "memory_fact_keep" -> {
                    val expected = MemoryFact.read(JSONObject(requireNotNull(args.getString("expected"))))
                    val changed = WxidProfiles.change(key, row, profileDocuments, listOf(expected)) { book, original, _ ->
                        checkNotNull(book.keepValid(original)) { "这条档案已更新或删除，请重新查看后再保存" }
                    }
                    saveDocuments(ctx, changed)
                    putString("fact", expected.copy(manual = true, longTerm = true, validUntil = Long.MAX_VALUE).json().toString())
                    putBoolean("saved", true)
                }
                "memory_fact_restore" -> {
                    val expected = MemoryFact.read(JSONObject(requireNotNull(args.getString("expected"))))
                    val versionId = requireNotNull(args.getString("versionId"))
                    var restored: MemoryFact? = null
                    val changed = WxidProfiles.change(key, row, profileDocuments, listOf(expected)) { book, original, _ ->
                        if (original.historyWithCurrent().any { it.id == versionId })
                            restored = checkNotNull(book.restoreVersion(original, versionId)) {
                                "这条档案或历史版本已变化，请重新查看"
                            }
                    }
                    checkNotNull(restored) { "这条档案或历史版本已变化，请重新查看" }
                    saveDocuments(ctx, changed)
                    putString("fact", requireNotNull(restored).copy(origins = expected.origins).json().toString())
                    putBoolean("saved", true)
                }
                else -> error("未知的编辑操作")
            }
        }
    }

    /** Shared by the Provider write path and offline tests of the exact panel edit payload. */
    internal fun applyFactEdits(row: JSONObject, encodedEdits: String) {
        val changes = JSONArray(encodedEdits)
        val book = book(row)
        check(book.correct((0 until changes.length()).map { FactEdit.read(changes.getJSONObject(it)) })) {
            "有档案已更新或删除，请重新查看后再保存"
        }
        storeBook(row, book)
    }

    @Synchronized fun dispatch(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle {
        require(method == "memory_read")
        if (!enabled(ctx)) return Bundle()
        val args = requireNotNull(extras)
        val talker = args.getString("talker") ?: return Bundle()
        val contactKey = runCatching { key(uid, account, talker) }.getOrNull() ?: return Bundle()
        val row = row(ctx, contactKey) ?: ContactLearning.newContact(uid, requireNotNull(account), talker, Bundle())
        val at = args.getLong("at")
        val includeStyle = args.getBoolean("includeStyle", true)
        // Expired automatic facts remain available in the editor and for the next tidy run, but
        // must not be presented as current background to a reply until the user confirms them.
        val documents = profileDocuments(ctx, contactKey, row)
        val allEligible = WxidProfiles.aggregate(contactKey, row, documents)
            .filter { it.time <= at && MemoryFreshness.usable(it, at) }
        val selected = if (allEligible.size <= MemoryTurn.STABLE_FACT_LIMIT) {
            allEligible.sortedWith(compareBy({ it.speaker }, { it.topic.trim().lowercase() }, { it.messageId }))
        } else {
            MemoryTurn.relevant(allEligible, args.getString("search").orEmpty().take(4096), at)
                .sortedWith(compareBy({ it.speaker }, { it.topic.trim().lowercase() }, { it.messageId }))
        }
        val samples = if (includeStyle) {
            row.optJSONArray("ownSamples")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
        } else emptyList()
        return Bundle().apply {
            putBoolean("enabled", true)
            putString("facts", JSONArray(selected.map { it.json() }).toString())
            putString("ownStyle", if (includeStyle) row.optString("ownStyle") else "")
            putStringArrayList("ownSamples", ArrayList(samples))
        }
    }

    /** Read confirmed profile topics for a user-requested local Wrapped card. */
    @Synchronized internal fun dispatchWrappedFacts(ctx: Context, uid: Int, account: String?, extras: Bundle?): Bundle {
        if (!enabled(ctx)) return Bundle().apply { putBoolean("enabled", false) }
        val talker = extras?.getString("talker")?.takeIf(String::isNotBlank)
            ?: return Bundle().apply { putBoolean("enabled", true); putString("facts", "[]") }
        val contactKey = runCatching { key(uid, account, talker) }.getOrNull()
            ?: return Bundle().apply { putBoolean("enabled", true); putString("facts", "[]") }
        val source = row(ctx, contactKey)
        val facts = source?.let { WxidProfiles.aggregate(contactKey, it, profileDocuments(ctx, contactKey, it)) }.orEmpty()
        return Bundle().apply {
            putBoolean("enabled", true)
            putString("facts", JSONArray(facts.map(MemoryFact::json)).toString())
        }
    }

    /** All saved facts and their bounded source evidence for the explicitly opened timeline. */
    @Synchronized internal fun dispatchTimelineFacts(ctx: Context, uid: Int, account: String?, extras: Bundle?): Bundle {
        if (!enabled(ctx)) return Bundle().apply { putBoolean("enabled", false); putString("facts", "[]") }
        val talker = extras?.getString("talker")?.takeIf(String::isNotBlank)
            ?: return Bundle().apply { putBoolean("enabled", true); putString("facts", "[]") }
        val contactKey = runCatching { key(uid, account, talker) }.getOrNull()
            ?: return Bundle().apply { putBoolean("enabled", true); putString("facts", "[]") }
        val source = row(ctx, contactKey)
        val facts = source?.let { WxidProfiles.aggregate(contactKey, it, profileDocuments(ctx, contactKey, it)) }.orEmpty()
        return Bundle().apply {
            putBoolean("enabled", true)
            putString("facts", JSONArray(facts.map(MemoryFact::json)).toString())
        }
    }
}

class HostMemory private constructor(val turn: MemoryTurn) {
    companion object {
        private var host: Context? = null
        fun init(ctx: Context) { host = ctx.applicationContext }
        fun analysis(input: AnalysisInput, includeStyle: Boolean = false): HostMemory? {
            val sources = input.context.filter {
                it.quoted == null && (it.voice == null || it.voiceState == dev.jev.wechatmood.voice.VoiceState.READY)
            }.map {
                MemoryMessage(it.messageId, it.createdAt, it.speaker, it.text)
            } + if (input.quoted == null && (input.voice == null || input.voiceState == dev.jev.wechatmood.voice.VoiceState.READY)) listOf(
                MemoryMessage(input.messageId, input.createdAt, input.speaker, input.text)) else emptyList()
            return open(host ?: return null, input.accountScope, input.talker, sources, includeStyle = includeStyle)
        }
        fun reply(ctx: Context, account: String?, page: ReplyContext, includeStyle: Boolean = true): HostMemory? = open(ctx, account, page.talker,
            page.messages.filter {
                (it.voice == null || it.voiceState == dev.jev.wechatmood.voice.VoiceState.READY) && !it.text.startsWith("【引用")
            }.map {
                MemoryMessage(it.id, it.time, it.speaker, it.text)
            }, includeStyle = includeStyle)

        /** Report snapshots use the same consent, identity, freshness and cutoff checks as replies. */
        fun report(ctx: Context, account: String?, talker: String,
            messages: List<dev.jev.wechatmood.reply.ReplyMessage>): HostMemory? = open(ctx, account, talker,
            messages.filter {
                (it.voice == null || it.voiceState == dev.jev.wechatmood.voice.VoiceState.READY) && !it.text.startsWith("【引用")
            }.map { MemoryMessage(it.id, it.time, it.speaker, it.text) }, includeStyle = false)
        private fun open(ctx: Context, account: String?, talker: String, messages: List<MemoryMessage>,
            includeStyle: Boolean): HostMemory? {
            val isGroup = talker.endsWith("@chatroom")
            if (!isGroup && ReplyContactKey.of(account, talker) == null) return null
            if (isGroup && (account == null || !account.matches(Regex("[a-f0-9]{64}")))) return null
            val sources = messages.filter { it.time > 0 && it.id > 0 && it.text.isNotBlank() &&
                (isGroup || it.speaker in setOf("我", "对方")) }
                .distinctBy { it.id }
            if (sources.isEmpty()) return null
            return runCatching {
                val data = SettingsTransport.call(ctx, "memory_read", account, Bundle().apply {
                    putString("talker", talker)
                    putString("search", MemoryTurn.searchText(sources))
                    putLong("at", sources.maxOf { it.time })
                    putBoolean("includeStyle", includeStyle)
                })
                if (data?.getBoolean("enabled") != true) return null
                val facts = JSONArray(data.getString("facts")).objects().map(MemoryFact::read)
                val ownSamples = if (includeStyle) data.getStringArrayList("ownSamples").orEmpty() else emptyList()
                HostMemory(MemoryTurn(facts, emptyList(),
                    ownStyle = if (includeStyle) data.getString("ownStyle").orEmpty() else "",
                    ownSamples = ownSamples))
            }.onFailure { MoodLog.w("MEMORY_READ_FAILED " + it.javaClass.simpleName) }.getOrNull()
        }
    }
}
