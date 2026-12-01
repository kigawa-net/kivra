package net.kigawa.kivra.db

import kotlinx.coroutines.test.runTest
import net.kigawa.kivra.memory.AccessContext
import net.kigawa.kivra.memory.CitationId
import net.kigawa.kivra.memory.HandoffRecord
import net.kigawa.kivra.memory.MemoryErrorKind
import net.kigawa.kivra.memory.MemoryException
import net.kigawa.kivra.memory.MemoryId
import net.kigawa.kivra.memory.ScopeRef
import net.kigawa.kivra.memory.SourceRef
import net.kigawa.kivra.memory.SourceType
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The durable Working Memory (V64): TTL, quotas, secret refusal, purge and the handoff binding. */
class DbWorkingMemoryTest {
    private val clock = AdjustableClock()
    private val scope = ScopeRef.project("t1", "kivra")
    private fun ctx(exec: String = "exec-1", task: String = "task-1") = AccessContext(
        allowedScopes = setOf(scope), executionId = exec, taskId = task, agentProfile = "dev", traceId = "trace-1", purpose = "test",
    )

    private fun TestDb.store(maxKeys: Int = 256, maxBytes: Int = 1024 * 1024, maxValue: Int = 64 * 1024) =
        DbWorkingMemoryStore(
            database, this@DbWorkingMemoryTest.clock,
            maxKeysPerExecution = maxKeys, maxBytesPerExecution = maxBytes, maxValueBytes = maxValue,
        )

    @Test
    fun `values round-trip per execution and never leak across executions`() = runTest {
        TestDb().use { db ->
            val store = db.store()
            store.put("exec-1", "goal", "fix the flaky test")
            assertEquals("fix the flaky test", store.get("exec-1", "goal"))
            assertNull(store.get("exec-2", "goal"))
            assertEquals(listOf("goal"), store.liveKeys("exec-1"))
        }
    }

    @Test
    fun `a value is replaced in place and keeps its expiry`() = runTest {
        TestDb().use { db ->
            val store = db.store()
            store.put("exec-1", "goal", "first")
            store.put("exec-1", "goal", "second")
            assertEquals("second", store.get("exec-1", "goal"))
            assertEquals(1, store.liveKeys("exec-1").size)
        }
    }

    @Test
    fun `finish shortens the window to the retention ttl and purge removes the rows`() = runTest {
        TestDb().use { db ->
            val store = db.store()
            store.put("exec-1", "goal", "done soon")
            store.finish("exec-1", failed = false)
            assertEquals("done soon", store.get("exec-1", "goal"))
            clock.offset = Duration.ofHours(25)
            assertNull(store.get("exec-1", "goal"))
            assertEquals(1, store.purgeExpired())
            assertEquals(0, store.purgeExpired())
        }
    }

    @Test
    fun `a failed run keeps its working memory for the investigation window`() = runTest {
        TestDb().use { db ->
            val store = db.store()
            store.put("exec-1", "goal", "failed run")
            store.finish("exec-1", failed = true)
            clock.offset = Duration.ofHours(25)
            assertEquals("failed run", store.get("exec-1", "goal"))
            clock.offset = Duration.ofDays(8)
            assertNull(store.get("exec-1", "goal"))
        }
    }

    @Test
    fun `quota and secret guards refuse the write and keep the core running`() = runTest {
        TestDb().use { db ->
            val store = db.store(maxKeys = 2, maxBytes = 100, maxValue = 20)
            store.put("exec-1", "a", "x")
            store.put("exec-1", "b", "y")
            assertRejected { store.put("exec-1", "c", "z") }
            assertRejected { store.put("exec-2", "big", "x".repeat(21)) }
            assertRejected { store.put("exec-3", "secret", "token ghp_abcdefghijklmnopqrstuvwxyz0123456789") }
            assertEquals(2, store.liveKeys("exec-1").size)
        }
    }

    @Test
    fun `a handoff round-trips and is readable only by its bound receiver`() = runTest {
        TestDb().use { db ->
            val store = db.store()
            val record = handoff()
            store.putHandoff(record)
            val read = assertNotNull(store.getHandoff(record.handoffId, ctx()))
            assertEquals(record.goal, read.goal)
            assertEquals(record.memoryRefs, read.memoryRefs)
            assertEquals(record.artifactRefs, read.artifactRefs)
            assertNull(store.getHandoff(record.handoffId, ctx(exec = "other-exec")))
            assertNull(store.getHandoff(record.handoffId, ctx(task = "other-task")))
        }
    }

    @Test
    fun `an expired handoff is refused and purged`() = runTest {
        TestDb().use { db ->
            val store = db.store()
            val record = handoff(ttl = Duration.ofHours(1))
            store.putHandoff(record)
            clock.offset = Duration.ofHours(2)
            assertNull(store.getHandoff(record.handoffId, ctx()))
            assertEquals(1, store.purgeExpired())
        }
    }

    @Test
    fun `a handoff with a secret is refused`() = runTest {
        TestDb().use { db ->
            val store = db.store()
            assertRejected { store.putHandoff(handoff().copy(doneSummary = "key AKIAIOSFODNN7EXAMPLE")) }
        }
    }

    private fun handoff(ttl: Duration = Duration.ofHours(1)) = HandoffRecord(
        handoffId = "handoff-1",
        fromExecutionId = "exec-0",
        toExecutionId = "exec-1",
        taskId = "task-1",
        createdAt = Instant.now(clock),
        ttl = ttl,
        goal = "finish the memory work",
        doneSummary = "assembler and pinned wiring are merged",
        openQuestions = listOf("do we need the durable outbox?"),
        artifactRefs = listOf(SourceRef(SourceType.GITHUB_PR, "https://github.com/kigawa-net/kivra/pull/607", "607", Instant.now(clock))),
        memoryRefs = listOf(CitationId.of(MemoryId("mem-1"), 2)),
        constraints = listOf("do not touch the migrations"),
        checkpointRef = "checkpoint-1",
    )

    private suspend fun assertRejected(block: suspend () -> Unit) {
        val e = assertFailsWith<MemoryException> { block() }
        assertEquals(MemoryErrorKind.REJECTED, e.kind)
        assertTrue(!e.message.isNullOrBlank())
    }
}
