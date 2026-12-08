package net.kigawa.kivra.selfdev.postmerge

import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One automatic merge that is being watched on `main` (ADR 0014 section 4: the post-merge breaker). */
data class PostMergeWatchRow(
    val runId: String,
    val repo: String,
    val prNumber: Int,
    val mergeSha: String,
    val mergedAt: Instant,
    val deadline: Instant,
    val state: String,
)

/** What the operator surfaces show about the post-merge watch: fixed ids and counts only (ADR 0030). */
data class PostMergeSummary(
    /** Rows still being watched. */
    val watching: Int,
    /** Automatic merges that turned main red in the last 24 hours. */
    val redLast24h: Int,
    /** The reason code of the most recent red, or null when none. */
    val lastReasonCode: String?,
    /** The merge commit of the most recent red, or null when none. */
    val lastMergeSha: String?,
)

/**
 * Persistence of the post-merge watch. A row starts PENDING when the automatic merge succeeds and ends GREEN, RED or
 * EXPIRED; only PENDING rows are read again. It stores fixed ids, a SHA and a reason code, never PR or task text.
 */
interface PostMergeWatchStore {
    /** Records a merged PR. Idempotent on [runId]: a repeated record keeps the first deadline. */
    fun record(runId: String, repo: String, prNumber: Int, mergeSha: String, mergedAt: Instant, deadline: Instant)

    /** PENDING rows whose deadline has not passed, oldest first, at most [limit]. */
    fun pending(now: Instant, limit: Int): List<PostMergeWatchRow>

    /** Closes the row. [reasonCode] carries a fixed code only. */
    fun settle(runId: String, state: String, checkedAt: Instant, reasonCode: String? = null)

    /** The current state of [runId], or null when it was never recorded. */
    fun state(runId: String): String?

    /**
     * GREEN rows whose last check is older than [checkedBefore] and whose merge is younger than [mergedAfter], oldest check first, at most
     * [limit]. They are re-checked for a while after going green: a red main that appears late is still stopped.
     */
    fun greensForRecheck(checkedBefore: Instant, mergedAfter: Instant, limit: Int): List<PostMergeWatchRow>

    /** Marks a GREEN row as checked at [checkedAt] without changing its state. */
    fun touchGreen(runId: String, checkedAt: Instant)
}

/** What the breaker does when `main` turns red: stop the automatic merge AND the intake (ADR 0014 section 4). */
interface PostMergeHalt {
    fun halt(runId: String, reasonCode: String)
}

/**
 * Watches `main` after an automatic merge (ADR 0014 section 4). Until the deadline, each pending row asks GitHub for
 * the check runs of the merge commit:
 *  - a failure (failure / timed out / cancelled / action required / stale) stops the automatic merge and the intake
 *    with `MAIN_CI_RED`, and never resumes automatically;
 *  - every check passing settles the row GREEN;
 *  - still running, or an unreadable answer, leaves the row PENDING until the deadline, then EXPIRED.
 *
 * The tick never throws: a failure is logged (class name only) and retried on the next tick.
 */
class PostMergeWatch(
    private val store: PostMergeWatchStore,
    private val checks: PostMergeChecks,
    private val halt: PostMergeHalt,
    private val clock: Clock = Clock.systemUTC(),
    /** How long `main` is watched after a merge. */
    val window: Duration = DEFAULT_WINDOW,
    /** How many rows one tick looks at. */
    private val batch: Int = DEFAULT_BATCH,
    /** How often the tick runs. */
    private val interval: Duration = INTERVAL,
    /** How long after a merge a green row keeps being re-checked. */
    val recheckWindow: Duration = RE_CHECK_WINDOW,
) {
    init {
        require(!window.isNegative && !window.isZero) { "window must be positive" }
        require(batch > 0) { "batch must be positive" }
        require(!interval.isNegative && !interval.isZero) { "interval must be positive" }
    }

    /** Runs [tick] every [interval] in [scope] until the scope is cancelled. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            try {
                tick()
                tickRecheck()
            } catch (e: CancellationException) {
                throw e
            }
            delay(interval.toMillis())
        }
    }

    /** Records a merge that just happened. The caller has already merged; this only starts the watch. */
    fun record(runId: String, repo: String, prNumber: Int, mergeSha: String) {
        val now = clock.instant()
        store.record(runId, repo, prNumber, mergeSha, now, now.plus(window))
    }

    /** One pass. Returns the number of rows it settled (GREEN, RED or EXPIRED). */
    suspend fun tick(): Int = try {
        var settled = 0
        val now = clock.instant()
        for (row in store.pending(now, batch)) {
            val expired = !row.deadline.isAfter(now)
            when (val result = checks.check(row.repo, row.mergeSha)) {
                is CheckResult.Failed -> {
                    halt.halt(row.runId, REASON_MAIN_CI_RED)
                    store.settle(row.runId, STATE_RED, now, REASON_MAIN_CI_RED)
                    logger.warn("post-merge watch: main is red, halted code={}", REASON_MAIN_CI_RED)
                    settled++
                }
                is CheckResult.Passed -> {
                    store.settle(row.runId, STATE_GREEN, now)
                    settled++
                }
                is CheckResult.Running -> {
                    if (expired) {
                        store.settle(row.runId, STATE_EXPIRED, now, REASON_WATCH_WINDOW_ENDED)
                        settled++
                    }
                }
                is CheckResult.Unreadable -> {
                    if (expired) {
                        store.settle(row.runId, STATE_EXPIRED, now, REASON_UNREADABLE)
                        settled++
                    }
                }
            }
        }
        settled
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn("post-merge watch failed: exception={}", e.javaClass.simpleName)
        0
    }

    /**
     * Re-checks the rows that went GREEN recently: a main that turns red a while after the merge is still stopped (ADR 0030 addendum).
     * One row costs one read every RECHECK_INTERVAL while it is younger than [recheckWindow]; the pass never throws.
     */
    suspend fun tickRecheck(): Int = try {
        val now = clock.instant()
        var checked = 0
        for (row in store.greensForRecheck(now.minus(RECHECK_INTERVAL), now.minus(recheckWindow), batch)) {
            when (checks.check(row.repo, row.mergeSha)) {
                is CheckResult.Failed -> {
                    halt.halt(row.runId, REASON_MAIN_CI_RED_LATE)
                    store.settle(row.runId, STATE_RED, now, REASON_MAIN_CI_RED_LATE)
                    logger.warn("post-merge watch: main turned red late, halted code={}", REASON_MAIN_CI_RED_LATE)
                    checked++
                }
                else -> {
                    // Passed, running or unreadable: it keeps its state and gets another look after the interval.
                    store.touchGreen(row.runId, now)
                    checked++
                }
            }
        }
        checked
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn("post-merge watch recheck failed: exception={}", e.javaClass.simpleName)
        0
    }

    companion object {
        private val logger = org.slf4j.LoggerFactory.getLogger(PostMergeWatch::class.java)

        const val STATE_PENDING = "PENDING"
        const val STATE_GREEN = "GREEN"
        const val STATE_RED = "RED"
        const val STATE_EXPIRED = "EXPIRED"

        const val REASON_MAIN_CI_RED = "MAIN_CI_RED"
        const val REASON_WATCH_WINDOW_ENDED = "WATCH_WINDOW_ENDED"
        const val REASON_UNREADABLE = "CHECKS_UNREADABLE"

        /** 60 minutes, as ADR 0014 section 4 (暫定). */
        val DEFAULT_WINDOW: Duration = Duration.ofMinutes(60)
        const val DEFAULT_BATCH = 20

        /** One minute, as the automatic merge's tick. */
        val INTERVAL: Duration = Duration.ofMinutes(1)

        /** How often a GREEN row is re-checked after its merge. */
        val RECHECK_INTERVAL: Duration = Duration.ofMinutes(30)

        /** How long after the merge a GREEN row is re-checked. */
        val RE_CHECK_WINDOW: Duration = Duration.ofHours(24)

        const val REASON_MAIN_CI_RED_LATE = "MAIN_CI_RED_LATE"
    }
}

/** What a check read says about the merge commit. */
sealed interface CheckResult {
    /** At least one check failed; `main` is red. */
    data class Failed(val failed: List<String>) : CheckResult

    /** Every check finished and none failed. */
    data object Passed : CheckResult

    /** Checks are still running (or none reported yet). */
    data object Running : CheckResult

    /** GitHub could not be read (network, auth, protocol). Treated as "unknown", never as success. */
    data class Unreadable(val code: String) : CheckResult
}

fun interface PostMergeChecks {
    suspend fun check(repo: String, sha: String): CheckResult
}
