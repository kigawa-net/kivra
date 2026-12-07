package net.kigawa.kivra.agent

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import net.kigawa.kivra.core.DevelopmentRunState
import net.kigawa.kivra.core.RunCompletionMode
import net.kigawa.kivra.core.RunId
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
 * PrAutoFixWorker tests. The GitHub and developer ports are fakes; the run table is the test DB.
 * Nothing calls Harbor, Forgejo or an LLM.
 */
class PrAutoFixWorkerTest {

    @Test
    fun `tick scans at most maxPrsPerTick PRs`() = TestDb().use { db ->
        repeat(7) { db.seedPrRun() }
        val github = FakePrGitHub(checkRuns = listOf(failedCheck(NOW.minus(Duration.ofHours(1)))))
        val developer = FakeDeveloper()
        val worker = PrAutoFixWorker(github, developer, db.runs, PrAutoFixConfig(maxPrsPerTick = 5), FIXED_CLOCK)

        val pass = runBlocking { worker.tick() }

        assertEquals(5, pass.prsScanned)
        assertEquals(5, pass.fixesAttempted)
        assertEquals(5, developer.proposeCount)
        assertEquals(5, github.getBranchCalls)
    }

    @Test
    @Ignore("PrAutoFixWorker has no per-PR attempt counter yet: maxAttemptsPerPr is only logged")
    fun `a PR that reached maxAttemptsPerPr is not auto-fixed again`() = TestDb().use { db ->
        val config = PrAutoFixConfig()
        db.seedPrRun()
        val developer = FakeDeveloper()
        val github = FakePrGitHub(checkRuns = listOf(failedCheck(NOW.minus(Duration.ofHours(1)))))
        val worker = PrAutoFixWorker(github, developer, db.runs, config, FIXED_CLOCK)

        runBlocking { repeat(config.maxAttemptsPerPr + 2) { worker.tick() } }

        assertEquals(config.maxAttemptsPerPr, developer.proposeCount)
    }

    @Test
    @Ignore("PrAutoFixWorker does not apply ciFailureDelay yet: the CI failure start time is never read")
    fun `a CI failure younger than ciFailureDelay is not auto-fixed`() = TestDb().use { db ->
        db.seedPrRun()
        val developer = FakeDeveloper()
        val startedNineMinutesAgo = NOW.minus(Duration.ofMinutes(9))
        val github = FakePrGitHub(checkRuns = listOf(failedCheck(startedNineMinutesAgo)))
        val worker = PrAutoFixWorker(github, developer, db.runs, PrAutoFixConfig(), FIXED_CLOCK)

        val pass = runBlocking { worker.tick() }

        assertEquals(0, pass.fixesAttempted)
        assertEquals(0, developer.proposeCount)
    }

    /** A run in DEVELOPING with a PR bound to [REPO]. */
    private fun TestDb.seedPrRun(): RunId {
        val run = runs.create("task-${System.nanoTime()}", "test", RunCompletionMode.RELEASE)
        transaction(database) {
            execUpdate(
                "UPDATE development_runs SET state = ?, pr_repository = ? WHERE run_id = ?",
                DevelopmentRunState.DEVELOPING.name, REPO_FULL_NAME, run.runId.value,
            )
        }
        return run.runId
    }

    private fun failedCheck(startedAt: Instant) = CheckRun(
        id = 1L,
        name = "build",
        headSha = HEAD_SHA,
        status = "completed",
        conclusion = CheckConclusion.FAILURE,
        startedAt = startedAt,
    )

    /** Fake GitHubPort. Only the calls the worker makes are answered; the rest fail the test if reached. */
    private class FakePrGitHub(private val checkRuns: List<CheckRun> = emptyList()) : GitHubPort {
        var getBranchCalls = 0

        override suspend fun getBranch(repo: RepoRef, branch: String): GitHubResult<BranchInfo?> {
            getBranchCalls++
            return GitHubResult.Success(BranchInfo(repo, branch, HEAD_SHA))
        }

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

        private fun unused(): Nothing = error("not called by PrAutoFixWorker")
    }

    private companion object {
        const val REPO_FULL_NAME = "kivra/app"
        const val HEAD_SHA = "0123456789abcdef0123456789abcdef01234567"
        val NOW: Instant = Instant.parse("2026-12-06T10:00:00Z")
        val FIXED_CLOCK: Clock = Clock.fixed(NOW, ZoneOffset.UTC)
    }
}
