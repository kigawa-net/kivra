package net.kigawa.kivra.db

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import net.kigawa.kivra.core.DevelopmentRunState
import net.kigawa.kivra.core.RunCompletionMode
import net.kigawa.kivra.core.RunId

/** Releasing a Pod's Run leases on a graceful stop (a rollout hands the Runs over at once). */
class LeaseReleaseAllTest {
    private val ttl = Duration.ofMinutes(5)

    @Test
    fun `releaseAll frees this owner's runs only`() = TestDb().use { db ->
        val runA = db.runs.create("task-a-${System.nanoTime()}", "test", RunCompletionMode.PR_ONLY).runId.value
        val runB = db.runs.create("task-b-${System.nanoTime()}", "test", RunCompletionMode.PR_ONLY).runId.value
        val runC = db.runs.create("task-c-${System.nanoTime()}", "test", RunCompletionMode.PR_ONLY).runId.value
        db.forceState(runA, DevelopmentRunState.DEVELOPING)
        db.forceState(runB, DevelopmentRunState.DEVELOPING)
        db.forceState(runC, DevelopmentRunState.DEVELOPING)
        val store = SqlLeaseStore(db.database)
        assertNotNull(store.acquire(RunId(runA), "pod-1", ttl, Duration.ZERO))
        assertNotNull(store.acquire(RunId(runB), "pod-1", ttl, Duration.ZERO))
        assertNotNull(store.acquire(RunId(runC), "pod-2", ttl, Duration.ZERO))

        assertEquals(2, store.releaseAll("pod-1"))
        // pod-1's runs are free (another owner can take them at once); pod-2's is not.
        assertNotNull(store.acquire(RunId(runA), "pod-3", ttl, Duration.ZERO))
        assertNotNull(store.acquire(RunId(runB), "pod-3", ttl, Duration.ZERO))
        assertNull(store.acquire(RunId(runC), "pod-3", ttl, Duration.ZERO))
    }
}
