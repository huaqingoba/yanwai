package dev.jev.wechatmood.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelBlurTest {
    @Test fun zeroRadiusReturnsAnIndependentUnchangedCopy() {
        val pixels = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
        val result = PanelBlur.boxBlur(pixels, 2, 1, 0)
        assertArrayEquals(pixels, result)
        assertNotSame(pixels, result)
    }

    @Test fun boxBlurPreservesDimensionsAndSoftensEdgesWithClampedBorders() {
        val pixels = intArrayOf(0xFFFF0000.toInt(), 0xFF0000FF.toInt(), 0xFF0000FF.toInt())
        val result = PanelBlur.boxBlur(pixels, 3, 1, 1)
        assertEquals(pixels.size, result.size)
        assertFalse(result.contentEquals(pixels))
        assertEquals(255, result.first() ushr 24)
        assertTrue(result.first() ushr 16 and 255 in 1..254)
    }

    @Test fun invalidDimensionsAreRejectedAndLargeRadiusIsBounded() {
        assertThrows(IllegalArgumentException::class.java) { PanelBlur.boxBlur(intArrayOf(1), 0, 1, 1) }
        assertThrows(IllegalArgumentException::class.java) { PanelBlur.boxBlur(intArrayOf(1), 2, 1, 1) }
        assertEquals(4, PanelBlur.boxBlur(intArrayOf(0xFF000000.toInt(), -1, -1, -1), 2, 2, 1_000).size)
    }
}
