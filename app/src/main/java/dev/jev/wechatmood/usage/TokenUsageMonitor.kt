package dev.jev.wechatmood.usage

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 用量记账入口。
 *
 * - 模型调用发生在微信进程（包名 com.tencent.mm），行先落在本进程库里，再经 UID 受限的 Provider
 *   投递到本应用进程，由 [receive] 写进同一个表；
 * - 应用进程（包名等于 [BuildConfig.APPLICATION_ID]）是账本，直接入库并触发预算判断。
 *
 * 投递是「先写后删」：Provider 回执 saved=true 才删本地行，掉线时下一轮重发，靠 UUID 去重。
 */
internal object TokenUsageMonitor {
    const val RECORD = "token_usage_record"
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private val delivery = Executors.newSingleThreadScheduledExecutor { Thread(it, "yanwai-usage-sync") }
    private var scheduled = false
    private var database: UsageDatabase? = null
    @Volatile private var context: Context? = null

    @Synchronized fun init(ctx: Context) {
        if (context != null) return
        val app = ctx.applicationContext ?: ctx
        database = UsageDatabase(app)
        context = app
        if (app.packageName != BuildConfig.APPLICATION_ID) scheduleDelivery(app)
    }

    private fun db(): UsageDatabase? = database

    /** Called on the HTTP worker, once per response, before application-level parsing/retries. */
    fun record(model: String, usage: TokenUsage, scope: UsageScope) {
        val app = context ?: return
        val store = db() ?: return
        try {
            store.insert(UsageEvent(UUID.randomUUID().toString(), System.currentTimeMillis(), model.take(256), usage, scope))
            if (app.packageName == BuildConfig.APPLICATION_ID) {
                revision.update { it + 1 }
                BudgetNotifier.checkAsync(app)
            } else {
                scheduleDelivery(app)
            }
        } catch (e: Exception) {
            MoodLog.w("TOKEN_USAGE_WRITE_FAILED ${e.javaClass.simpleName}")
        }
    }

    fun snapshot(
        query: UsageQuery,
        prices: Map<String, ModelPrice> = emptyMap(),
        budget: BudgetConfig = BudgetConfig(),
    ) = requireNotNull(db()) { "用量账本尚未初始化" }.snapshot(query, prices, budget)

    fun pageSummary(prices: Map<String, ModelPrice>, budget: BudgetConfig, today: LocalDate, zone: ZoneId) =
        requireNotNull(db()) { "用量账本尚未初始化" }.pageSummary(prices, budget, today, zone)

    fun budgetMeters(
        ctx: Context,
        prices: Map<String, ModelPrice>,
        budget: BudgetConfig,
        today: LocalDate,
        month: YearMonth,
        zone: ZoneId,
    ): List<BudgetMeter> {
        init(ctx)
        return db()?.budgetMeters(prices, budget, today, month, zone).orEmpty()
    }

    @Synchronized private fun scheduleDelivery(app: Context, delaySeconds: Long = 0L) {
        if (scheduled) return
        scheduled = true
        delivery.schedule({
            synchronized(this) { scheduled = false }
            val store = db() ?: return@schedule
            try {
                val batch = store.pending()
                for (event in batch) {
                    val data = Bundle().apply {
                        putLong("at", event.at)
                        putString("model", event.model)
                        putString("kind", event.scope.kind.name)
                        putString("chat", event.scope.key)
                        putString("label", event.scope.label)
                        putString("action", event.scope.action)
                        putString("talker", event.scope.talker)
                        event.usage.input?.let { putLong("input", it) }
                        event.usage.output?.let { putLong("output", it) }
                        event.usage.cached?.let { putLong("cached", it) }
                        event.usage.total?.let { putLong("total", it) }
                    }
                    val ack = SettingsTransport.call(app, RECORD, event.id, data)
                    check(ack?.getBoolean("saved") == true)
                    store.delivered(event.id)
                }
                if (batch.isNotEmpty()) scheduleDelivery(app)
            } catch (e: Exception) {
                MoodLog.w("TOKEN_USAGE_SYNC_PENDING ${e.javaClass.simpleName}")
                scheduleDelivery(app, delaySeconds = 60)
            }
        }, delaySeconds, TimeUnit.SECONDS)
    }

    /** Called by this app's UID-checked provider. UUID keeps a lost ack replayable without duplicates. */
    fun receive(ctx: Context, id: String?, data: Bundle): Bundle {
        init(ctx)
        val store = requireNotNull(db()) { "用量账本尚未初始化" }
        val eventId = UUID.fromString(id).toString()
        val model = requireNotNull(data.getString("model")).take(256)
        fun count(key: String) = data.getLong(key, -1L).takeIf { it >= 0L }
        val at = data.getLong("at")
        require(at > 0L)
        val kind = ChatKind.read(data.getString("kind"))
        val scope = UsageScope(kind, data.getString("chat").orEmpty().take(100),
            data.getString("label").orEmpty().take(80).ifBlank { kind.title }, data.getString("action").orEmpty().take(40), data.getString("talker").orEmpty().take(100))
        store.insert(UsageEvent(eventId, at, model, TokenUsage(count("input"), count("output"),
            count("cached"), count("total")), scope))
        revision.update { it + 1 }
        context?.let(BudgetNotifier::checkAsync)
        return Bundle().apply { putBoolean("saved", true) }
    }
}
