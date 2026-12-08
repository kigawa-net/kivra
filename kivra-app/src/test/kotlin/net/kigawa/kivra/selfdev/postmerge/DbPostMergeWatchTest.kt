package net.kigawa.kivra.selfdev.postmerge

import net.kigawa.kivra.db.TestDb
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** V65 `selfdev_post_merge_watch` on H2 (MariaDB with `KIVRA_TEST_DB=mariadb`). */
class DbPostMergeWatchTest {
    private val sha = "b".repeat(40)
    private val t0 = Instant.parse("2026-12-01T00:00:00Z")

    @Test
    fun `a recorded merge is pending and closes once`() = TestDb().use { db ->
        val store = DbPostMergeWatchStore(db.database)
        store.record("run-1", "kigawa-net/kivra", 42, sha, t0, t0.plusSeconds(3600))
        store.record("run-1", "kigawa-net/kivra", 42, sha, t0, t0.plusSeconds(3600)) // idempotent on the run
        assertEquals(PostMergeWatch.STATE_PENDING, store.state("run-1"))
        val pending = store.pending(t0, 10)
        assertEquals(1, pending.size)
        assertEquals(42, pending.single().prNumber)
        assertEquals(sha, pending.single().mergeSha)

        store.settle("run-1", PostMergeWatch.STATE_RED, t0.plusSeconds(60), PostMergeWatch.REASON_MAIN_CI_RED)
        assertEquals(PostMergeWatch.STATE_RED, store.state("run-1"))
        assertEquals(PostMergeWatch.REASON_MAIN_CI_RED, store.reasonCode("run-1"))
        assertEquals(emptyList(), store.pending(t0.plusSeconds(120), 10))
    }

    @Test
    fun `pending rows are oldest deadline first and honour the limit`() = TestDb().use { db ->
        val store = DbPostMergeWatchStore(db.database)
        store.record("run-a", "kigawa-net/kivra", 1, sha, t0, t0.plusSeconds(3600))
        store.record("run-b", "kigawa-net/kivra", 2, sha, t0, t0.plusSeconds(1800))
        store.record("run-c", "kigawa-net/kivra", 3, sha, t0, t0.plusSeconds(2700))
        assertEquals(listOf("run-b", "run-c"), store.pending(t0, 2).map { it.runId })
    }

    @Test
    fun `the summary counts watching and red rows and names the last red`() = TestDb().use { db ->
        val store = DbPostMergeWatchStore(db.database)
        store.record("run-red", "kigawa-net/kivra", 1, "c".repeat(40), t0, t0.plusSeconds(3600))
        store.settle("run-red", PostMergeWatch.STATE_RED, t0.plusSeconds(120), PostMergeWatch.REASON_MAIN_CI_RED)
        store.record("run-watch", "kigawa-net/kivra", 2, "d".repeat(40), t0, t0.plusSeconds(3600))
        val summary = store.summary(t0.plusSeconds(600))
        assertEquals(1, summary.watching)
        assertEquals(1, summary.redLast24h)
        assertEquals(PostMergeWatch.REASON_MAIN_CI_RED, summary.lastReasonCode)
        assertEquals("c".repeat(40), summary.lastMergeSha)
        // Outside the 24 hour window the red is no longer counted.
        assertEquals(0, store.summary(t0.plusSeconds(25 * 3600)).redLast24h)
    }

    @Test
    fun `green rows are rechecked after the interval inside the window only`() = TestDb().use { db ->
        val store = DbPostMergeWatchStore(db.database)
        store.record("run-1", "kigawa-net/kivra", 1, sha, t0, t0.plusSeconds(3600))
        store.settle("run-1", PostMergeWatch.STATE_GREEN, t0.plusSeconds(60))
        // Within the 24 hour window and past the 30 minute interval: a candidate.
        assertEquals(listOf("run-1"), store.greensForRecheck(t0.plusSeconds(10 * 60), t0.minusSeconds(24 * 3600), 10).map { it.runId })
        // Checked less than 30 minutes ago: not a candidate yet.
        assertEquals(emptyList(), store.greensForRecheck(t0.plusSeconds(30), t0.minusSeconds(24 * 3600), 10))
        // Older than the window: never again.
        assertEquals(emptyList(), store.greensForRecheck(t0.plusSeconds(60 * 60), t0.plusSeconds(3600), 10))

        store.touchGreen("run-1", t0.plusSeconds(20 * 60))
        // The touch moves the last check: at 45 minutes (25 after it) it is still inside the 30 minute interval.
        assertEquals(emptyList(), store.greensForRecheck(t0.plusSeconds(15 * 60), t0.minusSeconds(24 * 3600), 10))
        // At 55 minutes the check at 20 minutes is 35 minutes old: a candidate again.
        assertEquals(listOf("run-1"), store.greensForRecheck(t0.plusSeconds(25 * 60), t0.minusSeconds(24 * 3600), 10).map { it.runId })
    }

    @Test
    fun `an unknown run has no state and settling it is a no-op`() = TestDb().use { db ->
        val store = DbPostMergeWatchStore(db.database)
        assertNull(store.state("missing"))
        store.settle("missing", PostMergeWatch.STATE_GREEN, t0)
        assertNull(store.state("missing"))
    }
}
