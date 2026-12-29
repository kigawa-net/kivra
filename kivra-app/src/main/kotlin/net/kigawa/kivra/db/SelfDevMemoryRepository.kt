package net.kigawa.kivra.db

import java.time.Clock
import java.time.LocalDateTime
import net.kigawa.kivra.selfdev.memory.MemoryCandidate
import net.kigawa.kivra.selfdev.memory.MemoryFacts
import net.kigawa.kivra.selfdev.memory.MemoryKind
import net.kigawa.kivra.selfdev.memory.MemoryRefusal
import net.kigawa.kivra.selfdev.memory.MemorySource
import net.kigawa.kivra.selfdev.memory.MemoryTier
import net.kigawa.kivra.selfdev.memory.MemoryVerdict
import net.kigawa.kivra.selfdev.memory.NormalizedMemory
import net.kigawa.kivra.selfdev.memory.SelfDevMemoryValidator
import net.kigawa.kivra.selfdev.memory.ShadowFacts
import net.kigawa.kivra.selfdev.memory.SuppressShadowRules
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.transactions.transaction

/*
 * The self-development memory (ADR 0016, V21 `selfdev_memory_records` and `selfdev_memory_events`).
 *
 * Write rules, enforced here and pinned by SelfDevMemoryArchitectureTest:
 * - The only INSERT into the record table is [insertRecord], and it is called only from [save] after [SelfDevMemoryValidator] has
 *   accepted the candidate. The only INSERT into the event table is [insertEvent]. Nothing else in the code base names these tables.
 * - Nothing here logs. An error never echoes a text: a refusal is a fixed code.
 * - Deletion is a tombstone for a note (text removed, row kept as DELETED) and a physical delete for a fact.
 *
 * P0 has no caller outside the tests: the repository is not constructed by the application.
 */

/** A record as read back. Only ACTIVE rows are returned. [body] is null for a fact. */
data class MemoryRecordView(
    val recordId: String,
    val kind: String,
    val source: String,
    val tier: String,
    val goalId: String?,
    val body: String?,
    val code: String?,
    val countValue: Int?,
    val createdAt: LocalDateTime,
    /** The project of the record (ADR 0022), or null. */
    val projectId: String? = null,
)

/** An event as read back. Holds no text. */
data class MemoryEventView(val eventId: String, val recordId: String?, val kind: String, val code: String?, val scope: String?, val detail: String?, val countValue: Int?, val at: LocalDateTime)

/** The conditions for a search or a conditional deletion. A null field is not a condition. */
data class MemoryFilter(
    val goalId: String? = null,
    val kind: MemoryKind? = null,
    val source: MemorySource? = null,
    val tier: MemoryTier? = null,
    val createdAfter: LocalDateTime? = null,
    val createdBefore: LocalDateTime? = null,
) {
    fun isEmpty(): Boolean =
        goalId == null && kind == null && source == null && tier == null && createdAfter == null && createdBefore == null
}

/** Counts for the operator's view (ADR 0016 P2). [tombstones] are the DELETED notes; [deletionAudit] sums the DELETED audit rows. */
data class MemoryAuditSummary(val tombstones: Int, val deletionAudit: Int)

/**
 * The memory records that refer to [projectId] (ADR 0022: the project delete counts them). Read only. Lives here because this file is the
 * only one that names the memory tables (SelfDevMemoryArchitectureTest).
 */
internal fun Transaction.countMemoryRecordsOfProject(projectId: String): Long =
    execQuery("SELECT COUNT(*) FROM selfdev_memory_records WHERE project_id = ?", projectId) { it.getLong(1) }.first()

/**
 * Moves the memory records of [from] to [to], in batches (ADR 0022, the project drain). It lives here for the reason of
 * [countMemoryRecordsOfProject]: the memory tables are written in this file only (SelfDevMemoryArchitectureTest).
 */
internal fun Transaction.moveMemoryRecordsOfProject(from: String, to: String, batchSize: Int): Long =
    moveProjectRows("selfdev_memory_records", "record_id", from, to, batchSize)

/**
 * The rows of `selfdev_memory_records` with no project (ADR 0022 PR-F, the check before V52). Counts only. This file is the only one that
 * names the memory tables (SelfDevMemoryArchitectureTest).
 */
internal fun countUnassignedMemoryRecords(dataSource: javax.sql.DataSource): Long =
    dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM selfdev_memory_records WHERE project_id IS NULL").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
    }

sealed interface MemorySaveResult {
    data class Written(val recordId: String) : MemorySaveResult
    data class Duplicate(val recordId: String) : MemorySaveResult
    data class Refused(val code: MemoryRefusal) : MemorySaveResult

    /** The feature is off: nothing was read or written. */
    data object Disabled : MemorySaveResult
}

sealed interface MemoryDeleteResult {
    /** A single record was deleted (a note became a tombstone, a fact was removed). */
    data class Deleted(val recordId: String) : MemoryDeleteResult

    /** No ACTIVE record has that id. Nothing changed. */
    data object NotFound : MemoryDeleteResult
}

sealed interface MemoryConditionDeleteResult {
    /** [matched] rows match; with [dryRun] nothing changed; otherwise [deleted] rows were removed. */
    data class Done(val matched: Int, val deleted: Int, val dryRun: Boolean) : MemoryConditionDeleteResult

    /** Refused without any change: an empty filter, or more than [SelfDevMemoryRepository.MAX_CONDITION_DELETE] rows match. */
    data class Refused(val code: String, val matched: Int) : MemoryConditionDeleteResult
}

data class MemoryRetentionResult(val tombstoned: Int, val tombstonesPurged: Int, val factsPurged: Int, val eventsPurged: Int)

class SelfDevMemoryRepository(
    private val database: Database,
    /** From `KIVRA_SELFDEV_MEMORY_ENABLED`. False: [save] and the reads do nothing. Deletion stays available (the operator's safety valve). */
    private val enabled: Boolean,
    private val clock: Clock = Clock.systemUTC(),
) {
    init {
        require(MAX_CONDITION_DELETE > 0) { "MAX_CONDITION_DELETE must be positive" }
    }

    /**
     * Validates [candidate] and, when it passes, writes one record. Every write in this class goes through here.
     *
     * The quotas (V12) are counted over all rows, not per row, so the count and the insert must not interleave with another
     * [save]. The first statement of the transaction locks the quota row (V24); the counts in [gatherFacts] and the insert
     * then run under that lock. A lock taken after the count would not stop two saves from both reading "below the limit".
     */
    fun save(candidate: MemoryCandidate): MemorySaveResult {
        if (!enabled) return MemorySaveResult.Disabled
        return transaction(database) {
            lockQuota()
            val now = utcNow(clock)
            val facts = gatherFacts(candidate, now)
            when (val verdict = SelfDevMemoryValidator.validate(candidate, facts)) {
                is MemoryVerdict.Refuse -> {
                    // The audit keeps the code, the length and the secret kind names. Not the text, not its hash.
                    insertEvent(EVENT_REJECTED, null, verdict.code.name, null, verdict.detail, verdict.chars, actorOf(candidate), now)
                    MemorySaveResult.Refused(verdict.code)
                }
                is MemoryVerdict.Duplicate -> {
                    insertEvent(EVENT_DUPLICATE, verdict.recordId, null, null, null, null, actorOf(candidate), now)
                    MemorySaveResult.Duplicate(verdict.recordId)
                }
                is MemoryVerdict.Accept -> {
                    // ADR 0022 PR-F: a record with no project context is refused, not written (V52 makes the column NOT NULL).
                    val project = projectOfContext(candidate) ?: return@transaction MemorySaveResult.Refused(MemoryRefusal.NO_PROJECT)
                    val id = Ulid.generate(clock)
                    insertRecord(id, candidate, verdict.normalized, now, project)
                    insertEvent(EVENT_WRITTEN, id, null, null, null, verdict.normalized.bodyChars, verdict.normalized.actorHash, now)
                    MemorySaveResult.Written(id)
                }
            }
        }
    }

    /**
     * ACTIVE records that match [filter], newest first, at most [limit], after the first [offset]. A tombstone and a deleted fact
     * never appear.
     */
    fun search(filter: MemoryFilter, limit: Int, offset: Int = 0, project: ProjectFilter = ProjectFilter.All): List<MemoryRecordView> {
        require(limit in 1..MAX_SEARCH_LIMIT) { "limit must be from 1 to $MAX_SEARCH_LIMIT" }
        require(offset >= 0) { "offset must not be negative" }
        if (!enabled) return emptyList()
        return transaction(database) {
            val where = filterSql(filter)
            val scope = project.sql("project_id")
            execQuery(
                "SELECT record_id, kind, source_kind, trust_tier, goal_id, body, code, count_value, created_at, project_id " +
                    "FROM selfdev_memory_records WHERE status = 'ACTIVE'${where.sql}${scope.first} " +
                    "ORDER BY created_at DESC, record_id DESC LIMIT ? OFFSET ?",
                *(where.params + scope.second + listOf<Any?>(limit, offset)).toTypedArray(),
            ) { rs ->
                MemoryRecordView(
                    recordId = rs.getString(1), kind = rs.getString(2), source = rs.getString(3), tier = rs.getString(4),
                    goalId = rs.getString(5), body = rs.getString(6), code = rs.getString(7),
                    countValue = rs.getObject(8)?.let { (it as Number).toInt() }, createdAt = rs.getTimestamp(9).toLocalDateTime(),
                    projectId = rs.getString(10),
                )
            }
        }
    }

    /**
     * One ACTIVE record of [projectId] by [recordId], or null (missing, deleted, of another project, or the memory is off). Read-only. The
     * project chat's AI reads a record with it (ADR 0023 追補 5): another project's record is not found, whatever its id.
     */
    fun findInProject(recordId: String, projectId: String): MemoryRecordView? {
        if (!enabled) return null
        return transaction(database) {
            execQuery(
                "SELECT record_id, kind, source_kind, trust_tier, goal_id, body, code, count_value, created_at, project_id " +
                    "FROM selfdev_memory_records WHERE status = 'ACTIVE' AND record_id = ? AND project_id = ?",
                recordId, projectId,
            ) { rs ->
                MemoryRecordView(
                    recordId = rs.getString(1), kind = rs.getString(2), source = rs.getString(3), tier = rs.getString(4),
                    goalId = rs.getString(5), body = rs.getString(6), code = rs.getString(7),
                    countValue = rs.getObject(8)?.let { (it as Number).toInt() }, createdAt = rs.getTimestamp(9).toLocalDateTime(),
                    projectId = rs.getString(10),
                )
            }.firstOrNull()
        }
    }

    /** How many ACTIVE records match [filter], narrowed to [project] (ADR 0022 PR-D). Read-only. */
    fun count(filter: MemoryFilter, project: ProjectFilter = ProjectFilter.All): Int {
        if (!enabled) return 0
        return transaction(database) {
            val where = filterSql(filter)
            val scope = project.sql("project_id")
            countOf(
                "SELECT COUNT(*) FROM selfdev_memory_records WHERE status = 'ACTIVE'${where.sql}${scope.first}",
                *(where.params + scope.second).toTypedArray(),
            )
        }
    }

    /**
     * The tombstone count and the deletion audit's sum (ADR 0016 P2). Read-only; holds no text. [project] narrows the tombstones to the
     * records of those projects (ADR 0022 PR-D3). The deletion audit rows carry no project (and an operator's delete has no record id), so
     * a narrowed view cannot attribute them: its sum is 0. Only the unnarrowed view (the global ADMIN, or the mode is not ENFORCE) has the sum.
     */
    fun auditSummary(project: ProjectFilter = ProjectFilter.All): MemoryAuditSummary {
        if (!enabled) return MemoryAuditSummary(0, 0)
        return transaction(database) {
            val tombstoneScope = project.sql("project_id")
            MemoryAuditSummary(
                tombstones = countOf(
                    "SELECT COUNT(*) FROM selfdev_memory_records WHERE status = 'DELETED'${tombstoneScope.first}",
                    *tombstoneScope.second.toTypedArray(),
                ),
                deletionAudit = if (project == ProjectFilter.All) {
                    countOf("SELECT COALESCE(SUM(count_value), 0) FROM selfdev_memory_events WHERE kind = ?", EVENT_DELETED)
                } else {
                    0
                },
            )
        }
    }

    /** Stored events, newest first. They hold no text. Read-only. */
    fun events(limit: Int): List<MemoryEventView> {
        require(limit in 1..MAX_SEARCH_LIMIT) { "limit must be from 1 to $MAX_SEARCH_LIMIT" }
        if (!enabled) return emptyList()
        return transaction(database) {
            execQuery(
                "SELECT event_id, record_id, kind, code, scope, detail, count_value, at FROM selfdev_memory_events ORDER BY at DESC, event_id DESC LIMIT ?",
                limit,
            ) { rs ->
                MemoryEventView(
                    eventId = rs.getString(1), recordId = rs.getString(2), kind = rs.getString(3), code = rs.getString(4),
                    scope = rs.getString(5), detail = rs.getString(6), countValue = rs.getObject(7)?.let { (it as Number).toInt() },
                    at = rs.getTimestamp(8).toLocalDateTime(),
                )
            }
        }
    }

    /**
     * The facts the suppression shadow reads for one new plan (ADR 0016 section 11, P3). Read-only. Only the identity, the fixed code and the
     * time are selected: the text columns (`body`, the title, the summary, the task body) are never read here, which
     * SuppressShadowArchitectureTest checks. [excludePlanId] is the new plan, which is not one of its own "recent plans".
     */
    fun shadowFacts(identities: Set<String>, excludePlanId: String): ShadowFacts {
        if (!enabled || identities.isEmpty()) return ShadowFacts.EMPTY
        return transaction(database) {
            val now = utcNow(clock)
            // SHADOW-READ-BEGIN
            val recentPlans = execQuery(
                "SELECT plan_id, MAX(created_at) AS latest FROM selfdev_memory_records WHERE status = 'ACTIVE' AND kind = 'TASK_FACT' " +
                    "AND code = ? AND plan_id <> ? AND created_at >= ? GROUP BY plan_id ORDER BY latest DESC, plan_id DESC LIMIT ?",
                SuppressShadowRules.PLAN_PROPOSED_CODE, excludePlanId, now.minusDays(SuppressShadowRules.RECENT_PLAN_WINDOW_DAYS),
                SuppressShadowRules.RECENT_PLAN_COUNT,
            ) { it.getString(1) }
            val recentIdentities = if (recentPlans.isEmpty()) {
                emptySet()
            } else {
                identitiesWhere(
                    "SELECT DISTINCT identity_sha256 FROM selfdev_memory_records WHERE status = 'ACTIVE' AND kind = 'TASK_FACT' " +
                        "AND code = ? AND plan_id IN (${marks(recentPlans)})",
                    listOf<Any?>(SuppressShadowRules.PLAN_PROPOSED_CODE) + recentPlans,
                    identities,
                )
            }
            val skippedIdentities = identitiesWhere(
                "SELECT DISTINCT identity_sha256 FROM selfdev_memory_records WHERE status = 'ACTIVE' AND kind = 'TASK_FACT' " +
                    "AND code = ? AND created_at >= ?",
                listOf<Any?>(SuppressShadowRules.OPERATOR_SKIPPED_CODE, now.minusDays(SuppressShadowRules.SKIP_WINDOW_DAYS)),
                identities,
            )
            // The outcome facts of each identity, newest first. PLAN_PROPOSED is not an outcome, so it does not break a run.
            val outcomes = execQuery(
                "SELECT identity_sha256, code FROM selfdev_memory_records WHERE status = 'ACTIVE' AND kind = 'TASK_FACT' " +
                    "AND code <> ? AND created_at >= ? AND identity_sha256 IN (${marks(identities)}) ORDER BY created_at DESC, record_id DESC",
                *(listOf<Any?>(SuppressShadowRules.PLAN_PROPOSED_CODE, now.minusDays(SuppressShadowRules.FAILURE_WINDOW_DAYS)) + identities)
                    .toTypedArray(),
            ) { it.getString(1) to it.getString(2) }
            val repeatedFailureIdentities = outcomes.groupBy({ it.first }, { it.second }).filter { (_, codes) ->
                codes.size >= SuppressShadowRules.FAILURE_RUN &&
                    codes.take(SuppressShadowRules.FAILURE_RUN).all { it in SuppressShadowRules.FAILURE_CODES }
            }.keys
            // SHADOW-READ-END
            ShadowFacts(recentIdentities, skippedIdentities, repeatedFailureIdentities)
        }
    }

    /**
     * Counts a suppression that the shadow would have made (ADR 0016 section 11, P3). One audit row per rule with a count above zero. The
     * code is the rule's name and the count is the number of tasks. Nothing else is written, and no record is created.
     */
    fun recordSuppressShadow(code: String, count: Int) {
        if (!enabled || count <= 0) return
        transaction(database) {
            insertEvent(EVENT_SHADOW_SUPPRESS, null, code, null, null, count, null, utcNow(clock))
        }
    }

    /** Deletes one ACTIVE record by id (ADR 0016 section 8.1 (a)). A note keeps a tombstone; a fact is removed. */
    /** True when an ACTIVE record of [recordId] exists (any project). Read-only; used for the User Activity project scope check. */
    fun activeRecordExists(recordId: String): Boolean = transaction(database) {
        execQuery("SELECT 1 FROM selfdev_memory_records WHERE record_id = ? AND status = 'ACTIVE'", recordId) { 1 }.isNotEmpty()
    }

    /** The project of an ACTIVE record, or null when it is missing or has no project. Read-only. */
    fun activeRecordProjectId(recordId: String): String? = transaction(database) {
        execQuery("SELECT project_id FROM selfdev_memory_records WHERE record_id = ? AND status = 'ACTIVE'", recordId) { rs ->
            rs.getString(1)
        }.firstOrNull()
    }

    fun deleteOne(recordId: String, operatorId: String): MemoryDeleteResult = transaction(database) {
        val now = utcNow(clock)
        val kind = execQuery(
            "SELECT kind FROM selfdev_memory_records WHERE record_id = ? AND status = 'ACTIVE'", recordId,
        ) { it.getString(1) }.singleOrNull() ?: return@transaction MemoryDeleteResult.NotFound
        removeRecords(listOf(recordId to kind), REASON_OPERATOR_DELETE, now)
        insertEvent(EVENT_DELETED, null, REASON_OPERATOR_DELETE, SCOPE_ID, null, 1, SelfDevMemoryValidator.actorHash(operatorId), now)
        MemoryDeleteResult.Deleted(recordId)
    }

    /**
     * Deletes the ACTIVE records that match [filter] (ADR 0016 section 8.1 (b)). An empty filter is refused. More than
     * [MAX_CONDITION_DELETE] matches are refused, with nothing changed: narrow the filter and repeat. [dryRun] only counts.
     */
    fun deleteByCondition(filter: MemoryFilter, operatorId: String, dryRun: Boolean): MemoryConditionDeleteResult {
        if (filter.isEmpty()) return MemoryConditionDeleteResult.Refused(CODE_EMPTY_FILTER, 0)
        return transaction(database) {
            val now = utcNow(clock)
            val where = filterSql(filter)
            val matched = execQuery(
                "SELECT COUNT(*) FROM selfdev_memory_records WHERE status = 'ACTIVE'${where.sql}", *where.params.toTypedArray(),
            ) { it.getInt(1) }.single()
            if (matched > MAX_CONDITION_DELETE) return@transaction MemoryConditionDeleteResult.Refused(CODE_LIMIT_EXCEEDED, matched)
            if (dryRun || matched == 0) return@transaction MemoryConditionDeleteResult.Done(matched, 0, dryRun)
            val rows = execQuery(
                "SELECT record_id, kind FROM selfdev_memory_records WHERE status = 'ACTIVE'${where.sql} ORDER BY created_at, record_id LIMIT ?",
                *(where.params + listOf<Any?>(MAX_CONDITION_DELETE)).toTypedArray(),
            ) { it.getString(1) to it.getString(2) }
            removeRecords(rows, REASON_CONDITION_DELETE, now)
            insertEvent(EVENT_DELETED, null, REASON_CONDITION_DELETE, scopeOf(filter), null, rows.size, SelfDevMemoryValidator.actorHash(operatorId), now)
            MemoryConditionDeleteResult.Done(matched, rows.size, dryRun = false)
        }
    }

    /**
     * The retention job's step (ADR 0016 section 9), at most [batchSize] rows of each class per call. Notes older than 180 days
     * (by created_at) become tombstones; tombstones deleted more than 30 days ago are removed; facts older than 365 days are removed;
     * events older than 365 days are removed. Run it again while the result is not all zero.
     */
    fun purgeRetention(batchSize: Int = MAX_CONDITION_DELETE): MemoryRetentionResult {
        require(batchSize in 1..MAX_CONDITION_DELETE) { "batchSize must be from 1 to $MAX_CONDITION_DELETE" }
        return transaction(database) {
            val now = utcNow(clock)
            val textKinds = MemoryKind.entries.filter { !it.isFact }
            val factKinds = MemoryKind.entries.filter { it.isFact }
            val textCut = now.minusDays(TEXT_RETENTION_DAYS)
            val tombstoneCut = now.minusDays(TOMBSTONE_RETENTION_DAYS)
            val factCut = now.minusDays(FACT_RETENTION_DAYS)

            val expiredTexts = execQuery(
                "SELECT record_id, kind FROM selfdev_memory_records WHERE status = 'ACTIVE' AND created_at < ? AND kind IN (${marks(textKinds)}) " +
                    "ORDER BY created_at LIMIT ?",
                *(listOf<Any?>(textCut) + textKinds.map { it.name } + listOf<Any?>(batchSize)).toTypedArray(),
            ) { it.getString(1) to it.getString(2) }
            if (expiredTexts.isNotEmpty()) {
                removeRecords(expiredTexts, REASON_RETENTION, now)
                insertEvent(EVENT_DELETED, null, REASON_RETENTION, "$SCOPE_RETENTION:TEXT", null, expiredTexts.size, null, now)
            }

            val purgedTombstones = execUpdate(
                "DELETE FROM selfdev_memory_records WHERE record_id IN (" +
                    "SELECT record_id FROM (SELECT record_id FROM selfdev_memory_records WHERE status = 'DELETED' AND deleted_at < ? " +
                    "ORDER BY deleted_at LIMIT ?) AS purge_batch)",
                tombstoneCut, batchSize,
            )

            val expiredFacts = execQuery(
                "SELECT record_id, kind FROM selfdev_memory_records WHERE status = 'ACTIVE' AND created_at < ? AND kind IN (${marks(factKinds)}) " +
                    "ORDER BY created_at LIMIT ?",
                *(listOf<Any?>(factCut) + factKinds.map { it.name } + listOf<Any?>(batchSize)).toTypedArray(),
            ) { it.getString(1) to it.getString(2) }
            if (expiredFacts.isNotEmpty()) {
                removeRecords(expiredFacts, REASON_RETENTION, now)
                insertEvent(EVENT_PURGED, null, REASON_RETENTION, "$SCOPE_RETENTION:FACT", null, expiredFacts.size, null, now)
            }

            val purgedEvents = execUpdate(
                "DELETE FROM selfdev_memory_events WHERE event_id IN (" +
                    "SELECT event_id FROM (SELECT event_id FROM selfdev_memory_events WHERE at < ? ORDER BY at LIMIT ?) AS purge_batch)",
                factCut, batchSize,
            )
            MemoryRetentionResult(
                tombstoned = expiredTexts.size,
                tombstonesPurged = purgedTombstones,
                factsPurged = expiredFacts.size,
                eventsPurged = purgedEvents,
            )
        }
    }

    /**
     * Locks the quota row (V24) until the transaction ends. Serializes every [save], so no two writers count the quotas at once.
     * Deletions do not take it: they only lower the counts, which cannot make a save exceed a limit.
     */
    private fun org.jetbrains.exposed.sql.Transaction.lockQuota() {
        execQuery("SELECT guard_id FROM selfdev_memory_quota_lock WHERE guard_id = ? FOR UPDATE", QUOTA_GUARD) { it.getString(1) }
            .singleOrNull() ?: error("selfdev_memory_quota_lock has no row; V24 is not applied")
    }

    /**
     * Gathers what the validator needs: the references that exist, the duplicate, and the counts for the quotas. Read-only, in the
     * same transaction as the write, and only for what the candidate uses.
     */
    private fun org.jetbrains.exposed.sql.Transaction.gatherFacts(candidate: MemoryCandidate, now: LocalDateTime): MemoryFacts {
        val refs = linkedMapOf<String, Boolean>()
        candidate.goalId?.let { refs["goal"] = true }
        candidate.planId?.let { refs["plan"] = true }
        candidate.runId?.let { refs["run"] = countOf("SELECT COUNT(*) FROM development_runs WHERE run_id = ?", it) > 0 }
        if (candidate.taskOrdinal != null && candidate.planId != null) {
            refs["task"] = true
        }

        val textKinds = MemoryKind.entries.filter { !it.isFact }
        val factKinds = MemoryKind.entries.filter { it.isFact }
        val goal = candidate.goalId
        return MemoryFacts(
            referenceFound = refs,
            duplicateOf = { sha -> findDuplicate(candidate, sha) },
            goalTextCount = if (goal == null) 0 else countActive(textKinds, "goal_id = ?", goal),
            goalFactCount = if (goal == null) 0 else countActive(factKinds, "goal_id = ?", goal),
            operatorTextCount = countActive(textKinds, "source_kind = ?", MemorySource.OPERATOR.name),
            totalActiveCount = countActive(MemoryKind.entries, null),
            autoTextTodayCount = countActive(textKinds, "source_kind <> ? AND created_at >= ?", MemorySource.OPERATOR.name, startOfUtcDay(now)),
        )
    }

    private fun org.jetbrains.exposed.sql.Transaction.findDuplicate(candidate: MemoryCandidate, sha: String): String? {
        val params = mutableListOf<Any?>(candidate.kind, sha)
        val refClause = StringBuilder()
        fun ref(column: String, value: Any?) {
            if (value == null) {
                refClause.append(" AND $column IS NULL")
            } else {
                refClause.append(" AND $column = ?")
                params += value
            }
        }
        ref("goal_id", candidate.goalId)
        ref("plan_id", candidate.planId)
        ref("run_id", candidate.runId)
        ref("task_ordinal", candidate.taskOrdinal)
        return execQuery(
            "SELECT record_id FROM selfdev_memory_records WHERE status = 'ACTIVE' AND kind = ? AND body_sha256 = ?$refClause ORDER BY created_at LIMIT 1",
            *params.toTypedArray(),
        ) { it.getString(1) }.firstOrNull()
    }

    private fun org.jetbrains.exposed.sql.Transaction.countActive(kinds: List<MemoryKind>, clause: String?, vararg params: Any?): Int {
        val sb = StringBuilder("SELECT COUNT(*) FROM selfdev_memory_records WHERE status = 'ACTIVE'")
        val all = mutableListOf<Any?>()
        if (kinds.size < MemoryKind.entries.size) {
            sb.append(" AND kind IN (${marks(kinds)})")
            all.addAll(kinds.map { it.name })
        }
        if (clause != null) {
            sb.append(" AND ").append(clause)
            all.addAll(params.toList())
        }
        return execQuery(sb.toString(), *all.toTypedArray()) { it.getInt(1) }.single()
    }

    private fun org.jetbrains.exposed.sql.Transaction.countOf(sql: String, vararg params: Any?): Int =
        execQuery(sql, *params) { it.getInt(1) }.single()

    /**
     * Tombstones the notes and deletes the facts in [rows] (record id, kind), with their plan references. The only UPDATE and DELETE
     * of the record table. Rows that are no longer ACTIVE are left alone.
     */
    private fun org.jetbrains.exposed.sql.Transaction.removeRecords(rows: List<Pair<String, String>>, reason: String, now: LocalDateTime) {
        if (rows.isEmpty()) return
        val factKinds = MemoryKind.entries.filter { it.isFact }.map { it.name }.toSet()
        val facts = rows.filter { it.second in factKinds }.map { it.first }
        val notes = rows.filter { it.second !in factKinds }.map { it.first }
        if (notes.isNotEmpty()) {
            execUpdate(
                "UPDATE selfdev_memory_records SET body = NULL, body_sha256 = NULL, body_chars = NULL, code = NULL, count_value = NULL, " +
                    "identity_sha256 = NULL, goal_id = NULL, plan_id = NULL, run_id = NULL, task_ordinal = NULL, status = 'DELETED', " +
                    "deleted_at = ?, delete_reason_code = ? WHERE status = 'ACTIVE' AND record_id IN (${marks(notes)})",
                *(listOf<Any?>(now, reason) + notes).toTypedArray(),
            )
        }
        if (facts.isNotEmpty()) {
            execUpdate(
                "DELETE FROM selfdev_memory_records WHERE status = 'ACTIVE' AND record_id IN (${marks(facts)})",
                *facts.toTypedArray(),
            )
        }
    }

    /** The only INSERT into `selfdev_memory_records`. Called only by [save], after the validator accepted the candidate. */
    private fun org.jetbrains.exposed.sql.Transaction.insertRecord(
        id: String,
        c: MemoryCandidate,
        n: NormalizedMemory,
        now: LocalDateTime,
        project: String,
    ) {
        execUpdate(
            "INSERT INTO selfdev_memory_records (record_id, kind, source_kind, trust_tier, goal_id, plan_id, run_id, task_ordinal, body, " +
                "body_sha256, body_chars, code, count_value, identity_sha256, status, created_by_hash, created_at, deleted_at, delete_reason_code, project_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, NULL, NULL, ?)",
            id, n.kind.name, n.source.name, n.tier.name, c.goalId, c.planId, c.runId, c.taskOrdinal, n.body, n.bodySha256, n.bodyChars,
            n.code, n.countValue, n.identitySha256, n.actorHash, now, project,
        )
    }

    /**
     * The project of the record's context (ADR 0022): the project of the goal's task, else of the plan's task, else of the run. Null when
     * none of them has one, or none of them exists. Only the project id is read; no text.
     */
    private fun org.jetbrains.exposed.sql.Transaction.projectOfContext(c: MemoryCandidate): String? {
        for (taskId in listOfNotNull(c.goalId, c.planId)) {
            val rows = execQuery("SELECT project_id FROM selfdev_tasks WHERE task_id = ?", taskId) { it.getString(1) }
            rows.firstOrNull()?.let { return it }
        }
        c.runId?.let { runId ->
            val rows = execQuery("SELECT project_id FROM development_runs WHERE run_id = ?", runId) { it.getString(1) }
            rows.firstOrNull()?.let { return it }
        }
        return null
    }

    /** The only INSERT into `selfdev_memory_events`. It takes fixed codes, counts and hashes only: never text. */
    private fun org.jetbrains.exposed.sql.Transaction.insertEvent(
        kind: String,
        recordId: String?,
        code: String?,
        scope: String?,
        detail: String?,
        count: Int?,
        actorHash: String?,
        now: LocalDateTime,
    ) {
        execUpdate(
            "INSERT INTO selfdev_memory_events (event_id, record_id, kind, code, scope, detail, count_value, actor_hash, at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            Ulid.generate(clock), recordId, kind, code, scope, detail, count, actorHash, now,
        )
    }

    private fun actorOf(c: MemoryCandidate): String? = if (c.channel == net.kigawa.kivra.selfdev.memory.MemoryChannel.HTTP_OPERATOR) {
        c.operatorId?.let { SelfDevMemoryValidator.actorHash(it) }
    } else {
        null
    }

    private class Where(val sql: String, val params: List<Any?>)

    private fun filterSql(f: MemoryFilter): Where {
        val sb = StringBuilder()
        val params = mutableListOf<Any?>()
        f.goalId?.let { sb.append(" AND goal_id = ?"); params += it }
        f.kind?.let { sb.append(" AND kind = ?"); params += it.name }
        f.source?.let { sb.append(" AND source_kind = ?"); params += it.name }
        f.tier?.let { sb.append(" AND trust_tier = ?"); params += it.name }
        f.createdAfter?.let { sb.append(" AND created_at >= ?"); params += it }
        f.createdBefore?.let { sb.append(" AND created_at < ?"); params += it }
        return Where(sb.toString(), params)
    }

    private fun scopeOf(f: MemoryFilter): String {
        val fields = buildList {
            if (f.goalId != null) add("goal_id")
            if (f.kind != null) add("kind")
            if (f.source != null) add("source")
            if (f.tier != null) add("tier")
            if (f.createdAfter != null) add("created_after")
            if (f.createdBefore != null) add("created_before")
        }
        return "$SCOPE_CONDITION:${fields.joinToString("+")}"
    }

    private fun marks(items: Collection<Any?>): String = items.joinToString(",") { "?" }

    /** The identities among [identities] that the query returns. [sql] has no IN clause yet; [params] are its parameters. */
    private fun org.jetbrains.exposed.sql.Transaction.identitiesWhere(sql: String, params: List<Any?>, identities: Set<String>): Set<String> =
        execQuery("$sql AND identity_sha256 IN (${marks(identities)})", *(params + identities.toList()).toTypedArray()) { it.getString(1) }
            .filterNotNull().toSet()

    private fun startOfUtcDay(now: LocalDateTime): LocalDateTime = now.toLocalDate().atStartOfDay()

    companion object {
        /**
         * ADR 0022 PR-B: the project backfill of the memory records. A record takes the project of its goal's Task, else of its plan's
         * Task, else of its Run. The only write is the `project_id` of a record that has none (see [ProjectBackfillRepository]). It lives
         * here because this table is written only by this repository.
         */
        internal fun projectBackfillTarget(database: Database): ProjectBackfillTarget = SqlProjectBackfillTarget(
            database,
            "selfdev_memory_records",
            "record_id",
            "COALESCE(" +
                "(SELECT COALESCE(g.project_id, (${repoProjectSql("g")})) FROM selfdev_tasks g WHERE g.task_id = selfdev_memory_records.goal_id), " +
                "(SELECT COALESCE(p.project_id, (${repoProjectSql("p")})) FROM selfdev_tasks p WHERE p.task_id = selfdev_memory_records.plan_id), " +
                "(SELECT COALESCE(r.project_id, (SELECT COALESCE(t.project_id, (${repoProjectSql("t")})) " +
                "FROM selfdev_tasks t WHERE t.run_id = r.run_id LIMIT 1)) FROM development_runs r " +
                "WHERE r.run_id = selfdev_memory_records.run_id))",
        )

        /** The most rows one conditional deletion or one retention batch may touch (ADR 0016 section 8.1 (b)). */
        const val MAX_CONDITION_DELETE = 500
        const val MAX_SEARCH_LIMIT = 200

        const val TEXT_RETENTION_DAYS = 180L
        const val TOMBSTONE_RETENTION_DAYS = 30L
        const val FACT_RETENTION_DAYS = 365L

        const val CODE_EMPTY_FILTER = "EMPTY_FILTER"
        const val CODE_LIMIT_EXCEEDED = "LIMIT_EXCEEDED"

        const val REASON_OPERATOR_DELETE = "OPERATOR_DELETE"
        const val REASON_CONDITION_DELETE = "CONDITION_DELETE"
        const val REASON_RETENTION = "RETENTION"

        /** The one row of `selfdev_memory_quota_lock` (V24). Locked by [save]; never updated. */
        private const val QUOTA_GUARD = "QUOTA"

        private const val SCOPE_ID = "ID"
        private const val SCOPE_CONDITION = "CONDITION"
        private const val SCOPE_RETENTION = "RETENTION"

        private const val EVENT_WRITTEN = "WRITTEN"
        private const val EVENT_REJECTED = "REJECTED"
        private const val EVENT_DUPLICATE = "DUPLICATE"
        private const val EVENT_DELETED = "DELETED"
        private const val EVENT_PURGED = "PURGED"
        private const val EVENT_SHADOW_SUPPRESS = "SHADOW_SUPPRESS"
    }
}
