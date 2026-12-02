package net.kigawa.kivra.db

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greaterEq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.Instant
import java.time.ZoneOffset

/** Citation counts over a window: how many tags the agents reported, and how many of them the run was served. */
data class CitationTotals(val runs: Int, val total: Int, val served: Int, val unknown: Int)

/**
 * The adoption of memory by the agents (design #6 section 8.1, T-CITE-1): the `MEMORY_CITATIONS` audit events of the window, summed.
 * Reads the audit chain only: the payload holds three counts and the row holds no text, so nothing about a memory or a run leaves here.
 */
class DbMemoryCitationStats(
    private val database: Database,
    /** The most audit rows one read looks at; a busy window is truncated rather than unbounded. */
    private val maxRows: Int = 20_000,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun totals(since: Instant): CitationTotals = transaction(database) {
        var runs = 0
        var total = 0
        var served = 0
        var unknown = 0
        AuditEventsTable.selectAll()
            .where { (AuditEventsTable.action eq "MEMORY_CITATIONS") and (AuditEventsTable.occurredAt greaterEq since.atZone(ZoneOffset.UTC).toLocalDateTime()) }
            .orderBy(AuditEventsTable.occurredAt)
            .limit(maxRows)
            .forEach { row ->
                val payload = row[AuditEventsTable.payload] ?: return@forEach
                val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return@forEach
                fun n(name: String) = obj[name]?.jsonPrimitive?.intOrNull ?: 0
                runs++
                total += n("total")
                served += n("served")
                unknown += n("unknown")
            }
        CitationTotals(runs, total, served, unknown)
    }
}
