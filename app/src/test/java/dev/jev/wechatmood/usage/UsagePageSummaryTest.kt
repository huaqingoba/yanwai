package dev.jev.wechatmood.usage

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.LocalDate
import java.time.ZoneId

class UsagePageSummaryTest {
    private val db = DriverManager.getConnection("jdbc:sqlite::memory:")
    private var queries = 0
    private var serial = 0
    private val day = LocalDate.of(2026, 12, 11)
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun at(date: LocalDate = day, hour: Int = 0, zone: ZoneId = this.zone): Long =
        date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    private val prices = listOf(
        ModelPrice("CNY", inputPerMillion = 2.0, cachedPerMillion = 0.5, outputPerMillion = 5.0,
            timeRules = listOf(TimePriceRule(0, 540, 50), TimePriceRule(540, 720, 150, false))),
        ModelPrice("USD", PriceCurrency.USD, 0.8, 0.1, 2.0),
    ).associateBy { ModelPrice.normalizeKey(it.model) }
    private val budget = BudgetConfig(dailyLimit = 0.002, monthlyLimit = 0.01)

    @Before fun create() { db.createStatement().use { it.execute(UsageSql.CREATE) } }
    @After fun close() = db.close()
    private fun ResultSet.number(index: Int): Long? = getLong(index).takeUnless { wasNull() }
    private fun insert(time: Long, model: String, usage: TokenUsage, storedTotal: Long? = usage.total,
        action: String = "分析", kind: String = "PRIVATE", key: String = "chat", label: String = "联系人",
        talker: String = "wxid_contact") {
        db.prepareStatement(UsageSql.INSERT).use { statement ->
            listOf("event-${serial++}", time, model, usage.input, usage.output, usage.cached, storedTotal,
                kind, key, label, action, talker).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }
    private fun read(prices: Map<String, ModelPrice> = this.prices, budget: BudgetConfig = this.budget,
        day: LocalDate = this.day, zone: ZoneId = this.zone) = UsagePageReader { sql, args, row ->
        queries++
        db.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { result ->
                while (result.next()) row(UsagePageRow(
                    rowKind = result.getInt(1),
                    at = result.getLong(2),
                    model = result.getString(3).orEmpty(),
                    usage = TokenUsage(result.number(4), result.number(5), result.number(6), result.number(7)),
                    total = result.number(7),
                    action = result.getString(8).orEmpty(),
                    scopeKind = ChatKind.read(result.getString(9)),
                    chatKey = result.getString(10).orEmpty(),
                    label = result.getString(11).orEmpty(),
                    talker = result.getString(12).orEmpty(),
                    calls = result.getLong(13),
                    cacheInput = result.number(14),
                ))
            }
        }
    }.read(prices, budget, day, zone)

    private fun reference(query: UsageQuery): UsagePagePeriod {
        val where = UsageSql.where(query.filter)
        val args = UsageSql.args(query.start, query.end, query.filter)
        val summary = db.prepareStatement(UsageSql.SUMMARY + where).use { statement ->
            args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { c ->
                check(c.next())
                UsageSummary(c.getLong(1), c.number(2), c.number(3), c.number(4), c.number(5),
                    c.getLong(6), c.getLong(7), c.getLong(8), c.getLong(9), c.number(10), c.number(11))
            }
        }
        val models = db.prepareStatement(UsageSql.MODELS + where + UsageSql.MODEL_ORDER).use { statement ->
            args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { c -> buildList {
                while (c.next()) add(UsageModel(c.getString(1), c.getLong(2), c.number(3)))
            } }
        }
        val cost = CostAccumulator()
        val modelCosts = mutableMapOf<String, CostAccumulator>()
        db.prepareStatement(UsageSql.COST_FIELDS + where + " ORDER BY at_ms DESC, model").use { statement ->
            args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { c ->
                while (c.next()) {
                    val usage = TokenUsage(c.number(3), c.number(4), c.number(5))
                    val price = prices[ModelPrice.normalizeKey(c.getString(2))]
                    cost.add(price, c.getLong(1), usage, query.zone)
                    modelCosts.getOrPut(c.getString(2)) { CostAccumulator() }.add(price, c.getLong(1), usage, query.zone)
                }
            }
        }
        return UsagePagePeriod(summary, models, cost.build(), modelCosts.mapValues { it.value.build() })
    }

    @Test fun oneRefreshQueriesOnceAndMatchesGenericSummaryModelsAndCosts() {
        insert(at(day.minusMonths(1)), "historical", TokenUsage(1, 2))
        insert(at(day.withDayOfMonth(1)), "CNY", TokenUsage(200, 100, 50))
        insert(at(day.minusDays(1), 23), "USD", TokenUsage(1000, 500, 250))
        insert(at(hour = 2), "CNY", TokenUsage(1000, 400, 200))
        insert(at(hour = 10), "CNY", TokenUsage(1000, 400, 200))
        insert(at(hour = 13), "USD", TokenUsage(500, 200, 900)) // Invalid cached count is ignored for cost.
        insert(at(hour = 14), "unknown", TokenUsage(15, 20))
        insert(at(hour = 15), "CNY", TokenUsage(reportedTotal = 70))
        insert(at(hour = 16), "CNY", TokenUsage(50, 20), storedTotal = null)
        val result = read()
        assertEquals(1, queries)
        fun query(period: UsagePeriod) = UsageQuery(period, day, java.time.YearMonth.from(day), day, zone, UsageFilter())
        assertEquals(reference(query(UsagePeriod.TODAY)).copy(actions = result.today.actions, contacts = result.today.contacts), result.today)
        assertEquals(reference(query(UsagePeriod.MONTH)).copy(actions = result.month.actions, contacts = result.month.contacts), result.month)
        assertTrue(result.knownModels.contains("historical"))
        assertEquals(2, result.budgetMeters.size)
        assertEquals(result.today.cost.amountIn(PriceCurrency.CNY), result.budgetMeters[0].spent, 0.0)
        assertEquals(result.month.cost.amountIn(PriceCurrency.CNY), result.budgetMeters[1].spent, 0.0)
        assertEquals(1L, result.today.cost.missingSplitCalls)
        assertEquals(1L, result.today.cost.unpricedModelCalls)
        assertEquals(setOf(PriceCurrency.CNY, PriceCurrency.USD), result.today.cost.byCurrency.keys)
    }

    @Test fun actionAndContactAggregatesKeepCacheCountsAndExactCosts() {
        insert(at(hour = 2), "CNY", TokenUsage(100, 20, 40), action = "帮我回",
            label = "小林", talker = "wxid_contact_a")
        insert(at(hour = 3), "CNY", TokenUsage(50, 10, 20), action = "帮我回",
            label = "小林", talker = "wxid_contact_a")
        insert(at(hour = 4), "CNY", TokenUsage(10, 2, 99), action = "帮我回",
            label = "小林", talker = "wxid_contact_a")
        insert(at(day.minusDays(1), 23), "CNY", TokenUsage(200, 25, 100), action = "找话题",
            kind = "GROUP", key = "group-key", label = "项目群", talker = "123456@chatroom")

        val result = read()
        assertEquals(1, queries)
        val reply = result.month.actions.single { it.action == "帮我回" }
        assertEquals(3L, reply.calls)
        assertEquals(192L, reply.total)
        assertEquals(160L, reply.input)
        assertEquals(32L, reply.output)
        assertEquals(60L, reply.cached)
        assertEquals(150L, reply.cacheInput)
        assertEquals(0.000195, reply.cost.amountIn(PriceCurrency.CNY), 1e-12)

        val contact = result.month.contacts.single { it.talker == "wxid_contact_a" }
        assertEquals(ChatKind.PRIVATE, contact.kind)
        assertEquals("小林", contact.label)
        assertEquals(3L, contact.calls)
        assertEquals(reply.cost.amountIn(PriceCurrency.CNY), contact.cost.amountIn(PriceCurrency.CNY), 1e-12)
        assertEquals(setOf("帮我回"), result.today.actions.map { it.action }.toSet())
        assertEquals(listOf("wxid_contact_a"), result.today.contacts.map { it.talker })
        assertTrue(result.month.contacts.any { it.kind == ChatKind.GROUP && it.label == "项目群" })
    }

    @Test fun emptyAndUnreportedCountsStayNullAndUnpricedPagesNeedNoExtraQuery() {
        val empty = read(emptyMap())
        assertEquals(1, queries)
        assertEquals(0L, empty.today.summary.responses)
        assertNull(empty.today.summary.total)
        assertTrue(empty.today.models.isEmpty())
        assertTrue(empty.budgetMeters.isEmpty())
        insert(at(), "unknown", TokenUsage())
        val unreported = read(emptyMap())
        assertEquals(2, queries)
        assertEquals(1L, unreported.today.summary.responses)
        assertEquals(0L, unreported.today.summary.inputReports)
        assertNull(unreported.today.summary.input)
        assertNull(unreported.today.models.single().total)
        assertEquals(CostTotals(), unreported.today.cost)
    }

    @Test fun localMidnightMonthEndAndDstUseHalfOpenWindows() {
        for ((date, timeZone) in listOf(day.withDayOfMonth(1) to zone,
            LocalDate.of(2026, 3, 8) to ZoneId.of("America/New_York"),
            LocalDate.of(2026, 11, 1) to ZoneId.of("America/New_York"))) {
            db.createStatement().use { it.executeUpdate("DELETE FROM usage_event") }
            val start = at(date, zone = timeZone)
            val end = at(date.plusDays(1), zone = timeZone)
            insert(start - 1, "before", TokenUsage(1, 1))
            insert(start, "first", TokenUsage(2, 2))
            insert(end - 1, "last", TokenUsage(3, 3))
            insert(end, "after", TokenUsage(4, 4))
            val result = read(day = date, zone = timeZone)
            assertEquals(setOf("first", "last"), result.today.models.map { it.model }.toSet())
            assertEquals(10L, result.today.summary.total)
            if (date.dayOfMonth == 1) assertFalse(result.month.models.any { it.model == "before" })
        }
        assertEquals(3, queries)
    }

    @Test fun noHistoricalTokenRowsAreMaterializedAndKnownModelsRemainAvailable() {
        repeat(300) { insert(at(day.minusYears(1).plusDays(it.toLong())), "old-$it", TokenUsage(1, 1)) }
        insert(at(), "current", TokenUsage(1, 1))
        val result = read()
        assertEquals(1, queries)
        assertEquals(listOf(UsageModel("current", 1, 2)), result.month.models)
        assertEquals(301, result.knownModels.size)
    }
}
