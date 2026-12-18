package net.kigawa.kivra.selfdev

import java.time.Clock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import net.kigawa.kivra.core.autopilot.TaskState
import net.kigawa.kivra.db.DevelopmentRun
import net.kigawa.kivra.db.DevelopmentRunRepository
import net.kigawa.kivra.db.PlanCommit
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.SelfDevOperatorRepository
import net.kigawa.kivra.db.SelfDevSubmitResult
import net.kigawa.kivra.db.TaskSubmitResult
import net.kigawa.kivra.db.TaskTransition
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.db.execUpdate
import org.jetbrains.exposed.sql.transactions.transaction

/**
 * The write path of the project scope (ADR 0022, PR-C): a new entity takes its project from its creator or its parent, and a dependency
 * may not cross a project. On H2 with the real repositories.
 */
class ProjectScopeWriteTest {
    private val clock: Clock = Clock.systemUTC()

    private fun TestDb.project(name: String): String = ProjectRepository(database, clock).create(name, null).projectId

    /** A raw write for a fixture the repositories do not offer (a dependency set by hand, a state set for the test). */
    private fun TestDb.exec(sql: String, vararg params: Any?) {
        transaction(database) { execUpdate(sql, *params) }
    }

    @Test
    fun `an operator's task keeps its project, a replay under another project is a conflict, and the Run takes the task's project`() {
        TestDb().use { db ->
            val project = db.project("P1")
            val other = db.project("P2")
            val ops = SelfDevOperatorRepository(db.database)
            val task = assertIs<SelfDevSubmitResult.Created>(
                ops.submitTask("operator", "goal-1", "Title", null, "kigawa-net/kivra", project),
            ).task
            assertEquals(project, task.projectId)
            assertIs<SelfDevSubmitResult.KeyConflict>(ops.submitTask("operator", "goal-1", "Title", null, "kigawa-net/kivra", other))
            assertIs<SelfDevSubmitResult.Replayed>(ops.submitTask("operator", "goal-1", "Title", null, "kigawa-net/kivra", project))

            val runs: DevelopmentRunRepository = db.runs
            val run: DevelopmentRun = assertIs<TaskSubmitResult.Created>(
                runs.submitTask("operator", "run-1", "Title", selfDev = true, maxActiveSelfDev = null, body = null, projectId = project),
            ).run
            assertEquals(project, run.projectId)
            assertIs<TaskSubmitResult.ConflictingTitle>(
                runs.submitTask("operator", "run-1", "Title", selfDev = true, maxActiveSelfDev = null, body = null, projectId = other),
            )
        }
    }

    @Test
    fun `a task whose dependency is in another project is refused, and one in the same project is not`() {
        TestDb().use { db ->
            val p1 = db.project("P1")
            val p2 = db.project("P2")
            val ops = SelfDevOperatorRepository(db.database)
            fun submit(key: String, project: String?): String =
                assertIs<SelfDevSubmitResult.Created>(ops.submitTask("operator", key, "T-$key", null, "kigawa-net/kivra", project)).task.taskId

            // A completed dependency in P1, and a dependent task that is queued.
            val dep1 = submit("dep1", p1)
            db.exec("UPDATE selfdev_tasks SET state = 'COMPLETED' WHERE task_id = ?", dep1)
            fun queued(key: String, project: String?, deps: List<String>): String {
                val id = submit(key, project)
                db.exec("UPDATE selfdev_tasks SET state = 'QUEUED', dependencies = ? WHERE task_id = ?", "[" + deps.joinToString { "\"$it\"" } + "]", id)
                return id
            }

            val crossProject = queued("cross", p2, listOf(dep1))
            val sameProject = queued("same", p1, listOf(dep1))
            assertIs<TaskTransition.Refused>(ops.beginSubmission(crossProject, ops.task(crossProject)!!.version))
            assertIs<TaskTransition.Moved>(ops.beginSubmission(sameProject, ops.task(sameProject)!!.version))
        }
    }
}
