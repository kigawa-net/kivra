package net.kigawa.kivra.db

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The circuit breaker's automatic resume (ADR 0011 addendum 2026-12-04): the cooldown and the daily cap, on H2 by default.
 */
class SelfDevAutopilotBreakerTest {

    private val t0 = Instant.parse("2026-12-04T00:00:00Z")
    private val cooldown = Duration.ofMinutes(30)

    private fun TestDb.control(at: Instant) = SelfDevAutopilotControlRepository(database, Clock.fixed(at, ZoneOffset.UTC))

    private fun TestDb.openBreaker(at: Instant) = control(at).recordRunOutcome(succeeded = false, maxConsecutiveFailures = 1)

    @Test
    fun `the automatic resume waits for the cooldown and opens no earlier`() = TestDb().use { db ->
        db.openBreaker(t0)
        assertTrue(db.control(t0).read().breakerOpen)

        assertFalse(db.control(t0.plus(cooldown).minusSeconds(1)).autoResumeBreakerIfDue(cooldown, 3))
        assertTrue(db.control(t0).read().breakerOpen)

        assertTrue(db.control(t0.plus(cooldown)).autoResumeBreakerIfDue(cooldown, 3))
        val after = db.control(t0.plus(cooldown)).read()
        assertFalse(after.breakerOpen)
        assertEquals(0, after.consecutiveFailures)
        // Nothing to resume once it is closed.
        assertFalse(db.control(t0.plus(cooldown).plusSeconds(60)).autoResumeBreakerIfDue(cooldown, 3))
    }

    @Test
    fun `an operator reset also prevents the automatic resume`() = TestDb().use { db ->
        db.openBreaker(t0)
        db.control(t0).resetBreaker()
        assertFalse(db.control(t0.plus(cooldown).plusSeconds(60)).autoResumeBreakerIfDue(cooldown, 3))
        assertFalse(db.control(t0).read().breakerOpen)
    }

    @Test
    fun `the daily cap stops a persistent failure from resetting the breaker forever`() = TestDb().use { db ->
        var now = t0
        db.openBreaker(now)
        repeat(3) { attempt ->
            now = now.plus(cooldown)
            assertTrue(db.control(now).autoResumeBreakerIfDue(cooldown, 3), "resume ${attempt + 1} should happen")
            db.openBreaker(now)
        }
        now = now.plus(cooldown)
        assertFalse(db.control(now).autoResumeBreakerIfDue(cooldown, 3))
        assertTrue(db.control(now).read().breakerOpen)
    }

    @Test
    fun `a success resets the count but does not close an open breaker`() = TestDb().use { db ->
        db.openBreaker(t0)
        db.control(t0).recordRunOutcome(succeeded = true, maxConsecutiveFailures = 1)
        val after = db.control(t0).read()
        assertTrue(after.breakerOpen)
        assertEquals(0, after.consecutiveFailures)
        // The opened-at survives a success, so the cooldown still applies from the opening.
        assertTrue(db.control(t0.plus(cooldown)).autoResumeBreakerIfDue(cooldown, 3))
    }

}
