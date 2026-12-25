package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class RetentionSizesTest {
    @Test fun presetsAndLabelsShareBinaryGbFormatting() {
        assertEquals(listOf(32L, 64L, 128L, 256L, 512L, 1024L), RetentionSizes.PRESET_MB)
        assertEquals("32MB", RetentionSizes.label(32))
        assertEquals("512MB", RetentionSizes.label(512))
        assertEquals("1GB", RetentionSizes.label(1024))
        assertEquals("1.5GB", RetentionSizes.label(1536))
        assertEquals("2GB", RetentionSizes.label(2048))
        assertEquals("32 MB", RetentionSizes.readable(32))
        assertEquals("1 GB", RetentionSizes.readable(1024))
        assertEquals("1.5 GB", RetentionSizes.readable(1536))
        assertEquals("1.51GB", RetentionSizes.label(1546))
    }

    @Test fun gbParsingUsesDecimalCeilingAndAcceptsFullwidthWhitespace() {
        assertEquals(1024L, RetentionSizes.parseGb("1"))
        assertEquals(1536L, RetentionSizes.parseGb("1.5"))
        assertEquals(256L, RetentionSizes.parseGb("0.25"))
        assertEquals(2048L, RetentionSizes.parseGb("2.0"))
        assertEquals(2L, RetentionSizes.parseGb("0.001"))
        assertEquals(1024L, RetentionSizes.parseGb("　１．０　"))
        assertEquals(2_097_152L, RetentionSizes.parseGb("2048"))
        assertEquals(RetentionSizes.MAX_MB, RetentionSizes.parseGb(
            java.math.BigDecimal.valueOf(RetentionSizes.MAX_MB).divide(java.math.BigDecimal.valueOf(1024)).toPlainString()))
    }

    @Test fun gbParsingRejectsNonPositiveMalformedScientificAndByteOverflowingSizes() {
        for (input in listOf("", " ", "0", "0.0", "-1", "+1", "1e3", "NaN", "Infinity", "abc", "1,5"))
            assertNull(input, RetentionSizes.parseGb(input))
        assertNull(RetentionSizes.parseGb("999999999999999999999999999999999999999999999999999999"))
        assertNull(RetentionSizes.parseGb(java.math.BigDecimal.valueOf(RetentionSizes.MAX_MB + 1)
            .divide(java.math.BigDecimal.valueOf(1024)).toPlainString()))
    }

    @Test fun pickerOptionsAreIdenticalInOrderAndMarkCustomCurrentSizes() {
        val cache = RetentionPickerOptions(RetentionPickerOptions.Kind.CACHE, 2048)
        val history = RetentionPickerOptions(RetentionPickerOptions.Kind.HISTORY, 2048)
        assertEquals(6, cache.labels.size - 1)
        assertEquals(cache.labels.last(), history.labels.last())
        assertEquals("自定义（GB）…", cache.labels.last())
        assertEquals(6, cache.selectedIndex)
        assertEquals("5,000 条 · 32MB", cache.labels.first())
        assertEquals("200,000 条 · 1GB", cache.labels[5])
        assertEquals("32 MB · 3,200 条", history.labels.first())
        assertEquals("1 GB · 102,400 条", history.labels[5])
        assertEquals("单位 GB，例如 1.5（无上限）", RetentionPickerOptions.INPUT_HINT)
    }
}
