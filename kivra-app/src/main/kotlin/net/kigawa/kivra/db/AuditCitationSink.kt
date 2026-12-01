package net.kigawa.kivra.db

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.kivra.coding.CitationReport
import net.kigawa.kivra.coding.CitationSink
import net.kigawa.kivra.core.RunId
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory

/**
 * Records the citation report of an accepted agent summary on the Run's audit chain (design #6 section 5.3, T-CITE-1). The payload is
 * three counts; no id, no text, no path. It never throws: a missing Run or a database failure is logged by class name and the accepted
 * result stands.
 */
class AuditCitationSink(
    private val database: Database,
    private val audit: AuditRepository,
) : CitationSink {
    override fun record(runId: String, report: CitationReport) {
        try {
            transaction(database) {
                DevelopmentRunsTable.selectAll().where { DevelopmentRunsTable.runId eq runId }.forUpdate().firstOrNull()
                    ?: return@transaction
                audit.append(
                    this,
                    RunId(runId),
                    AuditEntry(
                        actor = ACTOR,
                        action = ACTION,
                        result = RESULT,
                        payload = buildJsonObject {
                            put("total", report.total)
                            put("served", report.served)
                            put("unknown", report.unknown)
                        }.toString(),
                    ),
                )
            }
            logger.info("coding citations: total={} served={} unknown={}", report.total, report.served, report.unknown)
        } catch (e: Exception) {
            logger.warn("coding citations not recorded: exception={}", e.javaClass.simpleName)
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(AuditCitationSink::class.java)
        const val ACTOR = "system:coding-runtime"
        const val ACTION = "MEMORY_CITATIONS"
        const val RESULT = "REPORTED"
    }
}
