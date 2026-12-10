package dev.jev.wechatmood.usage

import dev.jev.wechatmood.ui.selectedPriceModel
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

class PricingStorageTest {
    private val other = """{ "model": "Alpha", "currency": "USD", "input": 1, "output": 2, "future": [1.2300e-3] }"""
    private val target = """{"model":"Zulu","currency":"USD","input":3,"output":9.987654321,"extension":{"tier":"pro"}}"""
    private val budget = """{ "dailyLimit": 3, "monthlyLimit": 12.3456789, "currency":"USD", "notifyOnExceed":false, "future": [1,2] }"""
    private fun withFields(fields: String) = target.dropLast(1) + "," + fields + "}"

    private inner class Records(row: String = target) {
        val raw = ConcurrentHashMap(mapOf("prices_json" to "[$other,$row]", "budget_json" to budget))
        val writes = AtomicInteger()
        fun open(read: (String) -> String? = raw::get) = PricingStorage(read) { key, value ->
            raw[key] = value
            writes.incrementAndGet()
        }
        val storage = open()
        fun prices() = raw.getValue("prices_json")
        fun budget() = raw.getValue("budget_json")
    }

    // Compare the whole decoded document, including unknown keys and the order of every array.
    private fun contents(value: Any): Any = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { contents(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { contents(value.get(it)) }
        is Number -> value.toString().toBigDecimal().stripTrailingZeros()
        else -> value
    }

    private fun assertOnlyInputChanged(records: Records, row: String, amount: Double) {
        val expected = JSONArray().put(JSONObject(other)).put(JSONObject(row).put("input", amount))
        assertEquals(contents(expected), contents(JSONArray(records.prices())))
        assertTrue(records.prices().contains(other))
        assertEquals(budget, records.budget())
    }

    private fun editInput(row: String): Records {
        val records = Records(row)
        val form = records.storage.prices().getValue("zulu")
        records.storage.savePrice(" zULu ", AmountEdit("5", form.inputPerMillion),
            AmountEdit(form.outputPerMillion.toString(), form.outputPerMillion))
        assertOnlyInputChanged(records, row, 5.0)
        return records
    }

    @Test fun usdCurrencySurvivesBaseEdit() {
        val records = editInput(target)
        assertEquals(PriceCurrency.USD, records.storage.prices().getValue("zulu").currency)
    }

    @Test fun cachedPriceKeepsOriginalPrecision() {
        val cached = """"cached":1.234567890123456789e-03"""
        val records = editInput(withFields(cached))
        assertTrue(records.prices().contains(cached))
        assertEquals(0.0012345678901234567, records.storage.prices().getValue("zulu").cachedPerMillion!!, 1e-18)
    }

    @Test fun legacyOffPeakStaysVerbatim() {
        val rule = """{ "enabled": true, "startMinute": 20, "endMinute": 500, "percent": 45, "legacyNote": "night" }"""
        val records = editInput(withFields(""""offPeak":$rule"""))
        assertTrue(records.prices().contains(rule))
        assertEquals(listOf(TimePriceRule(20, 500, 45, true)), records.storage.prices().getValue("zulu").timeRules)
    }

    @Test fun orderedTimeRulesKeepAllFields() {
        val rules = """[ { "startMinute": 540, "endMinute": 700, "percent": 150, "useBeijingTime": false },
            {"startMinute":30,"endMinute":510,"percent":50,"note":"order matters"} ]"""
        val records = editInput(withFields(""""timeRules":$rules"""))
        assertTrue(records.prices().contains(rules))
        assertEquals(listOf(TimePriceRule(540, 700, 150, false), TimePriceRule(30, 510, 50, true)),
            records.storage.prices().getValue("zulu").timeRules)
    }

    @Test fun disabledBudgetAlertsSurviveLimitEdit() {
        val records = Records()
        val beforePrices = records.prices()
        val shown = records.storage.budget()
        // Another form updated the monthly limit after the user saw it.
        val latest = budget.replace("12.3456789", "98.100000000000000001")
        records.raw["budget_json"] = latest
        records.storage.saveBudget(AmountEdit("4", shown.dailyLimit), AmountEdit("12.3456789", shown.monthlyLimit))
        assertEquals(contents(JSONObject(latest).put("dailyLimit", 4)), contents(JSONObject(records.budget())))
        assertTrue(records.budget().contains("98.100000000000000001"))
        assertEquals(beforePrices, records.prices())
        assertEquals(PriceCurrency.USD, records.storage.budget().currency)
        assertFalse(records.storage.budget().notifyOnExceed)
    }

    @Test fun partialDamagePreservesEveryOtherRecord() {
        for (badField in listOf(""""cached":"bad"""", """"timeRules":[null]""", """"offPeak":{"enabled":"?"}""")) {
            val damaged = """{ "model":"Broken", "input":1, "output":2, $badField, "opaque": [ 1e+3 ] }"""
            val records = Records()
            records.raw["prices_json"] = "[null,$damaged,$other,$target,17]"
            assertEquals(setOf("alpha", "zulu"), records.storage.prices().keys)
            val shown = records.storage.prices().getValue("zulu")
            records.storage.savePrice("Zulu", AmountEdit("5", shown.inputPerMillion),
                AmountEdit("9.987654321", shown.outputPerMillion))
            val expected = JSONArray("[null,$damaged,$other,${JSONObject(target).put("input", 5)},17]")
            assertEquals(contents(expected), contents(JSONArray(records.prices())))
            assertTrue(records.prices().contains(damaged))
            assertTrue(records.prices().contains(other))
            val retained = records.raw.toMap()
            assertThrows(JSONException::class.java) {
                records.storage.savePrice("broken", AmountEdit("1", null), AmountEdit("2", null))
            }
            assertThrows(JSONException::class.java) { records.storage.removePrice("Broken") }
            assertEquals(retained, records.raw)
            assertEquals(1, records.writes.get())
        }
    }

    @Test fun filteredSelectionEditsOnlySelectedModel() {
        val records = Records()
        val prices = records.storage.prices()
        val all = prices.values.map { it.model }.sorted()
        val filtered = all.filter { it.startsWith("Z") }
        assertEquals("Alpha", all[0])
        val selected = selectedPriceModel(0, filtered::get, "Z")
        val shown = prices.getValue(ModelPrice.normalizeKey(selected))
        records.storage.savePrice(selected, AmountEdit("7", shown.inputPerMillion),
            AmountEdit(shown.outputPerMillion.toString(), shown.outputPerMillion))
        assertOnlyInputChanged(records, target, 7.0)
        assertEquals(selected, selectedPriceModel(-1, { error("no adapter position") }, "Zulu"))
    }

    @Test fun invalidAmountsNeverWrite() {
        val records = Records()
        val before = records.raw.toMap()
        val valid = AmountEdit("1", null)
        for (text in listOf("", "  ", "no", "-1", "NaN", "Infinity", "-Infinity", "1e9999", "-1e-9999", "1e-9999")) {
            val invalid = AmountEdit(text, 3.0)
            assertNull(text, invalid.value)
            for ((first, second) in listOf(invalid to valid, valid to invalid)) {
                assertThrows(IllegalArgumentException::class.java) { records.storage.savePrice("Zulu", first, second) }
                assertThrows(IllegalArgumentException::class.java) { records.storage.saveBudget(first, second) }
            }
        }
        assertEquals(0, records.writes.get())
        assertEquals(before, records.raw)
    }

    @Test fun twoZeroPricesSurviveUntilExplicitRemoval() {
        val records = Records()
        records.storage.savePrice("Zulu", AmountEdit("0", 3.0), AmountEdit("0", 9.987654321))
        val expected = JSONArray().put(JSONObject(other)).put(JSONObject(target).put("input", 0).put("output", 0))
        assertEquals(contents(expected), contents(JSONArray(records.prices())))
        records.storage.removePrice(" zulu ")
        assertEquals("[$other]", records.prices())
        records.storage.savePrice("New", AmountEdit("0", null), AmountEdit("0", null))
        assertEquals(ModelPrice("New", inputPerMillion = 0.0, outputPerMillion = 0.0),
            records.storage.prices().getValue("new"))
        assertEquals(budget, records.budget())
    }

    @Test fun corruptOrAmbiguousDocumentsBlockWrites() {
        val records = Records()
        val amount = AmountEdit("1", null)
        for (raw in listOf("", "[$target", "[$target] garbage", "[{model:'Zulu',input:1,output:2}]",
            "[$target,$target]", """[{"model":"Zulu","input":1,"input":2,"output":3}]""")) {
            records.raw["prices_json"] = raw
            assertThrows(JSONException::class.java) { records.storage.savePrice("Zulu", amount, amount) }
            assertThrows(JSONException::class.java) { records.storage.removePrice("Zulu") }
            assertEquals(raw, records.prices())
        }
        for (raw in listOf("{", "$budget extra", """{"currency":"USD","monthlyLimit":"oops"}""",
            """{"notifyOnExceed":"unknown"}""")) {
            records.raw["budget_json"] = raw
            assertThrows(JSONException::class.java) { records.storage.saveBudget(amount, amount) }
            assertEquals(raw, records.budget())
        }
        assertEquals(0, records.writes.get())
    }

    @Test fun concurrentFormsMergeLatestFields() {
        val records = Records()
        val form = records.storage.prices().getValue("zulu")
        val latest = withFields(""""cached":0.5,"future":[ 31.130000e-1 ]""")
        records.raw["prices_json"] = "[$other,$latest]"
        val firstReading = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondReading = CountDownLatch(1)
        val first = records.open { key ->
            records.raw[key].also {
                firstReading.countDown()
                check(releaseRead.await(5, SECONDS))
            }
        }
        val second = records.open { key -> secondReading.countDown(); records.raw[key] }
        val threads = Executors.newFixedThreadPool(2)
        try {
            val changeInput = threads.submit {
                first.savePrice("Zulu", AmountEdit("6", form.inputPerMillion), AmountEdit("9.987654321", form.outputPerMillion))
            }
            assertTrue(firstReading.await(5, SECONDS))
            val changeOutput = threads.submit {
                secondStarted.countDown()
                second.savePrice("Zulu", AmountEdit("3", form.inputPerMillion), AmountEdit("8", form.outputPerMillion))
            }
            assertTrue(secondStarted.await(5, SECONDS))
            assertFalse(secondReading.await(100, java.util.concurrent.TimeUnit.MILLISECONDS))
            releaseRead.countDown()
            changeInput.get(5, SECONDS)
            changeOutput.get(5, SECONDS)
        } finally {
            releaseRead.countDown()
            threads.shutdownNow()
        }
        val expected = JSONArray().put(JSONObject(other)).put(JSONObject(latest).put("input", 6).put("output", 8))
        assertEquals(contents(expected), contents(JSONArray(records.prices())))
        assertTrue(records.prices().contains(other))
        assertTrue(records.prices().contains("[ 31.130000e-1 ]"))
        assertEquals(budget, records.budget())
    }
}
