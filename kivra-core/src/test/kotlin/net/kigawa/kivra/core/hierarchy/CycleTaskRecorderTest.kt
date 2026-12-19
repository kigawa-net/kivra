package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CycleTaskRecorderTest {
    private fun recorder(links: CycleTaskLinkStore = InMemoryCycleTaskLinkStore()) = CycleTaskRecorder(
        activities = InMemoryActivityStore(),
        orders = InMemoryOrderStore(),
        tasks = InMemoryTaskStore(),
        runManager = TaskRunManager(InMemoryTaskStore(), InMemoryTaskRunStore(), InMemoryArtifactStore()),
        bindings = InMemoryBindingStore(),
        links = links,
    )

    @Test
    fun `ensure is idempotent and builds the chain`() {
        val r = recorder()
        val first = assertNotNull(r.ensureCycleTask("o1", null, "order one"))
        val second = assertNotNull(r.ensureCycleTask("o1", null, "order one"))
        assertEquals(first, second, "same aggregate task on the second call")
    }

    @Test
    fun `started runs close with success or failure`() {
        val tasks = InMemoryTaskStore()
        val taskRuns = InMemoryTaskRunStore()
        val artifacts = InMemoryArtifactStore()
        val mgr = TaskRunManager(tasks, taskRuns, artifacts)
        val r = CycleTaskRecorder(
            InMemoryActivityStore(), InMemoryOrderStore(), tasks, mgr,
            InMemoryBindingStore(), InMemoryCycleTaskLinkStore(),
        )
        val run = assertNotNull(r.cycleStarted("o1", null, "order one"))
        assertEquals(TaskRunStatus.RUNNING, mgr.get(run)?.status)
        r.cycleEnded("o1", true)
        // A new cycle starts a new run; the old one stays succeeded.
        val run2 = assertNotNull(r.cycleStarted("o1", null, "order one"))
        r.cycleEnded("o1", false)
        assertTrue(run.value != run2.value)
        assertEquals(TaskRunStatus.SUCCEEDED, mgr.get(run)?.status)
        assertEquals(TaskRunStatus.FAILED, mgr.get(run2)?.status)
    }

    @Test
    fun `abandon requests a stop of running runs`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val taskRuns = InMemoryTaskRunStore()
        val artifacts = InMemoryArtifactStore()
        val mgr = TaskRunManager(tasks, taskRuns, artifacts)
        val r = CycleTaskRecorder(activities, orders, tasks, mgr, InMemoryBindingStore(), InMemoryCycleTaskLinkStore())
        val taskId = assertNotNull(r.ensureCycleTask("o1", null, "order one"))
        val run = assertNotNull(mgr.start(taskId))
        r.cycleAbandoned("o1")
        // 停止要求だけを出す。停止完了 (CANCELLED) は exkes の停止確認後 (2026-12-19)。
        assertEquals(TaskRunStatus.CANCELLING, mgr.get(run.id)?.status)
    }

    @Test
    fun `unknown orders and blank ids are no-ops`() {
        val r = recorder()
        r.cycleEnded("missing", true)
        r.cycleAbandoned("missing")
        assertNull(r.ensureCycleTask("", null, "x"))
        assertNull(r.ensureCycleTask("   ", null, "x"))
        assertNull(r.cycleStarted("", null, "x"))
    }

    @Test
    fun `project orders hang under a project activity`() {
        val activities = InMemoryActivityStore()
        val r = CycleTaskRecorder(
            activities, InMemoryOrderStore(), InMemoryTaskStore(),
            TaskRunManager(InMemoryTaskStore(), InMemoryTaskRunStore(), InMemoryArtifactStore()),
            InMemoryBindingStore(), InMemoryCycleTaskLinkStore(),
        )
        // ULID 形の projectId (26文字の Crockford base32)。
        val projectId = "01J" + "0".repeat(23)
        assertNotNull(r.ensureCycleTask("o1", projectId, "order one"))
        assertEquals(listOf(projectId), activities.ofProject(projectId).map { it.projectId })
    }
}
