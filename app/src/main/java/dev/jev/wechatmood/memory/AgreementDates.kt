package dev.jev.wechatmood.memory

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

internal data class AgreementDue(val at: Long, val allDay: Boolean, val model: Boolean = false)

/** Only explicit, unambiguous source dates become suggestions. Never anchor to tidy time. */
internal object AgreementDates {
    private val fullDate = Regex("(?<![0-9])([12][0-9]{3})[-年/.]([0-9]{1,2})[-月/.]([0-9]{1,2})日?(?![0-9])")
    private val monthDay = Regex("(?<![0-9])([0-9]{1,2})(?:月|/)([0-9]{1,2})[日号]?(?![0-9])")
    private val relative = Regex("大后天|后天|明天|今天|今日")
    private val weekday = Regex("(下周|下星期|下礼拜|本周|这周|周|星期|礼拜)([一二三四五六日天])")
    private val clock = Regex("(?<![0-9])([0-9]{1,2}):([0-9]{2})(?![0-9])")
    private val vague = Regex("下次|改天|过几天|几天后|下个月|下周(?![一二三四五六日天])|下星期(?![一二三四五六日天])|下礼拜(?![一二三四五六日天])|月底|月初|周末|左右|大概|或|或者|到.*[日号]|至.*[日号]")
    private val historical = Regex("去年|前年|昨天|前天|上周|上个月|曾经|当时")
    private val modelOnlyTime = Regex("下次|改天|过几天|几天后|下个月|下周(?![一二三四五六日天])|下礼拜(?![一二三四五六日天])|下星期(?![一二三四五六日天])|月底|月初|周末|左右|大概|一两天后|这两天|过阵子|回头")

    /** The model may suggest a date only for a vague source phrase; the caller still asks the user. */
    fun modelSuggestion(value: Any?, allDayValue: Any?, sources: List<MemoryMessage>, now: Long,
        zone: ZoneId): AgreementDue? {
        val raw = value as? String ?: return null
        if (allDayValue != null && allDayValue !is Boolean) return null
        if (raw.length !in 1..64 || sources.none { it.complete && it.image == null && modelOnlyTime.containsMatchIn(it.text) })
            return null
        return try {
            val dateOnly = runCatching { LocalDate.parse(raw).atStartOfDay(zone).toInstant().toEpochMilli() }.getOrNull()
            val at = dateOnly ?: OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            val allDay = (allDayValue as? Boolean) ?: (dateOnly != null)
            if (dateOnly != null && !allDay) return null
            val date = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
            val sourceTime = sources.filter { it.complete && it.image == null && it.time > 0 }.maxOfOrNull { it.time }
                ?: return null
            val sourceDate = Instant.ofEpochMilli(sourceTime).atZone(zone).toLocalDate()
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            if (date.isBefore(sourceDate) || date.isBefore(today) || date.isAfter(sourceDate.plusYears(5))) return null
            AgreementDue(if (allDay) date.atStartOfDay(zone).toInstant().toEpochMilli() else at, allDay, model = true)
        } catch (_: java.time.DateTimeException) { null }
    }

    fun suggest(fact: MemoryFact, kind: AgreementKind, now: Long, zone: ZoneId): AgreementDue? {
        val primary = FactEvidence.recorded(fact).firstOrNull { it.id == fact.messageId } ?: return null
        val sources = listOfNotNull(fact.proposal?.let(FactEvidenceSource::from),
            fact.question?.let(FactEvidenceSource::from), primary)
        val parsed = sources.mapNotNull { source ->
            if (source.time <= 0 || vague.containsMatchIn(source.quote) || historical.containsMatchIn(source.quote)) return@mapNotNull null
            val anchor = Instant.ofEpochMilli(source.time).atZone(zone).toLocalDate()
            parse(source.quote, anchor, kind == AgreementKind.DATE,
                Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), zone)
        }.distinct()
        return parsed.singleOrNull()
    }

    private fun parse(text: String, anchor: LocalDate, recurring: Boolean, today: LocalDate, zone: ZoneId): AgreementDue? {
        val dates = mutableListOf<LocalDate>()
        val full = fullDate.findAll(text).toList()
        try {
            full.forEach { match ->
                val sourceDate = LocalDate.of(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
                if (recurring) {
                    var year = today.year
                    if (recurringDate(year, sourceDate.monthValue, sourceDate.dayOfMonth) < today) year++
                    dates += recurringDate(year, sourceDate.monthValue, sourceDate.dayOfMonth)
                } else dates += sourceDate
            }
            monthDay.findAll(text).filter { match -> full.none { match.range.first in it.range } }.forEach { match ->
                val month = match.groupValues[1].toInt()
                val day = match.groupValues[2].toInt()
                var year = if (recurring) today.year else anchor.year
                // Leap-day anniversaries stay on Feb 29, rather than silently moving to Feb 28.
                if (recurring) while (!java.time.Year.isLeap(year.toLong()) && month == 2 && day == 29) year++
                var date = recurringDate(year, month, day)
                val reference = if (recurring) today else anchor
                if (date < reference) {
                    year++
                    date = recurringDate(year, month, day)
                }
                dates += date
            }
            relative.findAll(text).forEach { dates += anchor.plusDays(when (it.value) {
                "大后天" -> 3; "后天" -> 2; "明天" -> 1; else -> 0
            }) }
            weekday.findAll(text).forEach { match ->
                val day = DayOfWeek.of("一二三四五六日".indexOf(match.groupValues[2].replace('天', '日')) + 1)
                dates += when (match.groupValues[1]) {
                    "下周", "下星期", "下礼拜" -> anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusWeeks(1).with(day)
                    "本周", "这周" -> anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).with(day)
                    else -> anchor.with(TemporalAdjusters.nextOrSame(day))
                }
            }
            val date = dates.distinct().singleOrNull() ?: return null
            if (!recurring && date.isBefore(today)) return null
            val times = clock.findAll(text).map { LocalTime.of(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }.distinct().toList()
            if (times.size > 1) return null
            // Do not discard an unparsed verbal time and silently call it an all-day event.
            if (times.isEmpty() && Regex("点|时[0-9半一二三四五六七八九十]|上午|下午|晚上|中午|早上|凌晨").containsMatchIn(text)) return null
            val time = times.singleOrNull()
            val local = date.atTime(time ?: LocalTime.MIDNIGHT)
            // A nonexistent or repeated wall-clock time needs a human choice around DST changes.
            if (time != null && zone.rules.getValidOffsets(local).size != 1) return null
            return AgreementDue(local.atZone(zone).toInstant().toEpochMilli(), time == null)
        } catch (_: java.time.DateTimeException) { return null }
    }

    private fun recurringDate(year: Int, month: Int, day: Int): LocalDate {
        var selectedYear = year
        while (!java.time.Year.isLeap(selectedYear.toLong()) && month == 2 && day == 29) selectedYear++
        return LocalDate.of(selectedYear, month, day)
    }
}
