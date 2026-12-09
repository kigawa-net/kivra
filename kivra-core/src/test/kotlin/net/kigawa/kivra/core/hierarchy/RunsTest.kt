package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RunsTest {
    private fun task(id: String, orderId: String = "o") = Task(
        id = TaskId(id),
        orderId = OrderId(orderId),
        parentId = null,
        title = id,
        description = "",
        execPerms = emptySet(),
        status = TaskStatus.PENDING,
    )

    @Test
    fun `start needs the task and finish needs running`() {
        val tasks = InMemoryTaskStore()
        val mgr = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        tasks.put(task("t1"))

        assertNull(mgr.start(TaskId("missing")), "no run for a missing task")
        val run = assertNotNull(mgr.start(TaskId("t1")))
        assertEquals(TaskRunStatus.RUNNING, run.status)
        assertEquals(listOf(run), mgr.runsOf(TaskId("t1")))

        assertEquals(refused(Refusal.NOT_FOUND), mgr.finish(TaskRunId("missing"), TaskRunStatus.SUCCEEDED))
        assertEquals(allowed(), mgr.finish(run.id, TaskRunStatus.SUCCEEDED))
        assertEquals(TaskRunStatus.SUCCEEDED, mgr.get(run.id)?.status)
        assertEquals(refused(Refusal.WRONG_STATUS), mgr.finish(run.id, TaskRunStatus.FAILED), "no double finish")
    }

    @Test
    fun `artifacts attach to existing runs only`() {
        val tasks = InMemoryTaskStore()
        val mgr = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        tasks.put(task("t1"))
        assertNull(mgr.attachArtifact(TaskRunId("missing"), "out.log"))
        val run = assertNotNull(mgr.start(TaskId("t1")))
        val artifact = assertNotNull(mgr.attachArtifact(run.id, "out.log"))
        assertEquals(listOf(artifact), mgr.artifactsOf(run.id))
        assertTrue(mgr.artifactsOf(TaskRunId("other")).isEmpty())
    }
}
