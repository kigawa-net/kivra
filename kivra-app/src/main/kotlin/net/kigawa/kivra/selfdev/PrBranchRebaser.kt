package net.kigawa.kivra.selfdev

import java.time.Clock
import java.time.Duration
import kotlinx.coroutines.delay
import net.kigawa.kivra.core.InvalidTransitionException
import net.kigawa.kivra.core.Lease
import net.kigawa.kivra.core.LeaseLostException
import net.kigawa.kivra.core.PullRequestBinding
import net.kigawa.kivra.core.VersionConflictException
import net.kigawa.kivra.db.DevelopmentRun
import net.kigawa.kivra.github.ComparedFile
import net.kigawa.kivra.github.GitHubPort
import net.kigawa.kivra.github.GitHubResult
import net.kigawa.kivra.github.HeadMarker
import net.kigawa.kivra.github.PrBranchPort
import net.kigawa.kivra.github.PullRequest
import net.kigawa.kivra.github.PullRequestState
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.github.RepoTree
import net.kigawa.kivra.github.TreeEntryType
import org.slf4j.LoggerFactory

/** Limits of the pull request branch update (issue #276). Per pull request: [maxPerWindow] per [window], [maxTotal] in all. */
data class PrRebaseSettings(
    val maxPerWindow: Int = 1,
    val window: Duration = Duration.ofHours(1),
    val maxTotal: Int = 3,
    /** How often, and how many times, the pull request is read after a successful update request, to see the new head. */
    val observePolls: Int = 5,
    val observeInterval: Duration = Duration.ofSeconds(2),
    /**
     * The most GitHub reads one worker tick makes for the pull request branch update, across the runs of that tick (issue #351, item 3).
     * A look that would pass this limit is deferred to the next tick, and writes nothing.
     */
    val maxReadsPerTick: Int = DEFAULT_MAX_READS_PER_TICK,
) {
    companion object {
        const val DEFAULT_MAX_READS_PER_TICK = 40

        /** One update needs up to 22 reads: 7 before the request and 15 after it (the observation polls and one verification). */
        const val MIN_MAX_READS_PER_TICK = 25
        const val MAX_MAX_READS_PER_TICK = 200
    }
}

/** The GitHub reads of one worker tick (see [PrBranchRebaser.beginTick]). A read past [limit] throws [ReadBudgetExhausted]. */
private class ReadBudget(val limit: Int) {
    var used = 0
        private set

    /** The looks of this tick that were deferred. */
    var deferred = 0

    val remaining: Int get() = limit - used

    fun charge() {
        if (used >= limit) throw ReadBudgetExhausted()
        used++
    }
}

/** Thrown by a read past the tick's budget. It never leaves [PrBranchRebaser]: it ends the look as deferred. No stack trace. */
private class ReadBudgetExhausted : RuntimeException(null, null, false, false)

/**
 * Keeps a waiting self-development pull request on top of `main` (issue #276). It is called only from the pull request step, while the
 * run waits for a person, and only when the feature is switched on (`KIVRA_SELFDEV_PR_REBASE_ENABLED`, off by default).
 *
 * Two paths:
 * - **Behind (`behind_by` > 0 by the compare API), mergeable with no conflict, the head is still the recorded one**: the update is
 *   requested with `expected_head_sha` (after the audit row of the attempt is written). The new head is then verified and, only if it
 *   passes, recorded.
 * - **The head differs from the recorded one** (an update that landed later, or a push by a person): the new head is verified in the same
 *   way, and only a passing head is recorded. A head that does not pass stays, and the run waits for a person. A pull request that is
 *   already **merged** also accepts a head a person rebased onto `main` (one parent), recorded with its own reason code
 *   ([VERIFIED_REBASED]); an open pull request does not, so the auto-merge never decides on a head a person pushed.
 *
 * Verification of a new head `N` against the recorded head `O` and the current `main` head `M` (all must hold):
 * (a) `N` is a merge commit whose two parents are exactly `O` and `P`, two different commits, **or** (a person rebased the branch onto
 *     `main` and force-pushed, issue: Run 01M7938HHQY5SD2W433XS9506M / PR #529) `N` has exactly one parent `P`, and `P` is not `O`. In
 *     both shapes `P` is `M` or an ancestor of `M` (the compare API reports `ahead_by` 0 for `M...P`): `main` may have moved on since the
 *     update was made, and the update is still the same change. A single-parent `N` whose parent is not on `main` (a commit added on top
 *     of the pull request, or a rebase onto another branch) is refused.
 * (b) The pull request's own change set is the same before and after: the files that differ between `merge-base(O, P)` and `O` (path, mode
 *     and blob hash, sorted) equal the files that differ between `P` and `N`. If they differ, the changed lines of the pull request
 *     are compared (second step, `sameChangedLines`): the same paths, statuses `added`/`modified`/`removed`, patches present and within a
 *     size limit, the `+`/`-` lines equal in order, and the modes of the changed paths equal in `O` and `N`. Blobs and the context lines are
 *     not compared, so a change to main's own lines around the pull request's lines passes. A change set or lines that differ, or that
 *     cannot be read in full, is refused. The policy result is not run again.
 *
 * A refusal is never a failure: the run stays in PULL_REQUEST with a fixed reason code. Logs and audit rows carry the run id, the first 12
 * characters of heads, and fixed codes only: never a title, body, path, file content, or model output.
 */
class PrBranchRebaser(
    private val repo: RepoRef,
    private val baseBranch: String,
    /** The App bot's user id. A pull request opened by anyone else is never touched. */
    private val botUserId: Long,
    private val port: PrBranchPort,
    private val github: GitHubPort,
    private val runs: DevelopmentRunStore,
    private val settings: PrRebaseSettings = PrRebaseSettings(),
    private val clock: Clock = Clock.systemUTC(),
    private val pause: suspend (Duration) -> Unit = { delay(it.toMillis()) },
    /**
     * The body write that moves the pull request's `kivra-head-sha:` marker to the re-bound head (ADR 0014 addendum, U-11 option A).
     * Null keeps the previous behaviour: the marker stays at the old head, and the automatic merge refuses the Run with
     * `REBOUND_NOT_ELIGIBLE`.
     */
    private val markers: net.kigawa.kivra.github.PrClosePort? = null,
) {
    /** The overlap result per (pull request head, base head) pair, least recently used first. Guarded by itself. */
    private val overlapCache = object : LinkedHashMap<Pair<String, String>, Boolean>(OVERLAP_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, Boolean>?): Boolean = size > OVERLAP_CACHE_SIZE
    }

    /**
     * What one look did. [Held] carries a fixed reason code. [Rebound] means the recorded head was moved to a verified head. [Deferred]
     * means the read budget of the tick ran out: nothing was written, and the look is repeated in the next tick.
     */
    sealed interface Outcome {
        data object NoAction : Outcome
        data class Held(val code: String) : Outcome
        data object Rebound : Outcome
        data object Deferred : Outcome
    }

    /** The GitHub reads of the current worker tick, shared by the runs of that tick. */
    private var budget = ReadBudget(settings.maxReadsPerTick)

    /**
     * Starts the read budget of a new worker tick. The worker calls it once before it advances the runs of a tick, so the looks of that tick
     * share [PrRebaseSettings.maxReadsPerTick]. When the previous tick deferred any look, one line with the fixed code and the count is logged.
     */
    fun beginTick() {
        val ended = budget
        if (ended.deferred > 0) {
            logger.info("pull request branch read budget reached: code={} limit={} deferredRuns={}", READ_BUDGET, ended.limit, ended.deferred)
        }
        budget = ReadBudget(settings.maxReadsPerTick)
    }

    /**
     * One look at a pull request that waits for a person. [renew] renews the lease before a provider write (it throws when the lease is
     * lost), and [version] reads the run's current version for a fenced write. Lease loss and version conflicts are not caught here: the
     * runner maps them to a skipped call.
     */
    suspend fun look(
        lease: Lease,
        run: DevelopmentRun,
        binding: PullRequestBinding,
        pullRequest: PullRequest,
        renew: () -> Unit,
        version: () -> Long,
    ): Outcome = withinBudget { lookOnce(lease, run, binding, pullRequest, renew, version) }

    private suspend fun lookOnce(
        lease: Lease,
        run: DevelopmentRun,
        binding: PullRequestBinding,
        pullRequest: PullRequest,
        renew: () -> Unit,
        version: () -> Long,
    ): Outcome {
        if (pullRequest.state != PullRequestState.OPEN || pullRequest.merged) return Outcome.NoAction
        if (pullRequest.authorId != botUserId) return Outcome.NoAction
        if (pullRequest.headSha == binding.headSha) {
            // The recorded head is the pull request head, so no rebind will run. A marker left at an older head (a rebind before the marker
            // write existed, or a repair after a crash) is moved here, which is the only other way the three-way match of C4 can fail.
            val repaired = repairStaleMarker(run, pullRequest, renew)
            if (repaired != null) return repaired
            return updateIfBehind(lease, run, binding, pullRequest, renew, version)
        }
        // The head differs from the recorded one: a landed update or a push by a person. Only a verified head is recorded.
        val (rebased, verdict) = verifyShape(binding.headSha, pullRequest.headSha, allowRebased = false)
        if (verdict != null) return held(run, verdict)
        return rebind(lease, run, binding.headSha, pullRequest.headSha, renew, version, if (rebased) VERIFIED_REBASED else VERIFIED, pullRequest.number)
    }

    /** Runs [body]. A read past the tick's budget ends it as [Outcome.Deferred]; nothing written before that point is undone. */
    private suspend fun withinBudget(body: suspend () -> Outcome): Outcome = try {
        body()
    } catch (e: ReadBudgetExhausted) {
        budget.deferred++
        Outcome.Deferred
    }

    /** One GitHub read, charged to the budget of the tick. Writes are not charged. */
    private suspend fun <T> read(call: suspend () -> GitHubResult<T>): GitHubResult<T> {
        budget.charge()
        return call()
    }

    /**
     * Moves the body marker of a pull request whose recorded head already equals its head (ADR 0014 addendum U-11 option A). A Run bound
     * before the marker write existed can be in exactly this state: the rebind happened, so nothing else will move the marker, and the
     * automatic merge refuses it with HEAD_MISMATCH for ever. The body comes with the pull request, so this costs no read. A body without
     * exactly one marker line is left alone. Null when there is nothing to do; a failed or unknown write is reported as the rebind's is.
     */
    private suspend fun repairStaleMarker(
        run: DevelopmentRun,
        pullRequest: PullRequest,
        renew: () -> Unit,
    ): Outcome? {
        val writer = markers ?: return null
        val marker = HeadMarker.of(pullRequest.body) ?: return null
        if (marker == pullRequest.headSha) return null
        renew()
        return when (val m = writer.updateHeadMarker(repo, pullRequest.number, pullRequest.headSha)) {
            is GitHubResult.Success -> {
                logger.info("pull request head marker repaired: runId={}", run.runId.value)
                Outcome.NoAction
            }
            is GitHubResult.Failure -> {
                logger.warn("pull request head marker repair failed: runId={} code={}", run.runId.value, m.kind.code)
                held(run, "$MARKER_${m.kind.code}")
            }
            // The write may have landed; the next look reads the body again and either sees the new marker or repairs it once more.
            is GitHubResult.Unknown -> Outcome.Deferred
        }
    }

    private suspend fun updateIfBehind(
        lease: Lease,
        run: DevelopmentRun,
        binding: PullRequestBinding,
        pullRequest: PullRequest,
        renew: () -> Unit,
        version: () -> Long,
    ): Outcome {
        val view = when (val r = read { port.getPrRebaseView(repo, pullRequest.number) }) {
            is GitHubResult.Success -> r.value
            else -> return Outcome.NoAction
        }
        // The trigger is the distance to the base (compare API), not `mergeable_state`: GitHub reports "behind" only when the base branch
        // requires the head to be up to date, which this repository does not. A conflict, or a mergeable value that is not known yet, is
        // not touched. A distance that cannot be read is not a reason to update.
        if (view.pullRequest.headSha != binding.headSha) return Outcome.NoAction
        if (view.mergeable != true || view.mergeableState == MERGEABLE_DIRTY) return Outcome.NoAction
        val behindBy = (read { port.getBehindBy(repo, baseBranch, binding.headSha) } as? GitHubResult.Success)?.value
            ?: return Outcome.NoAction
        if (behindBy <= 0) return Outcome.NoAction

        val now = clock.instant()
        val (total, recent) = runs.countRebaseAttempts(run.runId, now.minus(settings.window))
        if (total >= settings.maxTotal) return held(run, LIMIT_TOTAL)
        if (recent >= settings.maxPerWindow) return Outcome.NoAction

        // Before the request (not an attempt, so it does not count): a path that both the pull request and main changed is never the same
        // change after the update, so the new head would be refused by (b) and the recorded head would stay behind. Such a branch is not
        // updated. A check that cannot be read is not a reason to update.
        val overlap = overlapsMain(binding.headSha) ?: return Outcome.NoAction
        if (overlap) return held(run, OVERLAPPING_PATHS)

        // The reads after the request (the observation polls and one verification) must fit in this tick's budget before the request is sent,
        // so that a request is never left without its verification. Otherwise the look is deferred, and nothing is written.
        if (budget.remaining < settings.observePolls + VERIFY_READS) throw ReadBudgetExhausted()

        // The attempt is written before the request, so a crash after the request still counts against the limit.
        renew()
        runs.recordRebaseAttempt(lease, binding.headSha)
        renew()
        // A refused request (409, 422) is recorded with its fixed code. An unknown outcome may still have landed: the head is read below.
        val updateCode = when (val update = port.updatePrBranch(repo, pullRequest.number, binding.headSha)) {
            is GitHubResult.Success -> null
            is GitHubResult.Failure -> update.kind.code
            is GitHubResult.Unknown -> UPDATE_UNKNOWN
        }
        val newHead = observeNewHead(pullRequest.number, binding.headSha)
        if (newHead == null) return holdAfterAttempt(lease, run, binding.headSha, updateCode ?: NOT_OBSERVED)
        val (rebased, verdict) = verifyShape(binding.headSha, newHead, allowRebased = false)
        if (verdict != null) return holdAfterAttempt(lease, run, binding.headSha, verdict)
        return rebind(lease, run, binding.headSha, newHead, renew, version, if (rebased) VERIFIED_REBASED else VERIFIED, pullRequest.number)
    }

    /**
     * Whether the pull request and the current base head change a common path, both measured from their merge base. Null when a read fails
     * or a tree is truncated. A result for a (head, base head) pair never changes (the commits are immutable), so a determined result is kept
     * for that pair, and the next look reads only the base head.
     */
    private suspend fun overlapsMain(headSha: String): Boolean? {
        val mainHead = when (val r = read { github.getBranch(repo, baseBranch) }) {
            is GitHubResult.Success -> r.value?.headSha ?: return null
            else -> return null
        }
        val key = headSha to mainHead
        synchronized(overlapCache) { overlapCache[key] }?.let { return it }
        val mergeBase = (read { port.mergeBaseOf(repo, headSha, mainHead) } as? GitHubResult.Success)?.value ?: return null
        val baseTree = treeOf(mergeBase) ?: return null
        val prTree = treeOf(headSha) ?: return null
        val mainTree = treeOf(mainHead) ?: return null
        val prPaths = changedFiles(baseTree, prTree)?.mapTo(HashSet()) { it.path } ?: return null
        val mainPaths = changedFiles(baseTree, mainTree)?.mapTo(HashSet()) { it.path } ?: return null
        val overlap = prPaths.any { it in mainPaths }
        synchronized(overlapCache) { overlapCache[key] = overlap }
        return overlap
    }

    /** Reads the pull request until its head differs from [oldHead], at most [PrRebaseSettings.observePolls] times. */
    private suspend fun observeNewHead(number: Int, oldHead: String): String? {
        repeat(settings.observePolls) {
            pause(settings.observeInterval)
            val head = (read { github.getPullRequest(repo, number) } as? GitHubResult.Success)?.value?.headSha
            if (head != null && head != oldHead) return head
        }
        return null
    }

    /**
     * Verifies [newHead] against [oldHead] and the current base head. Returns null when it passes, else the fixed reason code. Every read
     * is a read-only GET, and a failed or truncated read is a refusal, never a pass.
     */
    /**
     * Verifies [newHead] and tells its shape of the new head: true when it is a single-parent (rebased) head. The second value is null when it passes,
     * else the fixed reason code.
     */
    private suspend fun verifyShape(oldHead: String, newHead: String, allowRebased: Boolean): Pair<Boolean, String?> {
        var rebased = false
        val verdict = verifyHead(oldHead, newHead, allowRebased) { rebased = it }
        return rebased to verdict
    }

    private suspend fun verifyHead(oldHead: String, newHead: String, allowRebased: Boolean, shape: (Boolean) -> Unit): String? {
        if (newHead == oldHead) return PARENTS_MISMATCH
        val main = when (val r = read { github.getBranch(repo, baseBranch) }) {
            is GitHubResult.Success -> r.value?.headSha ?: return VERIFY_FAILED
            else -> return VERIFY_FAILED
        }
        val parents = (read { port.getCommitParents(repo, newHead) } as? GitHubResult.Success)?.value ?: return VERIFY_FAILED
        // (a) A merge of exactly two different commits, one of them the recorded head; or a single commit (a rebase onto main by a person)
        // whose parent is not the recorded head. The other parent is the base as it was when the update was made: it is the current base
        // head or one of its ancestors (main may have moved again since then). Checked below with ahead_by.
        val other = when {
            parents.size == 2 && parents.toSet().size == 2 && oldHead in parents -> parents.single { it != oldHead }
            allowRebased && parents.size == 1 && parents.single() != oldHead -> parents.single().also { shape(true) }
            else -> return PARENTS_MISMATCH
        }
        val ahead = (read { port.getAheadBy(repo, main, other) } as? GitHubResult.Success)?.value ?: return VERIFY_FAILED
        if (ahead < 0) return VERIFY_FAILED
        if (ahead > 0) return PARENTS_MISMATCH

        val base = (read { port.mergeBaseOf(repo, oldHead, other) } as? GitHubResult.Success)?.value ?: return VERIFY_FAILED
        val baseTree = treeOf(base) ?: return VERIFY_FAILED
        val oldTree = treeOf(oldHead) ?: return VERIFY_FAILED
        val otherTree = treeOf(other) ?: return VERIFY_FAILED
        val newTree = treeOf(newHead) ?: return VERIFY_FAILED
        // (b) The pull request's own change set is identical before and after (path, mode, blob). When the blobs differ only because main
        // changed the same file, the changed lines are compared instead (see sameChangedLines).
        val before = changedFiles(baseTree, oldTree) ?: return VERIFY_FAILED
        val after = changedFiles(otherTree, newTree) ?: return VERIFY_FAILED
        if (before == after) return null
        return sameChangedLines(base, oldHead, other, newHead, oldTree, newTree)
    }

    /**
     * (b), second step: the changed lines of the pull request are the same before and after. Only called when the (path, mode, blob) sets
     * differ. Every check below is a refusal with [DIFF_CHANGED], except a read that fails, which is [VERIFY_FAILED]:
     * (i) the same paths; (ii) the same status per path, `added`, `modified` or `removed`; (iii) a patch for every path; (vii) the patches
     * within [PATCH_BYTE_LIMIT] in total; (iv) for every path, the `+` and `-` lines of the patch (hunk headers and context lines left out,
     * `\ No newline` lines kept) are equal in order; (vi) the mode of every changed path is the same in the old and the new tree.
     */
    private suspend fun sameChangedLines(
        base: String,
        oldHead: String,
        other: String,
        newHead: String,
        oldTree: RepoTree,
        newTree: RepoTree,
    ): String? {
        val before = compareFilesOf(base, oldHead) ?: return VERIFY_FAILED
        val after = compareFilesOf(other, newHead) ?: return VERIFY_FAILED
        if (before.size >= COMPARE_FILE_LIMIT || after.size >= COMPARE_FILE_LIMIT) return DIFF_CHANGED
        val beforeByPath = before.associateBy { it.filename }
        val afterByPath = after.associateBy { it.filename }
        if (beforeByPath.size != before.size || afterByPath.size != after.size) return DIFF_CHANGED
        if (beforeByPath.keys != afterByPath.keys) return DIFF_CHANGED
        var bytes = 0L
        for ((path, b) in beforeByPath) {
            val a = afterByPath.getValue(path)
            if (b.status !in CHANGE_STATUSES || b.status != a.status) return DIFF_CHANGED
            val bp = b.patch ?: return DIFF_CHANGED
            val ap = a.patch ?: return DIFF_CHANGED
            bytes += bp.toByteArray(Charsets.UTF_8).size + ap.toByteArray(Charsets.UTF_8).size
            if (bytes > PATCH_BYTE_LIMIT) return DIFF_CHANGED
        }
        val oldModes = blobsOf(oldTree) ?: return VERIFY_FAILED
        val newModes = blobsOf(newTree) ?: return VERIFY_FAILED
        for ((path, b) in beforeByPath) {
            val a = afterByPath.getValue(path)
            if (changedLinesOf(b.patch.orEmpty()) != changedLinesOf(a.patch.orEmpty())) return DIFF_CHANGED
            if (oldModes[path]?.first != newModes[path]?.first) return DIFF_CHANGED
        }
        return null
    }

    /** The compare answer of a commit pair, or null when it cannot be read. */
    private suspend fun compareFilesOf(base: String, head: String): List<ComparedFile>? =
        (read { port.getCompareFiles(repo, base, head) } as? GitHubResult.Success)?.value

    /** The `+` and `-` lines of a patch, in order, and the `\ No newline` markers. Hunk headers and context lines are not part of it. */
    private fun changedLinesOf(patch: String): List<String> =
        patch.split('\n').filter { it.startsWith('+') || it.startsWith('-') || it.startsWith(NO_NEWLINE_MARKER) }

    /**
     * A merged pull request whose head is not the recorded one (issue #276): the recorded head is moved to [pullRequest]'s head only when
     * it passes [verify]. A refusal writes nothing, and the caller then completes the run through the merge Authority as before, which
     * refuses the head mismatch. This is not an update request, so it does not count against the limits.
     */
    suspend fun reconcileMergedHead(
        lease: Lease,
        run: DevelopmentRun,
        binding: PullRequestBinding,
        pullRequest: PullRequest,
        renew: () -> Unit,
        version: () -> Long,
    ): Outcome = withinBudget {
        if (!pullRequest.merged) return@withinBudget Outcome.NoAction
        if (pullRequest.authorId != botUserId) return@withinBudget Outcome.NoAction
        if (pullRequest.headSha == binding.headSha) return@withinBudget Outcome.NoAction
        val (rebased, verdict) = verifyShape(binding.headSha, pullRequest.headSha, allowRebased = true)
        if (verdict != null) return@withinBudget held(run, verdict)
        rebind(lease, run, binding.headSha, pullRequest.headSha, renew, version, if (rebased) VERIFIED_REBASED else VERIFIED, pullRequest.number)
    }

    private suspend fun treeOf(commitSha: String): RepoTree? =
        (read { port.listTreeAt(repo, commitSha) } as? GitHubResult.Success)?.value

    /** One file of a change set: its path, mode and blob hash after the change. An absent side is empty. */
    private data class ChangedFile(val path: String, val mode: String, val blobSha: String)

    /** Blob-like entries of the tree by path. Null when an entry has no object id (the listing cannot prove its content). */
    private fun blobsOf(tree: RepoTree): Map<String, Pair<String, String>>? {
        val out = HashMap<String, Pair<String, String>>()
        for (e in tree.entries) {
            if (e.type == TreeEntryType.TREE) continue
            val sha = e.sha ?: return null
            out[e.path] = e.mode to sha
        }
        return out
    }

    /** The files that differ from [from] to [to], sorted by path. Null when either side cannot be read in full. */
    private fun changedFiles(from: RepoTree, to: RepoTree): List<ChangedFile>? {
        val a = blobsOf(from) ?: return null
        val b = blobsOf(to) ?: return null
        return (a.keys + b.keys).sorted().mapNotNull { path ->
            val x = a[path]
            val y = b[path]
            if (x == y) null else ChangedFile(path, y?.first.orEmpty(), y?.second.orEmpty())
        }
    }

    private suspend fun rebind(
        lease: Lease,
        run: DevelopmentRun,
        fromHead: String,
        toHead: String,
        renew: () -> Unit,
        version: () -> Long,
        code: String = VERIFIED,
        number: Int? = null,
    ): Outcome {
        renew()
        // Move the body marker first: the rebind records a head that C4 compares with the marker. A failed marker write leaves the recorded
        // head at fromHead (the rebind is not attempted), so the pair stays consistent and the next look tries again.
        if (number != null && markers != null) {
            when (val m = markers.updateHeadMarker(repo, number, toHead)) {
                is GitHubResult.Success -> Unit
                is GitHubResult.Failure -> {
                    logger.warn("pull request head marker update failed: runId={} code={}", run.runId.value, m.kind.code)
                    return held(run, "$MARKER_${m.kind.code}")
                }
                is GitHubResult.Unknown -> {
                    // The write may have landed. The recorded head stays; the next look re-verifies the head and updates the marker again.
                    logger.warn("pull request head marker update unknown: runId={} code={}", run.runId.value, MARKER_UNKNOWN)
                    return Outcome.Deferred
                }
            }
        }
        return try {
            runs.rebindPullRequestHead(lease, version(), fromHead, toHead, code)
            logger.info("pull request head rebound: runId={} code={}", run.runId.value, code)
            Outcome.Rebound
        } catch (e: LeaseLostException) {
            throw e
        } catch (e: VersionConflictException) {
            throw e
        } catch (e: InvalidTransitionException) {
            throw e
        } catch (e: RuntimeException) {
            // Rolled back as a whole by the store: the recorded head is still [fromHead].
            logger.warn("pull request head rebind failed: runId={} code={}", run.runId.value, REBIND_FAILED)
            Outcome.Held(REBIND_FAILED)
        }
    }

    /** A hold that follows an attempt: it is audited, so the run's trail shows why the branch was left. */
    private fun holdAfterAttempt(lease: Lease, run: DevelopmentRun, fromHead: String, code: String): Outcome {
        runs.recordRebaseHold(lease, fromHead, code)
        return held(run, code)
    }

    private fun held(run: DevelopmentRun, code: String): Outcome {
        logger.info("pull request branch left for a person: runId={} code={}", run.runId.value, code)
        return Outcome.Held(code)
    }

    private companion object {
        val logger = LoggerFactory.getLogger(PrBranchRebaser::class.java)

        /** GitHub's `mergeable_state` when the head conflicts with the base. */
        const val MERGEABLE_DIRTY = "dirty"

        /** Pairs kept by the overlap cache. A pull request's head and the base head change about once a minute at most. */
        const val OVERLAP_CACHE_SIZE = 16

        /** The most reads one verification makes: base head, parents, distance, merge base, four trees and two compares. */
        const val VERIFY_READS = 10

        /** The log code of a tick whose looks were deferred by the read budget. */
        const val READ_BUDGET = "PR_REBASE_READ_BUDGET"

        /** The compare API lists at most this many files; a list this long may be cut, so it is refused. */
        const val COMPARE_FILE_LIMIT = 300

        /** Total size of the patches compared by the second step of (b). */
        const val PATCH_BYTE_LIMIT = 256L * 1024

        const val NO_NEWLINE_MARKER = "\\ No newline at end of file"

        /** The statuses whose changed lines can be compared. A rename, copy or type change is refused. */
        val CHANGE_STATUSES = setOf("added", "modified", "removed")

        const val VERIFIED = "PR_REBASE_VERIFIED"
        /** A head a person rebased onto main (one parent on main), verified to carry the same change and recorded. */
        const val VERIFIED_REBASED = "PR_REBASE_VERIFIED_REBASED"
        const val OVERLAPPING_PATHS = "PR_REBASE_OVERLAPPING_PATHS"
        const val LIMIT_TOTAL = "PR_REBASE_LIMIT_TOTAL"
        const val UPDATE_UNKNOWN = "PR_REBASE_UPDATE_UNKNOWN"
        const val NOT_OBSERVED = "PR_REBASE_NOT_OBSERVED"
        const val PARENTS_MISMATCH = "PR_REBASE_PARENTS_MISMATCH"
        const val DIFF_CHANGED = "PR_REBASE_DIFF_CHANGED"
        const val VERIFY_FAILED = "PR_REBASE_VERIFY_FAILED"
        const val REBIND_FAILED = "PR_REBASE_REBIND_FAILED"

        /** The body marker write of a re-bind failed (fixed prefix plus the provider's code); the recorded head is unchanged. */
        const val MARKER_ = "PR_REBASE_MARKER_"

        /** The body marker write may have landed; the recorded head is unchanged and the next look re-verifies. */
        const val MARKER_UNKNOWN = "PR_REBASE_MARKER_UNKNOWN"
    }
}
