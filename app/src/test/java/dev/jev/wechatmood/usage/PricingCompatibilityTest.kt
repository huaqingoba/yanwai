package dev.jev.wechatmood.usage

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.time.LocalDateTime
import java.time.ZoneId

/** Historical wire samples are literals: a changed current encoder cannot rewrite the fixtures. */
@RunWith(Parameterized::class)
class PricingCompatibilityTest(private val sample: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "legacy price {index}")
        fun samples() = listOf(
            """{"model":"legacy","input":2,"output":8}""",
            """{"model":"legacy","input":2,"cached":0,"output":8,"offPeak":{"enabled":true,"startMinute":30,"endMinute":510,"percent":50}}""",
            """{"model":"legacy","currency":"USD","input":2,"cached":0.5,"output":8,"offPeak":{"enabled":false,"percent":50}}""",
            """{"model":"legacy","currency":"USD","input":2,"cached":0.5,"output":8,"timeRules":[{"startMinute":1320,"endMinute":120,"percent":150,"useBeijingTime":false}]}""",
            """{"model":"legacy","input":0,"cached":0,"output":0,"future":{"basis":"per-million","precision":1.234567890123456789}}""",
        ).map { arrayOf(it) }
    }

    @Test fun readSaveReopenPreservesEveryBillingOutcome() {
        val raw = mutableMapOf("prices_json" to "[$sample]")
        fun open() = PricingStorage(raw::get) { key, value -> raw[key] = value }
        val before = open().prices().getValue("legacy")
        // Force actual writes in both directions, then reopen through the storage reader.
        open().savePrice(" LEGACY ", AmountEdit((before.inputPerMillion + 1).toString(), before.inputPerMillion),
            AmountEdit(before.outputPerMillion.toString(), before.outputPerMillion))
        val temporary = open().prices().getValue("legacy")
        open().savePrice("legacy", AmountEdit(before.inputPerMillion.toString(), temporary.inputPerMillion),
            AmountEdit(before.outputPerMillion.toString(), temporary.outputPerMillion))
        val after = open().prices().getValue("legacy")
        assertEquals(before, after)
        for (zone in listOf(ZoneId.of("Asia/Shanghai"), ZoneId.of("America/New_York"))) {
            for (minute in listOf(0, 29, 30, 119, 120, 509, 510, 1319, 1320, 1439)) {
                val at = LocalDateTime.of(2026, 1, 2, minute / 60, minute % 60).atZone(zone).toInstant().toEpochMilli()
                for (cached in listOf(null, 0L, 250_000L, 1_000_000L)) {
                    val usage = TokenUsage(input = 1_000_000, output = 500_000, cached = cached)
                    assertEquals("$zone/$minute/$cached", before.calculate(at, usage, zone), after.calculate(at, usage, zone))
                }
            }
        }
        assertEquals(before.summaryText(), after.summaryText())
    }
}
