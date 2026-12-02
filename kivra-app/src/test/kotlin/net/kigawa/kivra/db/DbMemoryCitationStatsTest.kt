package net.kigawa.kivra.db

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.exposed.sql.transactions.transaction

/** The memory adoption readout (design #6 section 8.1): MEMORY_CITATIONS events summed over the window, counts only. */
class DbMemoryCitationStatsTest {
    private val t0 = Instant.parse("2026-12-01T00:00:00Z")

    private fun append(db: TestDb, runId: String, at: Instant, payload: String) {
        transaction(db.database) {
            execUpdate(
                "INSERT INTO audit_events (event_id, run_id, seq, occurred_at, actor, action, result, payload, hash) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "01H${System.nanoTime()}".take(26).padEnd(26, '0'), runId, System.nanoTime(), at.atZone(java.time.ZoneOffset.UTC).toLocalDateTime(),
                "system:coding-runtime", "MEMORY_CITATIONS", "REPORTED", payload, "0".repeat(64),
            )
        }
    }

    @Test
    fun `the window sums the citation counts and ignores other events`() = TestDb().use { db ->
        val run = db.runs.create("task-${System.nanoTime()}", "test", net.kigawa.kivra.core.RunCompletionMode.PR_ONLY).runId.value
        append(db, run, t0.plusSeconds(60), """{"total":3,"served":2,"unknown":1}""")
        append(db, run, t0.plusSeconds(120), """{"total":1,"served":1,"unknown":0}""")
        transaction(db.database) {
            execUpdate(
                "INSERT INTO audit_events (event_id, run_id, seq, occurred_at, actor, action, result, hash) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                "01HOTHER".padEnd(26, '0'), run, System.nanoTime(), t0.atZone(java.time.ZoneOffset.UTC).toLocalDateTime(),
                "system", "OTHER_ACTION", "OK", "0".repeat(64),
            )
        }
        val stats = DbMemoryCitationStats(db.database)
        assertEquals(CitationTotals(runs = 2, total = 4, served = 3, unknown = 1), stats.totals(t0))
        // Outside the window nothing counts.
        assertEquals(CitationTotals(0, 0, 0, 0), stats.totals(t0.plusSeconds(600)))
    }

    @Test
    fun `a malformed payload is skipped, never thrown`() = TestDb().use { db ->
        val run = db.runs.create("task-${System.nanoTime()}", "test", net.kigawa.kivra.core.RunCompletionMode.PR_ONLY).runId.value
        append(db, run, t0.plusSeconds(60), """not json""")
        append(db, run, t0.plusSeconds(120), """{"total":2,"served":0,"unknown":2}""")
        assertEquals(CitationTotals(1, 2, 0, 2), DbMemoryCitationStats(db.database).totals(t0))
    }
}
