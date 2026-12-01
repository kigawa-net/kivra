package net.kigawa.kivra.recl

import kotlinx.coroutines.test.runTest
import net.kigawa.kivra.agent.AgentRunOutcome
import net.kigawa.kivra.core.DevelopmentRunState
import net.kigawa.kivra.core.TaskId
import net.kigawa.kivra.core.TaskSnapshot
import net.kigawa.kivra.db.AdjustableClock
import net.kigawa.kivra.memory.FakeMemoryPort
import net.kigawa.kivra.memory.InMemoryWorkingMemory
import net.kigawa.kivra.memory.MemoryErrorKind
import net.kigawa.kivra.memory.MemoryException
import net.kigawa.kivra.memory.MemoryKind
import net.kigawa.kivra.memory.MemoryService
import net.kigawa.kivra.memory.ProviderHealth
import net.kigawa.kivra.memory.ScopeRef
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Terminal run outcomes close the Working Memory and write one episodic summary (design #6 section 5.5 / 6.2). */
class RunCompletionRecorderTest {
    private val clock = AdjustableClock()
    private val scope = ScopeRef.project("t1", "kivra")
    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private val task = TaskSnapshot(
        id = TaskId("fusha:test:1"), title = "Fix the flaky test", description = "retry the poller test",
        assigneeId = "bot", dueDate = null, fields = emptyMap(), nextTaskIds = emptyList(), relatedTaskIds = emptyList(),
        updatedAt = now, fetchedAt = now,
    )
    private val fake = FakeMemoryPort()
    private val service = MemoryService(fake)
    private val workingMemory = InMemoryWorkingMemory(clock)
    private val writer = ReclSummaryWriter(service)
    private val recorder = RunCompletionRecorder(workingMemory, writer, scope)

    private suspend fun seedGoal(runId: String = "run-1") = workingMemory.put(runId, "goal", task.title)

    @Test
    fun `a completed run keeps its working memory for a day and writes an episodic summary`() = runTest {
        seedGoal()
        recorder.record("run-1", task, AgentRunOutcome.Completed(DevelopmentRunState.TESTING), "trace-1")
        assertEquals(1, fake.calls["save"])
        val saved = fake.search(
            net.kigawa.kivra.memory.MemoryQuery("flaky", listOf(scope)),
            accessContext("run-1"),
        ).single()
        assertEquals(MemoryKind.EPISODIC, saved.entry.kind)

        clock.offset = Duration.ofHours(25)
        assertNull(workingMemory.get("run-1", "goal"))
    }

    @Test
    fun `a failed run keeps its working memory for the investigation window`() = runTest {
        seedGoal()
        recorder.record("run-1", task, AgentRunOutcome.Failed("collector rejected the diff", willRetry = false), "trace-1")
        assertEquals(1, fake.calls["save"])
        clock.offset = Duration.ofHours(25)
        assertEquals(task.title, workingMemory.get("run-1", "goal"))
        clock.offset = Duration.ofDays(8)
        assertNull(workingMemory.get("run-1", "goal"))
    }

    @Test
    fun `a non-terminal outcome records nothing`() = runTest {
        seedGoal()
        recorder.record("run-1", task, AgentRunOutcome.Busy, "trace-1")
        recorder.record("run-1", task, AgentRunOutcome.NotAcquired, "trace-1")
        assertEquals(0, fake.calls.getOrDefault("save", 0))
        clock.offset = Duration.ofHours(25)
        assertEquals(task.title, workingMemory.get("run-1", "goal")) // still on the active window
    }

    @Test
    fun `a cancelled run is recorded as cancelled and still closes the working memory`() = runTest {
        seedGoal()
        recorder.record("run-1", task, AgentRunOutcome.Cancelled, "trace-1")
        assertEquals(1, fake.calls["save"])
        clock.offset = Duration.ofHours(25)
        assertNull(workingMemory.get("run-1", "goal"))
    }

    @Test
    fun `a summary that looks like a secret is not written`() = runTest {
        seedGoal()
        recorder.record(
            "run-1", task,
            AgentRunOutcome.Failed("leaked token ghp_abcdefghijklmnopqrstuvwxyz0123456789", willRetry = false),
            "trace-1",
        )
        assertEquals(0, fake.calls.getOrDefault("save", 0))
        clock.offset = Duration.ofHours(25)
        assertEquals(task.title, workingMemory.get("run-1", "goal")) // failure window still open
    }

    @Test
    fun `with recl off the working memory is still closed and nothing is written`() = runTest {
        val offRecorder = RunCompletionRecorder(workingMemory, null, null)
        seedGoal()
        offRecorder.record("run-1", task, AgentRunOutcome.Completed(DevelopmentRunState.TESTING), "trace-1")
        assertEquals(0, fake.calls.getOrDefault("save", 0))
        clock.offset = Duration.ofHours(25)
        assertNull(workingMemory.get("run-1", "goal"))
    }

    @Test
    fun `a recl outage queues the summary and never fails the run`() = runTest {
        fake.failure = MemoryException(MemoryErrorKind.UNAVAILABLE, "down")
        seedGoal()
        recorder.record("run-1", task, AgentRunOutcome.Completed(DevelopmentRunState.TESTING), "trace-1")
        assertTrue(fake.calls["save"]!! >= 1)
    }

    @Test
    fun `a healthy provider is contacted once per completed run`() = runTest {
        fake.healthStatus = ProviderHealth.UP
        recorder.record("run-2", task, AgentRunOutcome.Completed(DevelopmentRunState.TESTING), "trace-2")
        assertEquals(1, fake.calls["save"])
    }

    private fun accessContext(runId: String) = net.kigawa.kivra.memory.AccessContext(
        allowedScopes = setOf(scope), executionId = runId, taskId = task.id.value,
        agentProfile = "orchestrator", traceId = "trace-1", purpose = "test",
    )
}
