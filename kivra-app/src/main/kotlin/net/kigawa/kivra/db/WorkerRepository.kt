package net.kigawa.kivra.db

import java.time.Clock
import java.time.LocalDateTime
import net.kigawa.kivra.core.WorkerKind
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.exceptions.ExposedSQLException

/** One execution subject (ADR 0033): who performs work. The kind says what it is; the role says what it may do. */
data class WorkerRow(val workerId: String, val kind: WorkerKind, val displayName: String, val state: String)

/**
 * True when [e]'s chain reports a missing worker artifact: the `workers` / `worker_identities` tables or a
 * `worker_id` / `holder_worker_id` column (H2 `not found`, MariaDB `doesn't exist` / `unknown column`). That means
 * an old schema (pre-V75), not a failure: the caller degrades to NULL, matching the data model's own semantics
 * (linkage metadata, NULL when unknown). Anything else is rethrown: callers stay fail-closed.
 */
internal fun isMissingWorkerArtifact(e: Exception): Boolean {
    var cause: Throwable? = e
    while (cause != null) {
        val message = cause.message ?: ""
        val namesArtifact = message.contains("workers", ignoreCase = true) ||
            message.contains("worker_identities", ignoreCase = true) ||
            message.contains("worker_id", ignoreCase = true) ||
            message.contains("holder_worker_id", ignoreCase = true)
        val missing = message.contains("not found", ignoreCase = true) ||
            message.contains("doesn't exist", ignoreCase = true) ||
            message.contains("does not exist", ignoreCase = true) ||
            message.contains("unknown column", ignoreCase = true)
        if (namesArtifact && missing) return true
        cause = cause.cause
    }
    return false
}

/**
 * Runs [block], retrying with [fallback] when the worker artifacts are absent (a pre-V75 schema). The fallback is
 * the pre-worker statement, so old histories keep working with new code; anything else rethrows. Worker linkage is
 * linkage metadata (NULL when unknown), so degrading it on an old schema preserves every behavior except the link.
 */
internal fun <T> legacyWorkerFallback(block: () -> T, fallback: () -> T): T = try {
    block()
} catch (e: Exception) {
    if (isMissingWorkerArtifact(e)) fallback() else throw e
}

/**
 * Reads of the worker store (V75/V76, ADR 0033 stage 1). Read-only: assignee rows are backfilled as workers (V75), and
 * assignee writes dual-write here from stage 2 (until then a fresh assignee has no worker row).
 *
 * A subject with no row (an unbound key, a lease-holder string like `orchestrator:1`) resolves to null; callers keep
 * the old columns and leave the worker reference NULL. On a schema without the worker artifacts (pre-V75) the reads
 * also resolve to null (see [isMissingWorkerArtifact]); any other database failure is not caught here: callers fail closed.
 */
class WorkerRepository(private val database: Database) {

    /**
     * Runs [block] in this transaction, degrading a missing worker artifact (pre-V75 schema) to null. The catch
     * MUST stay inside the transaction: an exception that escapes a nested transaction() call poisons the enclosing
     * transaction even when the caller catches it, while a statement caught here leaves the transaction usable.
     */
    private inline fun <T> Transaction.readOrNull(block: Transaction.() -> T?): T? = try {
        block()
    } catch (e: Exception) {
        if (isMissingWorkerArtifact(e)) null else throw e
    }

    /** The worker bound to [ownerKey] (a Keycloak sub), or null when the key is bound to nothing. */
    fun findIdByOwnerKey(ownerKey: String): String? = transaction(database) {
        readOrNull {
            execQuery(
                "SELECT w.worker_id FROM workers w JOIN worker_identities i ON i.worker_id = w.worker_id " +
                    "WHERE i.identity_kind = 'KEYCLOAK_SUB' AND i.subject = ?",
                ownerKey,
            ) { it.getString(1) }.firstOrNull()
        }
    }

    /**
     * The worker holding the token with [tokenHash] (the lowercase hex SHA-256), or null. Revocation and expiry are
     * NOT checked here: a TOKEN lookup must always re-check `selfdev_assignee_tokens` before trusting the result.
     */
    fun findIdByTokenHash(tokenHash: String): String? = transaction(database) {
        readOrNull {
            execQuery(
                "SELECT w.worker_id FROM workers w JOIN worker_identities i ON i.worker_id = w.worker_id " +
                    "WHERE i.identity_kind = 'TOKEN' AND i.subject = ?",
                tokenHash,
            ) { it.getString(1) }.firstOrNull()
        }
    }

    /** The worker row, or null. */
    fun findById(workerId: String): WorkerRow? = transaction(database) {
        readOrNull {
            execQuery("SELECT worker_id, kind, display_name, state FROM workers WHERE worker_id = ?", workerId) {
                WorkerRow(it.getString(1), WorkerKind.valueOf(it.getString(2)), it.getString(3), it.getString(4))
            }.firstOrNull()
        }
    }

    /** The kind of the worker bound to [ownerKey], or null when the key is bound to nothing. */
    fun findKindByOwnerKey(ownerKey: String): WorkerKind? = transaction(database) {
        readOrNull {
            execQuery(
                "SELECT w.kind FROM workers w JOIN worker_identities i ON i.worker_id = w.worker_id " +
                    "WHERE i.identity_kind = 'KEYCLOAK_SUB' AND i.subject = ?",
                ownerKey,
            ) { WorkerKind.valueOf(it.getString(1)) }.firstOrNull()
        }
    }

    /** The worker bound to an identity of [identityKind] (KEYCLOAK_SUB, TOKEN, AGENT_SUB), or null. */
    fun findIdByIdentity(identityKind: String, subject: String): String? = transaction(database) {
        readOrNull {
            execQuery(
                "SELECT w.worker_id FROM workers w JOIN worker_identities i ON i.worker_id = w.worker_id " +
                    "WHERE i.identity_kind = ? AND i.subject = ?",
                identityKind, subject,
            ) { it.getString(1) }.firstOrNull()
        }
    }

    /**
     * The worker linked to a lease holder string (`lease_owner` / `claimed_by`), or null when the holder has no worker.
     * The two system holders map to the V77 seed rows (only when the row exists); anything else resolves through the
     * AGENT_SUB identities that stage 3 records. Callers keep the old string columns and leave the reference NULL.
     */
    fun findHolderWorkerId(holder: String): String? {
        val system = HOLDER_WORKER_IDS[holder]
        if (system != null) return if (findById(system) != null) system else null
        return findIdByIdentity("AGENT_SUB", holder)
    }

    /**
     * The AGENT worker for [agentSub], creating the worker row and its AGENT_SUB identity when absent (ADR 0033
     * stage 3). [agentSub] must be a valid agent identifier (1..64 code points, fitting the display name).
     * Concurrent creators collide on the identity key; the loser re-reads the winner's row. Returns null when the
     * workers tables do not exist yet (a pre-V77 history): the caller keeps NULL. Any other failure is rethrown.
     * The catch stays inside the transaction (see [readOrNull]): an exception escaping a nested transaction poisons
     * the caller's transaction. Creation is verified by re-read: the dual-write helpers skip silently on an old
     * schema, so the absence of an exception alone does not prove the row exists.
     */
    fun ensureAgentWorker(agentSub: String): String? {
        findIdByIdentity("AGENT_SUB", agentSub)?.let { return it }
        transaction(database) {
            try {
                val now = utcNow(Clock.systemUTC())
                val id = Ulid.generate()
                insertWorkerRow(id, WorkerKind.AGENT, agentSub, "ACTIVE", now)
                insertWorkerIdentity(id, "AGENT_SUB", agentSub, now)
            } catch (e: Exception) {
                if (!isMissingWorkerArtifact(e) && !(e is ExposedSQLException && e.isUniqueViolation())) throw e
                // Missing tables or a lost creation race: the re-read below decides.
            }
        }
        return findIdByIdentity("AGENT_SUB", agentSub)
    }

    companion object {
        /** The orchestrator loop's system worker (V77 seed). */
        const val ORCHESTRATOR_WORKER_ID = "00000000000000000000000001"

        /** The selfdev runner's system worker (V77 seed). */
        const val SELFDEV_RUNNER_WORKER_ID = "00000000000000000000000002"

        /** Lease-holder strings with a fixed system worker (ADR 0033 stage 3). */
        val HOLDER_WORKER_IDS: Map<String, String> = mapOf(
            "orchestrator:1" to ORCHESTRATOR_WORKER_ID,
            "selfdev-runner" to SELFDEV_RUNNER_WORKER_ID,
        )
    }
}

/** The worker kind of an assignee role (ADR 0033): AI stays AI, the LLM approver stays LLM, people stay HUMAN. */
internal fun AssigneeRole.toWorkerKind(): WorkerKind = when (this) {
    AssigneeRole.AI -> WorkerKind.AI
    AssigneeRole.AI_APPROVER -> WorkerKind.LLM
    else -> WorkerKind.HUMAN
}

/**
 * Dual-write helpers (ADR 0033 stage 2): the assignee and token writes call these in the same transaction. Every
 * assignee has exactly one worker row (V75 backfills history); a missing row is left alone (UPDATE writes nothing).
 * On a schema without the worker artifacts (pre-V75) the writes are skipped: the assignee rows still commit, and
 * only the link is lost (see [legacyWorkerFallback]).
 */
internal fun Transaction.insertWorkerRow(workerId: String, kind: WorkerKind, displayName: String, state: String, now: LocalDateTime) {
    try {
        execUpdate(
            "INSERT INTO workers (worker_id, kind, display_name, state, version, created_at, updated_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
            workerId, kind.name, displayName, state, now, now,
        )
    } catch (e: Exception) {
        if (!isMissingWorkerArtifact(e)) throw e
    }
}

internal fun Transaction.syncWorkerRow(workerId: String, kind: WorkerKind, state: String, now: LocalDateTime) {
    try {
        execUpdate("UPDATE workers SET kind = ?, state = ?, updated_at = ? WHERE worker_id = ?", kind.name, state, now, workerId)
    } catch (e: Exception) {
        if (!isMissingWorkerArtifact(e)) throw e
    }
}

internal fun Transaction.insertWorkerIdentity(workerId: String, identityKind: String, subject: String, now: LocalDateTime) {
    try {
        execUpdate(
            "INSERT INTO worker_identities (worker_id, identity_kind, subject, created_at) VALUES (?, ?, ?, ?)",
            workerId, identityKind, subject, now,
        )
    } catch (e: Exception) {
        if (!isMissingWorkerArtifact(e)) throw e
    }
}

internal fun Transaction.deleteWorkerIdentity(identityKind: String, subject: String) {
    try {
        execUpdate("DELETE FROM worker_identities WHERE identity_kind = ? AND subject = ?", identityKind, subject)
    } catch (e: Exception) {
        if (!isMissingWorkerArtifact(e)) throw e
    }
}
