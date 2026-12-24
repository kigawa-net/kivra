package net.kigawa.kivra.hierarchy

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.InMemoryArtifactStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskRunStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskStore
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.StopConfirm
import net.kigawa.kivra.core.hierarchy.StopDispatch
import net.kigawa.kivra.core.hierarchy.Task
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskRun
import net.kigawa.kivra.core.hierarchy.TaskRunId
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.core.hierarchy.TaskRunStatus
import net.kigawa.kivra.core.hierarchy.TaskStatus
import net.kigawa.kivra.exkes.ExecutionPort
import net.kigawa.kivra.exkes.FakeExecutionPort
import net.kigawa.kivra.exkes.KivraNaming
import net.kigawa.kivra.exkes.PortResult
import net.kigawa.kivra.exkes.Runtime
import net.kigawa.kivra.exkes.RuntimeId
import net.kigawa.kivra.exkes.RuntimeSpec
import net.kigawa.kivra.exkes.RuntimeState
import net.kigawa.kivra.exkes.Workspace
import net.kigawa.kivra.exkes.WorkspaceId
import net.kigawa.kivra.exkes.WorkspaceSpec
import net.kigawa.kivra.exkes.WorkspaceState
import net.kigawa.kivra.exkes.getOrNull

/**
 * exkes 停止連携の実アダプタ (仕様判断 #6)。`kivra-run-<runId>` の Workspace / Runtime を
 * FakeExecutionPort で作り、停止要求と停止確認の写像を確かめる。
 */
class ExkesRunStopPortTest {
    private val runId = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
    private val workspaceName = KivraNaming.workspaceName(runId)

    private fun run(id: String = runId) =
        TaskRun(TaskRunId(id), TaskId("t"), TaskRunStatus.CANCELLING, Instant.now())

    private suspend fun FakeExecutionPort.workspaceWithRuntime(state: RuntimeState): Pair<WorkspaceId, RuntimeId> {
        val ws = (createWorkspace(WorkspaceSpec(workspaceName)) as PortResult.Ok).value
        setWorkspaceState(ws.id, WorkspaceState.READY)
        val rt = (createRuntime(ws.id, RuntimeSpec("template")) as PortResult.Ok).value
        setRuntimeState(rt.id, state)
        return ws.id to rt.id
    }

    @Test
    fun `a missing workspace is absent and confirmed`() = runBlocking {
        val fake = FakeExecutionPort()
        val port = ExkesRunStopPort(fake)
        assertEquals(StopDispatch.Absent, port.requestStop(run()))
        assertEquals(StopConfirm.Confirmed, port.confirmStop(run()))
    }

    @Test
    fun `a running runtime is stopped and only confirmed after it stops`() = runBlocking {
        val fake = FakeExecutionPort()
        val (_, runtimeId) = fake.workspaceWithRuntime(RuntimeState.RUNNING)
        val port = ExkesRunStopPort(fake)

        assertEquals(StopDispatch.Accepted, port.requestStop(run()))
        assertEquals(RuntimeState.STOPPING, fake.getRuntime(runtimeId).getOrNull()?.state)
        assertEquals(StopConfirm.Running, port.confirmStop(run()), "STOPPING is not confirmed yet")

        fake.setRuntimeState(runtimeId, RuntimeState.STOPPED)
        assertEquals(StopConfirm.Confirmed, port.confirmStop(run()))
    }

    @Test
    fun `a workspace without live runtimes is stopped and confirmed`() = runBlocking {
        val fake = FakeExecutionPort()
        val (_, runtimeId) = fake.workspaceWithRuntime(RuntimeState.STOPPED)
        val port = ExkesRunStopPort(fake)
        assertEquals(StopDispatch.Accepted, port.requestStop(run()))
        assertEquals(StopConfirm.Confirmed, port.confirmStop(run()))
        assertEquals(RuntimeState.STOPPED, fake.getRuntime(runtimeId).getOrNull()?.state, "a stopped runtime is not stopped again")
    }

    @Test
    fun `a lost stop response is unknown and never resent`() = runBlocking {
        val fake = FakeExecutionPort()
        val (_, runtimeId) = fake.workspaceWithRuntime(RuntimeState.RUNNING)
        fake.injectUnknown("stopRuntime", afterEffect = false)
        var stopCalls = 0
        val port = ExkesRunStopPort(object : ExecutionPort by fake {
            override suspend fun stopRuntime(id: RuntimeId): PortResult<Runtime> {
                stopCalls++
                return fake.stopRuntime(id)
            }
        })

        assertEquals(StopDispatch.Unknown, port.requestStop(run()))
        assertEquals(1, stopCalls, "an unknown outcome is never resent automatically")
        assertEquals(RuntimeState.RUNNING, fake.getRuntime(runtimeId).getOrNull()?.state)
        assertEquals(StopConfirm.Running, port.confirmStop(run()), "still running while the outcome is unknown")
    }

    @Test
    fun `an unsent failure is retryable and definite failures are mapped`() = runBlocking {
        val fake = FakeExecutionPort()
        fake.workspaceWithRuntime(RuntimeState.RUNNING)
        fun portWith(stop: PortResult<Runtime>) = ExkesRunStopPort(object : ExecutionPort by fake {
            override suspend fun stopRuntime(id: RuntimeId): PortResult<Runtime> = stop
        })

        assertEquals(StopDispatch.Retry, portWith(PortResult.Transient("connect refused")).requestStop(run()))
        assertEquals(StopDispatch.Refused, portWith(PortResult.Rejected(400, "VALIDATION_ERROR", "bad")).requestStop(run()))
        assertEquals(StopDispatch.Unsupported, portWith(PortResult.Unsupported("stopRuntime")).requestStop(run()))
        assertEquals(StopDispatch.Unknown, portWith(PortResult.Unknown("500")).requestStop(run()))
    }

    @Test
    fun `an unreadable state confirms nothing`() = runBlocking {
        val fake = FakeExecutionPort()
        val port = ExkesRunStopPort(object : ExecutionPort by fake {
            override suspend fun findWorkspaceByName(name: String): PortResult<Workspace?> =
                PortResult.Retryable("503")
        })
        assertEquals(StopDispatch.Retry, port.requestStop(run()))
        assertEquals(StopConfirm.Unknown, port.confirmStop(run()))
    }

    @Test
    fun `the service cancels only after the executor confirms the stop`() = runBlocking {
        val tasks = InMemoryTaskStore()
        tasks.put(
            Task(
                id = TaskId("t"), orderId = OrderId("o"), parentId = null,
                title = "t", description = "", execPerms = emptySet(),
                revision = 0, status = TaskStatus.PENDING,
            ),
        )
        val runs = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        val started = runs.start(TaskId("t"))!!
        val fake = FakeExecutionPort()
        val ws = (fake.createWorkspace(WorkspaceSpec(KivraNaming.workspaceName(started.id.value))) as PortResult.Ok).value
        fake.setWorkspaceState(ws.id, WorkspaceState.READY)
        val rt = (fake.createRuntime(ws.id, RuntimeSpec("template")) as PortResult.Ok).value
        fake.setRuntimeState(rt.id, RuntimeState.RUNNING)
        val service = HierarchyRunStopService(runs, port = ExkesRunStopPort(fake))

        assertEquals(Decision.Allowed, service.requestStop(started.id))
        assertEquals(TaskRunStatus.CANCELLING, runs.get(started.id)?.status)
        assertEquals(RuntimeState.STOPPING, fake.getRuntime(rt.id).getOrNull()?.state)
        // 停止確認前は CANCELLED にしない。
        service.confirmStop(started.id)
        assertEquals(TaskRunStatus.CANCELLING, runs.get(started.id)?.status)
        fake.setRuntimeState(rt.id, RuntimeState.STOPPED)
        service.confirmStop(started.id)
        assertEquals(TaskRunStatus.CANCELLED, runs.get(started.id)?.status)
    }
}
