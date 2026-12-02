package net.kigawa.kivra.selfdev.postmerge

import kotlinx.coroutines.test.runTest
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The post-merge breaker (ADR 0014 section 4): a red `main` stops the automatic merge and the intake, once. */
class PostMergeWatchTest {
    private val sha = "a".repeat(40)
    private val start = Instant.parse("2026-12-01T00:00:00Z")

    private class FixedClock(var now: Instant) : java.time.Clock() {
        override fun getZone() = java.time.ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = now
    }

    private class FakeStore : PostMergeWatchStore {
        val rows = LinkedHashMap<String, PostMergeWatchRow>()
        override fun record(runId: String, repo: String, prNumber: Int, mergeSha: String, mergedAt: Instant, deadline: Instant) {
            rows.putIfAbsent(runId, PostMergeWatchRow(runId, repo, prNumber, mergeSha, mergedAt, deadline, PostMergeWatch.STATE_PENDING))
        }
        override fun pending(now: Instant, limit: Int) =
            rows.values.filter { it.state == PostMergeWatch.STATE_PENDING }.sortedBy { it.deadline }.take(limit)
        override fun settle(runId: String, state: String, checkedAt: Instant, reasonCode: String?) {
            val row = rows[runId] ?: return
            rows[runId] = row.copy(state = state)
            lastReason = reasonCode
        }
        var lastReason: String? = null
        override fun state(runId: String) = rows[runId]?.state
        val touched = mutableListOf<String>()
        override fun greensForRecheck(checkedBefore: Instant, mergedAfter: Instant, limit: Int) = emptyList<PostMergeWatchRow>()
        override fun touchGreen(runId: String, checkedAt: Instant) {
            touched += runId
        }
    }

    private class FakeHalt : PostMergeHalt {
        val halted = mutableListOf<Pair<String, String>>()
        override fun halt(runId: String, reasonCode: String) {
            halted += runId to reasonCode
        }
    }

    private fun watch(store: PostMergeWatchStore, checks: PostMergeChecks, halt: PostMergeHalt, clock: FixedClock) =
        PostMergeWatch(store, checks, halt, clock)

    @Test
    fun `a red main halts the automatic merge and the intake once`() = runTest {
        val store = FakeStore()
        val halt = FakeHalt()
        val clock = FixedClock(start)
        val w = watch(store, { _, _ -> CheckResult.Failed(listOf("test-h2")) }, halt, clock)
        w.record("run-1", "kigawa-net/kivra", 42, sha)
        assertEquals(1, w.tick())
        assertEquals(listOf("run-1" to PostMergeWatch.REASON_MAIN_CI_RED), halt.halted)
        assertEquals(PostMergeWatch.STATE_RED, store.state("run-1"))
        assertEquals(PostMergeWatch.REASON_MAIN_CI_RED, store.lastReason)
        assertEquals(0, w.tick()) // settled rows are never read again
        assertEquals(1, halt.halted.size)
    }

    @Test
    fun `a green main settles without halting`() = runTest {
        val store = FakeStore()
        val halt = FakeHalt()
        val w = watch(store, { _, _ -> CheckResult.Passed }, halt, FixedClock(start))
        w.record("run-1", "kigawa-net/kivra", 42, sha)
        assertEquals(1, w.tick())
        assertEquals(PostMergeWatch.STATE_GREEN, store.state("run-1"))
        assertTrue(halt.halted.isEmpty())
    }

    @Test
    fun `running checks stay pending until the window ends`() = runTest {
        val store = FakeStore()
        val halt = FakeHalt()
        val clock = FixedClock(start)
        val w = watch(store, { _, _ -> CheckResult.Running }, halt, clock)
        w.record("run-1", "kigawa-net/kivra", 42, sha)
        assertEquals(0, w.tick())
        assertEquals(PostMergeWatch.STATE_PENDING, store.state("run-1"))

        clock.now = start.plus(Duration.ofMinutes(61))
        assertEquals(1, w.tick())
        assertEquals(PostMergeWatch.STATE_EXPIRED, store.state("run-1"))
        assertEquals(PostMergeWatch.REASON_WATCH_WINDOW_ENDED, store.lastReason)
        assertTrue(halt.halted.isEmpty())
    }

    @Test
    fun `an unreadable answer is never treated as success`() = runTest {
        val store = FakeStore()
        val halt = FakeHalt()
        val clock = FixedClock(start)
        val w = watch(store, { _, _ -> CheckResult.Unreadable("NETWORK") }, halt, clock)
        w.record("run-1", "kigawa-net/kivra", 42, sha)
        assertEquals(0, w.tick())
        assertEquals(PostMergeWatch.STATE_PENDING, store.state("run-1"))
        clock.now = start.plus(Duration.ofMinutes(61))
        assertEquals(1, w.tick())
        assertEquals(PostMergeWatch.STATE_EXPIRED, store.state("run-1"))
        assertEquals(PostMergeWatch.REASON_UNREADABLE, store.lastReason)
    }

    @Test
    fun `a main that turns red late is still stopped, with its own reason`() = runTest {
        val store = FakeStore()
        val halt = FakeHalt()
        val clock = FixedClock(start)
        store.rows["run-1"] = PostMergeWatchRow("run-1", "kigawa-net/kivra", 42, sha, start, start.plus(Duration.ofMinutes(60)), PostMergeWatch.STATE_GREEN)
        // The recheck pass reads the store's GREEN rows; the plain fake returns none, so expose the row here.
        val greenStore = object : PostMergeWatchStore by store {
            override fun greensForRecheck(checkedBefore: Instant, mergedAfter: Instant, limit: Int) =
                listOf(store.rows.getValue("run-1"))
        }
        val watch = PostMergeWatch(greenStore, { _, _ -> CheckResult.Failed(listOf("test-h2")) }, halt, clock)
        clock.now = start.plus(Duration.ofHours(2))
        assertEquals(1, watch.tickRecheck())
        assertEquals(listOf("run-1" to PostMergeWatch.REASON_MAIN_CI_RED_LATE), halt.halted)
        assertEquals(PostMergeWatch.REASON_MAIN_CI_RED_LATE, store.lastReason)
        assertTrue(halt.halted.isNotEmpty())
    }

    @Test
    fun `a green recheck touches the row and halts nothing`() = runTest {
        val store = FakeStore()
        val halt = FakeHalt()
        val clock = FixedClock(start)
        val row = PostMergeWatchRow("run-1", "kigawa-net/kivra", 42, sha, start, start.plus(Duration.ofMinutes(60)), PostMergeWatch.STATE_GREEN)
        val greenStore = object : PostMergeWatchStore by store {
            override fun greensForRecheck(checkedBefore: Instant, mergedAfter: Instant, limit: Int) = listOf(row)
        }
        val watch = PostMergeWatch(greenStore, { _, _ -> CheckResult.Passed }, halt, clock)
        clock.now = start.plus(Duration.ofHours(2))
        assertEquals(1, watch.tickRecheck())
        assertEquals(listOf("run-1"), store.touched)
        assertTrue(halt.halted.isEmpty())
    }

    @Test
    fun `recording the same run twice keeps one row`() = runTest {
        val store = FakeStore()
        val w = watch(store, { _, _ -> CheckResult.Running }, FakeHalt(), FixedClock(start))
        w.record("run-1", "kigawa-net/kivra", 42, sha)
        w.record("run-1", "kigawa-net/kivra", 42, sha)
        assertEquals(1, store.rows.size)
        assertNull(store.lastReason)
    }
}
