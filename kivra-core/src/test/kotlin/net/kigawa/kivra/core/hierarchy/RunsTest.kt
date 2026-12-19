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
        revision = 0,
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

    @Test
    fun `task status mirrors the latest run event`() {
        val tasks = InMemoryTaskStore()
        val mgr = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        tasks.put(task("t1"))
        assertEquals(TaskStatus.PENDING, tasks.get(TaskId("t1"))?.status)

        val first = assertNotNull(mgr.start(TaskId("t1")))
        assertEquals(TaskStatus.RUNNING, tasks.get(TaskId("t1"))?.status)
        assertEquals(1, tasks.get(TaskId("t1"))?.revision)
        assertEquals(allowed(), mgr.finish(first.id, TaskRunStatus.SUCCEEDED))
        assertEquals(TaskStatus.COMPLETED, tasks.get(TaskId("t1"))?.status)

        // 再実行すれば再び RUNNING に戻る
        val second = assertNotNull(mgr.start(TaskId("t1")))
        assertEquals(TaskStatus.RUNNING, tasks.get(TaskId("t1"))?.status)
        assertEquals(allowed(), mgr.finish(second.id, TaskRunStatus.FAILED))
        assertEquals(TaskStatus.FAILED, tasks.get(TaskId("t1"))?.status)

        // 停止要求 → 停止確認の順に進む (2026-12-19: 停止要求と停止完了を区別)
        val third = assertNotNull(mgr.start(TaskId("t1")))
        assertEquals(
            refused(Refusal.WRONG_STATUS),
            mgr.finish(third.id, TaskRunStatus.CANCELLED),
            "stop confirmation without a stop request is refused",
        )
        assertEquals(allowed(), mgr.requestStop(third.id))
        assertEquals(TaskRunStatus.CANCELLING, mgr.get(third.id)?.status)
        assertEquals(TaskStatus.RUNNING, tasks.get(TaskId("t1"))?.status, "cancelling is not terminal")
        assertEquals(refused(Refusal.WRONG_STATUS), mgr.requestStop(third.id), "already stopping")
        assertEquals(allowed(), mgr.finish(third.id, TaskRunStatus.CANCELLED), "executor confirms the stop")
        assertEquals(TaskStatus.CANCELLED, tasks.get(TaskId("t1"))?.status)
        assertEquals(refused(Refusal.WRONG_STATUS), mgr.finish(third.id, TaskRunStatus.CANCELLED), "no double finish")
    }
}
