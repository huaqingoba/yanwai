package dev.jev.wechatmood.core

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.Normalizer

/** Shared size choices and exact arithmetic for disk retention, independent of Android. */
object RetentionSizes {
    const val BYTES_PER_MB = 1024L * 1024L
    const val MAX_MB = Long.MAX_VALUE / BYTES_PER_MB
    val PRESET_MB: List<Long> = listOf(32L, 64L, 128L, 256L, 512L, 1024L)

    fun label(maxMb: Long): String = size(maxMb, "")
    fun readable(maxMb: Long): String = size(maxMb, " ")

    private fun size(maxMb: Long, separator: String): String = if (maxMb < 1024L) {
        "$maxMb${separator}MB"
    } else {
        val gb = BigDecimal.valueOf(maxMb).divide(BigDecimal.valueOf(1024), 2, RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()
        "$gb${separator}GB"
    }

    /** Exact GB text for editing, without the rounding used for compact labels. */
    fun gbInput(maxMb: Long): String = BigDecimal.valueOf(maxMb).divide(BigDecimal.valueOf(1024))
        .stripTrailingZeros().toPlainString()

    fun parseGb(text: String): Long? {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
        if (!normalized.matches(Regex("(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"))) return null
        return runCatching {
            val gb = BigDecimal(normalized)
            if (gb.signum() <= 0) return null
            val mb = gb.multiply(BigDecimal.valueOf(1024)).setScale(0, RoundingMode.CEILING).longValueExact()
            mb.takeIf { it in 1L..MAX_MB }
        }.getOrNull()
    }

    /** Accept both legacy Int and Long wire/preferences values without truncating or wrapping. */
    fun wholeNumber(value: Any?): Long? = (value as? Number)?.let {
        runCatching { BigDecimal(it.toString()).longValueExact() }.getOrNull()
    }

    fun readMaxMb(value: Any?): Long? = wholeNumber(value)?.takeIf { it in 1L..MAX_MB }

    internal fun scaledCount(maxMb: Long, factor: Long, minimum: Int, maximum: Int): Int =
        (maxMb.coerceIn(0L, maximum.toLong()) * factor).coerceIn(minimum.toLong(), maximum.toLong()).toInt()
}
