package net.kigawa.kivra.selfdev.postmerge

import java.time.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.kivra.core.RunId
import net.kigawa.kivra.db.AuditEntry
import net.kigawa.kivra.db.AuditRepository
import net.kigawa.kivra.db.DevelopmentRunsTable
import net.kigawa.kivra.db.SelfDevAutopilotControlRepository
import net.kigawa.kivra.db.execQuery
import net.kigawa.kivra.db.execUpdate
import net.kigawa.kivra.github.CheckConclusion
import net.kigawa.kivra.github.GitHubPort
import net.kigawa.kivra.github.GitHubResult
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.selfdev.llmwiring.isDuplicateKey
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction

/**
 * The database side of the post-merge watch (V65 `selfdev_post_merge_watch`). One row per automatic merge, keyed by the
 * Run, so a repeated record (a retried tick) never restarts the window. Timestamps are epoch milliseconds: the TTL must
 * not depend on the JVM or database time zone.
 */
class DbPostMergeWatchStore(
    private val database: Database,
) : PostMergeWatchStore {
    override fun record(runId: String, repo: String, prNumber: Int, mergeSha: String, mergedAt: Instant, deadline: Instant) {
        require(mergeSha.length == 40 && mergeSha.all { it.isDigit() || it in 'a'..'f' }) { "merge sha must be 40 hex chars" }
        try {
            transaction(database) {
                execUpdate(
                    "INSERT INTO selfdev_post_merge_watch (run_id, repo, pr_number, merge_sha, merged_at_ms, deadline_ms, state) " +
                        "VALUES (?, ?, ?, ?, ?, ?, 'PENDING')",
                    runId, repo, prNumber.toLong(), mergeSha, mergedAt.toEpochMilli(), deadline.toEpochMilli(),
                )
            }
        } catch (e: Exception) {
            // Idempotent on the Run: a repeated record (a retried tick) keeps the first row and its deadline.
            if (!e.isDuplicateKey()) throw e
        }
    }

    override fun pending(now: Instant, limit: Int): List<PostMergeWatchRow> {
        require(limit in 1..200) { "limit must be 1 to 200" }
        return transaction(database) {
            execQuery(
                "SELECT run_id, repo, pr_number, merge_sha, merged_at_ms, deadline_ms, state FROM selfdev_post_merge_watch " +
                    "WHERE state = 'PENDING' ORDER BY deadline_ms, run_id LIMIT $limit",
            ) { r ->
                PostMergeWatchRow(
                    runId = r.getString(1),
                    repo = r.getString(2),
                    prNumber = r.getInt(3),
                    mergeSha = r.getString(4),
                    mergedAt = Instant.ofEpochMilli(r.getLong(5)),
                    deadline = Instant.ofEpochMilli(r.getLong(6)),
                    state = r.getString(7),
                )
            }
        }
    }

    override fun settle(runId: String, state: String, checkedAt: Instant, reasonCode: String?) {
        require(state in setOf(PostMergeWatch.STATE_GREEN, PostMergeWatch.STATE_RED, PostMergeWatch.STATE_EXPIRED)) { "invalid state" }
        transaction(database) {
            execUpdate(
                "UPDATE selfdev_post_merge_watch SET state = ?, checked_ms = ?, reason_code = ? WHERE run_id = ? AND state = 'PENDING'",
                state, checkedAt.toEpochMilli(), reasonCode, runId,
            )
        }
    }

    override fun state(runId: String): String? = transaction(database) {
        execQuery("SELECT state FROM selfdev_post_merge_watch WHERE run_id = ?", runId) { it.getString(1) }.firstOrNull()
    }

    override fun greensForRecheck(checkedBefore: Instant, mergedAfter: Instant, limit: Int): List<PostMergeWatchRow> {
        require(limit in 1..200) { "limit must be 1 to 200" }
        return transaction(database) {
            execQuery(
                "SELECT run_id, repo, pr_number, merge_sha, merged_at_ms, deadline_ms, state FROM selfdev_post_merge_watch " +
                    "WHERE state = 'GREEN' AND merged_at_ms >= ? AND (checked_ms IS NULL OR checked_ms <= ?) " +
                    "ORDER BY checked_ms, run_id LIMIT $limit",
                mergedAfter.toEpochMilli(), checkedBefore.toEpochMilli(),
            ) { r ->
                PostMergeWatchRow(
                    runId = r.getString(1),
                    repo = r.getString(2),
                    prNumber = r.getInt(3),
                    mergeSha = r.getString(4),
                    mergedAt = Instant.ofEpochMilli(r.getLong(5)),
                    deadline = Instant.ofEpochMilli(r.getLong(6)),
                    state = r.getString(7),
                )
            }
        }
    }

    override fun touchGreen(runId: String, checkedAt: Instant) {
        transaction(database) {
            execUpdate(
                "UPDATE selfdev_post_merge_watch SET checked_ms = ? WHERE run_id = ? AND state = 'GREEN'",
                checkedAt.toEpochMilli(), runId,
            )
        }
    }

    /** The readout of the operator surfaces (ADR 0030): counts, the last reason and SHA only. */
    fun summary(now: Instant): PostMergeSummary = transaction(database) {
        val watching = execQuery(
            "SELECT COUNT(*) FROM selfdev_post_merge_watch WHERE state = 'PENDING'",
        ) { it.getLong(1) }.firstOrNull() ?: 0L
        val since = now.minus(java.time.Duration.ofHours(24)).toEpochMilli()
        val red = execQuery(
            "SELECT COUNT(*) FROM selfdev_post_merge_watch WHERE state = 'RED' AND merged_at_ms >= ?",
            since,
        ) { it.getLong(1) }.firstOrNull() ?: 0L
        val last = execQuery(
            "SELECT reason_code, merge_sha FROM selfdev_post_merge_watch WHERE state = 'RED' ORDER BY merged_at_ms DESC, run_id LIMIT 1",
        ) { it.getString(1) to it.getString(2) }.firstOrNull()
        PostMergeSummary(watching = watching.toInt(), redLast24h = red.toInt(), lastReasonCode = last?.first, lastMergeSha = last?.second)
    }

    /** The reason code of [runId], for the operator surfaces and the tests. */
    fun reasonCode(runId: String): String? = transaction(database) {
        execQuery("SELECT reason_code FROM selfdev_post_merge_watch WHERE run_id = ?", runId) { it.getString(1) }.firstOrNull()
    }
}

/**
 * The breaker action of ADR 0014 section 4: stop the automatic merge (the existing per-feature pause) AND the intake
 * (the whole pause), record the reason on the Run's audit chain, and leave the resume to a person.
 */
class DbPostMergeHalt(
    private val database: Database,
    private val control: SelfDevAutopilotControlRepository,
    private val audit: AuditRepository,
) : PostMergeHalt {
    override fun halt(runId: String, reasonCode: String) {
        control.setAutoMergePaused(true)
        control.setPaused(true, by = ACTOR)
        transaction(database) {
            DevelopmentRunsTable.selectAll().where { DevelopmentRunsTable.runId eq runId }.forUpdate().firstOrNull()
                ?: return@transaction
            audit.append(
                this, RunId(runId),
                AuditEntry(actor = ACTOR, action = ACTION_HALTED, result = "PAUSED", payload = buildJsonObject { put("reasonCode", reasonCode) }.toString()),
            )
        }
    }

    private companion object {
        const val ACTOR = "system:post-merge-watch"
        const val ACTION_HALTED = "POST_MERGE_HALTED"
    }
}

/** Reads the check runs of the merge commit through the GitHub port. Never treats an unreadable answer as success. */
class GitHubPostMergeChecks(private val github: GitHubPort) : PostMergeChecks {
    override suspend fun check(repo: String, sha: String): CheckResult {
        val ref = repo.split('/').takeIf { it.size == 2 }?.let { RepoRef(it[0], it[1]) }
            ?: return CheckResult.Unreadable("BAD_REPO")
        return when (val result = github.getCheckRuns(ref, sha)) {
            is GitHubResult.Success -> {
                val summary = result.value
                val failed = summary.runs.filter { it.conclusion in RED }
                when {
                    failed.isNotEmpty() -> CheckResult.Failed(failed.map { it.name })
                    summary.allPassed -> CheckResult.Passed
                    else -> CheckResult.Running
                }
            }
            is GitHubResult.Failure -> CheckResult.Unreadable(result.kind.code)
            is GitHubResult.Unknown -> CheckResult.Unreadable("UNKNOWN")
        }
    }

    private companion object {
        /** Fail-closed: a cancelled or stale check on `main` is not a green main. */
        val RED = setOf(
            CheckConclusion.FAILURE,
            CheckConclusion.TIMED_OUT,
            CheckConclusion.CANCELLED,
            CheckConclusion.ACTION_REQUIRED,
            CheckConclusion.STALE,
        )
    }
}
