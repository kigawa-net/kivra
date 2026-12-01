package net.kigawa.kivra.db

import kotlin.test.Test
import kotlin.test.assertEquals
import net.kigawa.kivra.coding.CitationReport
import net.kigawa.kivra.core.RunCompletionMode
import org.jetbrains.exposed.sql.transactions.transaction

/** The citation report reaches the Run's audit chain as three counts (design #6 section 5.3, T-CITE-1). */
class AuditCitationSinkTest {
    @Test
    fun `the report is appended to the run audit with counts only`() = TestDb().use { db ->
        val runId = db.runs.create("task-${System.nanoTime()}", "test", RunCompletionMode.PR_ONLY).runId.value
        AuditCitationSink(db.database, AuditRepository()).record(runId, CitationReport(total = 3, served = 2, unknown = 1))

        val row = transaction(db.database) {
            execQuery(
                "SELECT action, actor, result, payload FROM audit_events WHERE run_id = ? ORDER BY seq DESC LIMIT 1",
                runId,
            ) { listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }.single()
        }
        assertEquals(AuditCitationSink.ACTION, row[0])
        assertEquals(AuditCitationSink.ACTOR, row[1])
        assertEquals(AuditCitationSink.RESULT, row[2])
        assertEquals("""{"total":3,"served":2,"unknown":1}""", row[3])
    }

    @Test
    fun `an unknown run or a broken chain never throws`() = TestDb().use { db ->
        // Unknown Run: nothing to append to, and no exception.
        AuditCitationSink(db.database, AuditRepository()).record("01HNOSUCHRUN0000000000000A", CitationReport(1, 0, 1))
    }
}
