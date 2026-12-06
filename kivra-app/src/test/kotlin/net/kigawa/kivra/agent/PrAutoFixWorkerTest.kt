package net.kigawa.kivra.agent

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import net.kigawa.kivra.core.DevelopmentRunState
import net.kigawa.kivra.core.RunCompletionMode
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.db.execUpdate
import net.kigawa.kivra.github.BranchInfo
import net.kigawa.kivra.github.CheckConclusion
import net.kigawa.kivra.github.CheckRun
import net.kigawa.kivra.github.CheckRunsSummary
import net.kigawa.kivra.github.CombinedStatus
import net.kigawa.kivra.github.CommitFilesRequest
import net.kigawa.kivra.github.CommittedFiles
import net.kigawa.kivra.github.CreateIssue
import net.kigawa.kivra.github.CreatePullRequest
import net.kigawa.kivra.github.EnsuredBranch
import net.kigawa.kivra.github.EnsuredPullRequest
import net.kigawa.kivra.github.GitHubPort
import net.kigawa.kivra.github.GitHubResult
import net.kigawa.kivra.github.PullRequest
import net.kigawa.kivra.github.RepoFileContent
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.github.RepoTree
import net.kigawa.kivra.github.Review
import org.jetbrains.exposed.sql.transactions.transaction

/**
 * PrAutoFixWorker tests. The run table is a real [TestDb]; GitHub and the Developer are fakes; time is a virtual [Clock].
 * No test waits in real time, and no external service is called.
 */
class PrAutoFixWorkerTest {

    @Test
    fun `a PR that reached maxAttemptsPerPr is not auto-fixed again`() = runBlocking { TestDb().use { db ->
        // Given
        db.developingRun()
        val clock = PrAutoFixTestClock(T0)
        val developer = FakeDeveloper()
        val github = FakeGitHub(checkRuns = listOf(failedCheck(clock.instant())))
        val config = PrAutoFixConfig(ciFailureDelay = Duration.ZERO, maxAttemptsPerPr = 3)
        val worker = PrAutoFixWorker(github, developer, db.runs, config, clock)

        // When: three attempts are used up, then the PR is offered again
        repeat(3) {
            worker.tick()
            clock.advance(Duration.ofMinutes(1))
        }
        val pass = worker.tick()

        // Then
        assertEquals(0, pass.fixesAttempted)
        assertEquals(3, developer.proposeCount)
    } }

    @Test
    fun `a CI failure younger than ciFailureDelay does not start an auto-fix`() = runBlocking { TestDb().use { db ->
        // Given
        db.developingRun()
        val clock = PrAutoFixTestClock(T0)
        val developer = FakeDeveloper()
        val github = FakeGitHub(checkRuns = listOf(failedCheck(clock.instant())))
        val worker = PrAutoFixWorker(github, developer, db.runs, PrAutoFixConfig(ciFailureDelay = Duration.ofMinutes(10)), clock)

        // When: 9 minutes 59 seconds after the failure
        clock.advance(Duration.ofMinutes(9).plusSeconds(59))
        val early = worker.tick()

        // Then
        assertEquals(0, early.fixesAttempted)
        assertEquals(0, developer.proposeCount)

        // When: the delay has elapsed
        clock.advance(Duration.ofSeconds(1))
        val due = worker.tick()

        // Then
        assertEquals(1, due.fixesAttempted)
        assertEquals(1, developer.proposeCount)
    } }

    @Test
    fun `a tick processes at most maxPrsPerTick PRs`() = runBlocking { TestDb().use { db ->
        // Given: six PRs, each with a failed CI check
        repeat(6) { db.developingRun() }
        val clock = PrAutoFixTestClock(T0)
        val developer = FakeDeveloper()
        val github = FakeGitHub(checkRuns = listOf(failedCheck(clock.instant())))
        val worker = PrAutoFixWorker(github, developer, db.runs, PrAutoFixConfig(ciFailureDelay = Duration.ZERO, maxPrsPerTick = 5), clock)

        // When
        val pass = worker.tick()

        // Then
        assertEquals(5, pass.prsScanned)
        assertEquals(5, pass.fixesAttempted)
        assertEquals(5, developer.proposeCount)
    } }

    /** Creates a run in DEVELOPING with a PR repository, the state and binding the worker scans. */
    private fun TestDb.developingRun() {
        val run = runs.create("task-${System.nanoTime()}", "test", RunCompletionMode.PR_ONLY)
        forceState(run.runId.value, DevelopmentRunState.DEVELOPING)
        transaction(database) {
            execUpdate("UPDATE development_runs SET pr_repository = ? WHERE run_id = ?", "kigawa/kivra", run.runId.value)
        }
    }

    private fun failedCheck(startedAt: Instant) = CheckRun(
        id = 1L,
        name = "build",
        headSha = SHA,
        status = "completed",
        conclusion = CheckConclusion.FAILURE,
        startedAt = startedAt,
    )

    companion object {
        private val T0: Instant = Instant.parse("2026-12-06T00:00:00Z")
        private const val SHA = "0123456789abcdef0123456789abcdef01234567"
    }
}

/** A settable clock. Time moves only when a test calls [advance]. */
private class PrAutoFixTestClock(private var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
    fun advance(by: Duration) {
        now = now.plus(by)
    }
}

/**
 * Fake GitHubPort. Every branch has the same head, and every PR lookup is empty. A method the worker never calls throws,
 * so an unexpected external call fails the test.
 */
private class FakeGitHub(private val checkRuns: List<CheckRun>) : GitHubPort {
    private val sha = checkRuns.firstOrNull()?.headSha ?: "0".repeat(40)

    override suspend fun getBranch(repo: RepoRef, branch: String): GitHubResult<BranchInfo?> =
        GitHubResult.Success(BranchInfo(repo, branch, sha))

    override suspend fun getCheckRuns(repo: RepoRef, sha: String): GitHubResult<CheckRunsSummary> =
        GitHubResult.Success(CheckRunsSummary(sha, checkRuns, checkRuns.size, complete = true))

    override suspend fun findPullRequestsByHead(repo: RepoRef, headBranch: String): GitHubResult<List<PullRequest>> =
        GitHubResult.Success(emptyList())

    override suspend fun getReviews(repo: RepoRef, number: Int): GitHubResult<List<Review>> =
        GitHubResult.Success(emptyList())

    override suspend fun createBranch(repo: RepoRef, branch: String, baseSha: String): GitHubResult<BranchInfo> = unused()
    override suspend fun ensureRunBranch(repo: RepoRef, runId: String, baseSha: String): GitHubResult<EnsuredBranch> = unused()
    override suspend fun createPullRequest(repo: RepoRef, request: CreatePullRequest): GitHubResult<PullRequest> = unused()
    override suspend fun getPullRequest(repo: RepoRef, number: Int): GitHubResult<PullRequest> = unused()
    override suspend fun ensurePullRequest(repo: RepoRef, request: CreatePullRequest): GitHubResult<EnsuredPullRequest> = unused()
    override suspend fun getCombinedStatus(repo: RepoRef, sha: String): GitHubResult<CombinedStatus> = unused()
    override suspend fun commitFiles(repo: RepoRef, request: CommitFilesRequest): GitHubResult<CommittedFiles> = unused()
    override suspend fun listTree(repo: RepoRef, ref: String): GitHubResult<RepoTree> = unused()
    override suspend fun readFile(repo: RepoRef, ref: String, path: String, maxBytes: Int): GitHubResult<RepoFileContent?> = unused()
    override suspend fun getPullRequestDiff(repo: RepoRef, number: Int, maxBytes: Int): GitHubResult<String> = unused()
    override suspend fun createPullRequestComment(repo: RepoRef, number: Int, body: String): GitHubResult<Long> = unused()
    override suspend fun createIssue(repo: RepoRef, request: CreateIssue): GitHubResult<Long> = unused()

    private fun unused(): Nothing = error("not used by PrAutoFixWorker")
}
