package jp.nuits.muse.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OverallLimitTest {
    private val graceMs = graceTimeoutMs(DEFAULT_OVERALL_GRACE_SEC)

    @Test fun beforeTheLimitNever() {
        assertFalse(overallDue(299_999, 300_000, busy = false, graceMs = graceMs))
        assertFalse(overallDue(299_999, 300_000, busy = true, graceMs = 0L))
    }

    @Test fun zeroGraceEndsAtTheLimitEvenWhenBusy() {
        assertTrue(overallDue(300_000, 300_000, busy = true))
        assertTrue(overallDue(300_000, 300_000, busy = false))
    }

    @Test fun atTheLimitWhenQuietEndsImmediately() {
        assertTrue(overallDue(300_000, 300_000, busy = false, graceMs = graceMs))
    }

    @Test fun waitsWhileMuseSpeaksUpToGraceCeiling() {
        assertFalse(overallDue(300_000, 300_000, busy = true, graceMs = graceMs))
        assertFalse(overallDue(300_000 + graceMs - 1, 300_000, busy = true, graceMs = graceMs))
        assertTrue(overallDue(300_000 + graceMs, 300_000, busy = true, graceMs = graceMs))
    }

    @Test fun graceTimeoutValidatesNonNegativeFiniteSeconds() {
        assertEquals(0L, graceTimeoutMs(0.0))
        assertEquals(120_000L, graceTimeoutMs(120.0))
        assertThrows(IllegalArgumentException::class.java) { graceTimeoutMs(-1.0) }
        assertThrows(IllegalArgumentException::class.java) { graceTimeoutMs(Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { graceTimeoutMs(Double.POSITIVE_INFINITY) }
    }
}
