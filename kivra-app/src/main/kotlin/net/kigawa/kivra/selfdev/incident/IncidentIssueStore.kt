package net.kigawa.kivra.selfdev.incident

import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import net.kigawa.kivra.db.SelfDevAutopilotControlRepository
import net.kigawa.kivra.db.SELF_DEV_TASK_PREFIX
import net.kigawa.kivra.db.execQuery
import net.kigawa.kivra.db.execUpdate
import net.kigawa.kivra.db.utcNow
import net.kigawa.kivra.modelgateway.FxConfig
import net.kigawa.kivra.selfdev.llmwiring.isDuplicateKey
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction

/** The state of one incident row (`selfdev_incident_issues`, V46). */
enum class IncidentState { CLAIMED, OPENED, FAILED, UNKNOWN }

/** The rows the detector writes: the claim that makes a cause idempotent, and the outcome of its issue. */
interface IncidentStore {
    /** How many incidents were claimed since [since] (every state counts: a failed or unknown create also uses the hourly budget). */
    fun issuesSince(since: Instant): Int

    /**
     * Claims the cause of [incident]. True when no row exists for its fingerprint, or when the row was claimed before [cutoff] (its window
     * has passed). False while the cause is inside its window: it is then never reported again.
     */
    fun claim(fingerprint: String, incident: Incident, cutoff: Instant): Boolean

    /** Sets the outcome of a claimed cause: OPENED with the issue number, or FAILED / UNKNOWN without one. */
    fun finish(fingerprint: String, state: IncidentState, issueNumber: Long?)
}

/** Failed or unknown self-development Runs, counted by state and reason code. The reason is the stored code, as it is in the table. */
data class RunFailureCount(val state: String, val reason: String?, val count: Long)

/** The facts the detector reads. Read-only. */
interface IncidentSource {
    /** The self-development Runs that ended FAILED or UNKNOWN with `updated_at` at or after [since], counted per state and reason. */
    fun failedRunCounts(since: Instant): List<RunFailureCount>

    /** Whether the autopilot's circuit breaker is open. */
    fun breakerOpen(): Boolean

    /** How many automatic merges turned `main` red with `merged_at` at or after [since], and the newest merge commit (ADR 0030). */
    fun mainCiRed(since: Instant): MainCiRed

    /**
     * Whether the USD/JPY rate is past its maximum age (design 13 B2): USD calls are refused as UNKNOWN_COST and
     * self-development stops. False when USD is not configured (no rate or as-of): then nothing is refused for age.
     */
    fun fxExpired(): Boolean
}

/** [count] red merges in the window; [latestSha] is the newest of them (40 hex), or null when the count is 0. */
data class MainCiRed(val count: Long, val latestSha: String?)

/** The database side of the claim, over the V46 table. Every write is one statement; the primary key and a compare-and-set guard it. */
class DbIncidentStore(
    private val database: Database,
    private val clock: Clock = Clock.systemUTC(),
) : IncidentStore {

    override fun issuesSince(since: Instant): Int = transaction(database) {
        execQuery(
            "SELECT COUNT(*) FROM selfdev_incident_issues WHERE created_at >= ?",
            LocalDateTime.ofInstant(since, ZoneOffset.UTC),
        ) { it.getLong(1) }.firstOrNull()?.toInt() ?: 0
    }

    override fun claim(fingerprint: String, incident: Incident, cutoff: Instant): Boolean {
        val now = utcNow(clock)
        // Fast path: a row that already exists and is still inside its window means this cause was reported
        // already. Returning early keeps the 60s tick from attempting a duplicate INSERT each time (whose
        // retries would log a WARN with a stack trace every minute). The comparison runs in the DB so no
        // timezone conversion is involved. The race below still falls back to the INSERT + compare-and-set,
        // so two Pods still agree on exactly one claim.
        val claimedInWindow = transaction(database) {
            execQuery(
                "SELECT 1 FROM selfdev_incident_issues WHERE fingerprint = ? AND created_at >= ?",
                fingerprint, LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC),
            ) { it.getInt(1) }.isNotEmpty()
        }
        if (claimedInWindow) return false
        val inserted = try {
            transaction(database) {
                execUpdate(
                    "INSERT INTO selfdev_incident_issues (fingerprint, incident_code, reason_code, state, issue_number, detail, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'CLAIMED', NULL, ?, ?, ?)",
                    fingerprint, incident.code.name, incident.reason, incident.detail, now, now,
                )
            }
            true
        } catch (e: Exception) {
            if (!e.isDuplicateKey()) throw e
            false
        }
        if (inserted) return true
        // A row exists: it is claimed again only when its window has passed. The compare-and-set makes two Pods agree on one claim.
        return transaction(database) {
            execUpdate(
                "UPDATE selfdev_incident_issues SET state = 'CLAIMED', issue_number = NULL, incident_code = ?, reason_code = ?, " +
                    "created_at = ?, updated_at = ? WHERE fingerprint = ? AND created_at < ?",
                incident.code.name, incident.reason, now, now, fingerprint, LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC),
            )
        } == 1
    }

    override fun finish(fingerprint: String, state: IncidentState, issueNumber: Long?) {
        transaction(database) {
            execUpdate(
                "UPDATE selfdev_incident_issues SET state = ?, issue_number = ?, updated_at = ? WHERE fingerprint = ?",
                state.name, issueNumber, utcNow(clock), fingerprint,
            )
        }
    }
}

/** The database side of the detection. Reads the Runs (self-development only) and the autopilot's control row. */
class DbIncidentSource(
    private val database: Database,
    private val control: SelfDevAutopilotControlRepository,
    /** The FX settings for the expiry incident. Null when USD is not configured; then age never refuses a call. */
    private val fx: FxConfig? = null,
    private val clock: Clock = Clock.systemUTC(),
    /** The settings in force, so the incident follows the automatic refresher. Null keeps [fx]. */
    private val fxProvider: (() -> FxConfig?)? = null,
) : IncidentSource {

    override fun failedRunCounts(since: Instant): List<RunFailureCount> = transaction(database) {
        execQuery(
            "SELECT state, state_reason, COUNT(*) FROM development_runs " +
                "WHERE task_id LIKE ? AND state IN ('FAILED', 'UNKNOWN') AND updated_at >= ? GROUP BY state, state_reason",
            "$SELF_DEV_TASK_PREFIX%", LocalDateTime.ofInstant(since, ZoneOffset.UTC),
        ) { RunFailureCount(it.getString(1), it.getString(2), it.getLong(3)) }
    }

    override fun breakerOpen(): Boolean = control.read().breakerOpen

    override fun mainCiRed(since: Instant): MainCiRed = transaction(database) {
        val count = execQuery(
            "SELECT COUNT(*) FROM selfdev_post_merge_watch WHERE state = 'RED' AND merged_at_ms >= ?",
            since.toEpochMilli(),
        ) { it.getLong(1) }.firstOrNull() ?: 0L
        val sha = if (count == 0L) null else execQuery(
            "SELECT merge_sha FROM selfdev_post_merge_watch WHERE state = 'RED' AND merged_at_ms >= ? " +
                "ORDER BY merged_at_ms DESC, run_id LIMIT 1",
            since.toEpochMilli(),
        ) { it.getString(1) }.firstOrNull()
        MainCiRed(count, sha)
    }

    override fun fxExpired(): Boolean = (fxProvider?.invoke() ?: fx)?.expiry(clock)?.expired == true
}
