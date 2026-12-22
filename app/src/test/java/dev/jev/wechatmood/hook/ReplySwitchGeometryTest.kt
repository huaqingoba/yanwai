package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplySwitchGeometryTest {
    @Test fun normalMetricsScaleAtEveryPhoneDensity() {
        for (density in 1..3) {
            assertEquals(ReplySwitchGeometry.Metrics(46 * density, 28 * density, 22 * density, 3 * density, 10 * density),
                ReplySwitchGeometry.metrics(compact = false, density.toFloat()))
        }
    }

    @Test fun compactMetricsScaleAtEveryPhoneDensity() {
        for (density in 1..3) {
            assertEquals(ReplySwitchGeometry.Metrics(34 * density, 20 * density, 14 * density, 3 * density, 10 * density),
                ReplySwitchGeometry.metrics(compact = true, density.toFloat()))
        }
    }

    @Test fun fractionalDensitiesRoundEachDimensionToTheNearestPixel() {
        assertEquals(ReplySwitchGeometry.Metrics(58, 35, 28, 4, 13), ReplySwitchGeometry.metrics(false, 1.25f))
        assertEquals(ReplySwitchGeometry.Metrics(43, 25, 18, 4, 13), ReplySwitchGeometry.metrics(true, 1.25f))
        assertEquals(ReplySwitchGeometry.Metrics(69, 42, 33, 5, 15), ReplySwitchGeometry.metrics(false, 1.5f))
        assertEquals(ReplySwitchGeometry.Metrics(51, 30, 21, 5, 15), ReplySwitchGeometry.metrics(true, 1.5f))
    }

    @Test fun endpointsAndMidpointKeepTheThumbInsideTheTrackWithEqualInsets() {
        for (compact in listOf(false, true)) for (density in listOf(1f, 1.25f, 2f, 3f)) {
            val metrics = ReplySwitchGeometry.metrics(compact, density)
            val radius = metrics.thumbDiameter / 2f
            for (left in listOf(-31, 0, 19, 800)) {
                assertEquals(left + metrics.inset + radius,
                    ReplySwitchGeometry.thumbCenterX(left, metrics, 0f), .0001f)
                assertEquals(left + metrics.trackWidth - metrics.inset - radius,
                    ReplySwitchGeometry.thumbCenterX(left, metrics, 1f), .0001f)
                assertEquals(left + metrics.trackWidth / 2f,
                    ReplySwitchGeometry.thumbCenterX(left, metrics, .5f), .0001f)
            }
        }
    }

    @Test fun travelMatchesTheAvailableSpaceAndEveryAnimationFrameMovesMonotonically() {
        for (compact in listOf(false, true)) for (density in listOf(1f, 1.25f, 2f, 3f)) {
            val metrics = ReplySwitchGeometry.metrics(compact, density)
            assertEquals(metrics.trackWidth - 2 * metrics.inset - metrics.thumbDiameter, metrics.travel)
            if (density == 1f) assertEquals(if (compact) 14 else 18, metrics.travel)
            val frames = (0..100).map { ReplySwitchGeometry.thumbCenterX(17, metrics, it / 100f) }
            assertEquals(metrics.travel.toFloat(), frames.last() - frames.first(), .0001f)
            assertTrue(frames.zipWithNext().all { (before, after) -> after > before })
            assertTrue(frames.reversed().zipWithNext().all { (before, after) -> after < before })
        }
    }

    @Test fun outOfRangeFractionsClampToTheirRespectiveEndpoints() {
        for (compact in listOf(false, true)) for (density in listOf(1f, 2f, 3f)) {
            val metrics = ReplySwitchGeometry.metrics(compact, density)
            for (fraction in listOf(-.01f, -1f, -100f, Float.NEGATIVE_INFINITY)) {
                assertEquals(ReplySwitchGeometry.thumbCenterX(25, metrics, 0f),
                    ReplySwitchGeometry.thumbCenterX(25, metrics, fraction), 0f)
            }
            for (fraction in listOf(1.01f, 2f, 100f, Float.POSITIVE_INFINITY)) {
                assertEquals(ReplySwitchGeometry.thumbCenterX(25, metrics, 1f),
                    ReplySwitchGeometry.thumbCenterX(25, metrics, fraction), 0f)
            }
        }
    }

    @Test fun checkedStatesSnapExactlyToTheAnimationEndpoints() {
        assertEquals(0f, ReplySwitchGeometry.fraction(false), 0f)
        assertEquals(1f, ReplySwitchGeometry.fraction(true), 0f)
    }

    @Test fun labelSpaceAlwaysReservesBothPaddingsTheTrackAndItsGap() {
        for (compact in listOf(false, true)) for (density in 1..3) {
            val metrics = ReplySwitchGeometry.metrics(compact, density.toFloat())
            val paddingLeft = 6 * density
            val paddingRight = 8 * density
            for (labelWidth in listOf(0, 1, 20, 60, 220)) {
                val width = paddingLeft + labelWidth + metrics.gap + metrics.trackWidth + paddingRight
                assertEquals(labelWidth,
                    ReplySwitchGeometry.labelWidth(width, paddingLeft, paddingRight, metrics))
                assertTrue(paddingLeft + labelWidth <= width - paddingRight - metrics.trackWidth - metrics.gap)
            }
            for (width in listOf(0, 1, metrics.trackWidth, metrics.trackWidth + metrics.gap)) {
                assertEquals(0, ReplySwitchGeometry.labelWidth(width, paddingLeft, paddingRight, metrics))
            }
        }
    }
}
