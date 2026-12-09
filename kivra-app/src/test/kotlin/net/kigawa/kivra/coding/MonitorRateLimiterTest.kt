package net.kigawa.kivra.coding

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The fixed one-second windows of [MonitorRateLimiter] (ADR 0012 section 2.1, U-10). The clock is moved by hand, so no test depends on real time.
 */
class MonitorRateLimiterTest {
    private class ManualClock(var millis: Long = 0L) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.ofEpochMilli(millis)

        fun advance(deltaMillis: Long) {
            millis += deltaMillis
        }
    }

    @Test
    fun defaultLimitIsFivePerSecondAndResetsInTheNextSecond() {
        val clock = ManualClock()
        val limiter = MonitorRateLimiter(clock = clock)

        repeat(MonitorRateLimiter.DEFAULT_LIMIT_PER_SECOND) { assertTrue(limiter.allow("attempt-1")) }
        assertFalse(limiter.allow("attempt-1"))

        clock.advance(999)
        assertFalse(limiter.allow("attempt-1"))

        clock.advance(1)
        assertTrue(limiter.allow("attempt-1"))
    }

    @Test
    fun windowsAreIndependentPerAttempt() {
        val clock = ManualClock()
        val limiter = MonitorRateLimiter(clock = clock, limitPerSecond = 2)

        assertTrue(limiter.allow("attempt-1"))
        assertTrue(limiter.allow("attempt-1"))
        assertFalse(limiter.allow("attempt-1"))

        assertTrue(limiter.allow("attempt-2"))
        assertTrue(limiter.allow("attempt-2"))
        assertFalse(limiter.allow("attempt-2"))
    }

    @Test
    fun rejectsNonPositiveArguments() {
        val clock = ManualClock()

        assertFailsWith<IllegalArgumentException> { MonitorRateLimiter(clock = clock, limitPerSecond = 0) }
        assertFailsWith<IllegalArgumentException> { MonitorRateLimiter(clock = clock, maxTrackedAttempts = 0) }
    }

    @Test
    fun droppsEndedWindowsAndRefusesNewAttemptsWhileFullOfOpenWindows() {
        val clock = ManualClock()
        val limiter = MonitorRateLimiter(clock = clock, limitPerSecond = 5, maxTrackedAttempts = 2)

        assertTrue(limiter.allow("attempt-a"))
        clock.advance(500)
        assertTrue(limiter.allow("attempt-b"))

        // Both windows are open at 500 ms, so a third attempt is refused rather than growing the map.
        clock.advance(400)
        assertFalse(limiter.allow("attempt-c"))

        // At 1000 ms the window of attempt-a has ended and is dropped to make room; attempt-b is still open.
        clock.advance(100)
        assertTrue(limiter.allow("attempt-c"))

        // The map now holds attempt-b and attempt-c, both open, so a fourth attempt is refused.
        assertFalse(limiter.allow("attempt-d"))
    }
}
