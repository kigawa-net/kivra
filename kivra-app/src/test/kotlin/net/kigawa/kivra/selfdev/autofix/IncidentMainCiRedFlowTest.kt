package net.kigawa.kivra.selfdev.autofix

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import net.kigawa.kivra.core.autopilot.TaskState
import net.kigawa.kivra.db.SelfDevAutopilotControlRepository
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.db.execQuery
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.selfdev.FakeGitHub
import net.kigawa.kivra.selfdev.incident.DbIncidentSource
import net.kigawa.kivra.selfdev.incident.DbIncidentStore
import net.kigawa.kivra.selfdev.incident.IncidentIssueSettings
import net.kigawa.kivra.selfdev.incident.IncidentIssueWatch
import net.kigawa.kivra.selfdev.postmerge.DbPostMergeWatchStore
import net.kigawa.kivra.selfdev.postmerge.PostMergeWatch
import org.jetbrains.exposed.sql.transactions.transaction

private val REPO = RepoRef("kigawa-net", "kivra")
private val NOW: Instant = Instant.parse("2026-12-01T00:00:00Z")

private class FixedClock(var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
}

/** Submits one plan root per fingerprint; the test never ends them, so one flow is enough. */
private class OneTask : IncidentTasks {
    val titles = ArrayList<String>()
    val bodies = ArrayList<String>()
    override fun submit(fingerprint: String, title: String, body: String): String? {
        titles += title
        bodies += body
        return "ROOT0000000000000000000001".take(26)
    }
    override fun rootState(taskId: String): TaskState = TaskState.PENDING_APPROVAL
}

/**
 * The whole loop of ADR 0030 with the real components and fakes only at the edges: a red main row (written by the post-merge watch), the
 * incident detector filing one MAIN_CI_RED issue, and the fix watch turning that issue into one self-development task.
 */
class IncidentMainCiRedFlowTest {

    @Test
    fun `a red main becomes one incident and one fix task`() = TestDb().use { db ->
        val clock = FixedClock(NOW)
        val sha = "e".repeat(40)
        val watchStore = DbPostMergeWatchStore(db.database)
        watchStore.record("run-red", "kigawa-net/kivra", 42, sha, NOW, NOW.plusSeconds(3600))
        watchStore.settle("run-red", PostMergeWatch.STATE_RED, NOW, PostMergeWatch.REASON_MAIN_CI_RED)

        // The detector: one issue, with the fixed code and the count only.
        val github = FakeGitHub(REPO)
        val issueWatch = IncidentIssueWatch(
            settings = IncidentIssueSettings(enabled = true, maxPerHour = 5, minFailedRuns = 3, windowHours = 24),
            store = DbIncidentStore(db.database, clock),
            source = DbIncidentSource(db.database, SelfDevAutopilotControlRepository(db.database)),
            github = github,
            repo = REPO,
            clock = clock,
        )
        val opened = runBlocking { issueWatch.tick() }
        assertEquals(1, opened)
        val (title, body) = github.issues.single()
        assertTrue(title.contains("MAIN_CI_RED"), title)
        assertTrue(body.contains("code: MAIN_CI_RED"), body)
        assertTrue(!body.contains(sha), "the issue carries no SHA")

        // The row is claimed and opened, which is what the fix watch reads.
        val claimed = transaction(db.database) {
            execQuery("SELECT incident_code, state FROM selfdev_incident_issues") { it.getString(1) to it.getString(2) }.single()
        }
        assertEquals("MAIN_CI_RED" to "OPENED", claimed)

        // The fix watch: one self-development task with fixed text.
        val tasks = OneTask()
        val fixWatch = IncidentFixWatch(
            IncidentFixSettings(enabled = true), DbIncidentFixStore(db.database, clock), tasks, clock,
        )
        runBlocking { fixWatch.tick() }
        assertEquals(1, tasks.titles.size)
        assertEquals("[kivra-incident] MAIN_CI_RED MAIN_CI_RED", tasks.titles.single())
        assertTrue(tasks.bodies.single().contains("incident: MAIN_CI_RED"))
        // The fix task names the merge commit so the agent can look at it; the issue still carries no SHA.
        assertTrue(tasks.bodies.single().contains("- merge commit: $sha"), tasks.bodies.single())
    }

    @Test
    fun `a green main files nothing and starts no fix`() = TestDb().use { db ->
        val clock = FixedClock(NOW)
        val watchStore = DbPostMergeWatchStore(db.database)
        watchStore.record("run-green", "kigawa-net/kivra", 43, "f".repeat(40), NOW, NOW.plusSeconds(3600))
        watchStore.settle("run-green", PostMergeWatch.STATE_GREEN, NOW)

        val github = FakeGitHub(REPO)
        val issueWatch = IncidentIssueWatch(
            settings = IncidentIssueSettings(enabled = true, maxPerHour = 5, minFailedRuns = 3, windowHours = 24),
            store = DbIncidentStore(db.database, clock),
            source = DbIncidentSource(db.database, SelfDevAutopilotControlRepository(db.database)),
            github = github,
            repo = REPO,
            clock = clock,
        )
        assertEquals(0, runBlocking { issueWatch.tick() })
        assertTrue(github.issues.isEmpty())

        val tasks = OneTask()
        val fixWatch = IncidentFixWatch(IncidentFixSettings(enabled = true), DbIncidentFixStore(db.database, clock), tasks, clock)
        runBlocking { fixWatch.tick() }
        assertTrue(tasks.titles.isEmpty())
    }
}
