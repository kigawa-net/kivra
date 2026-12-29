package net.kigawa.kivra.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.InMemoryArtifactStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskRunStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskStore
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.RunStopNotifier
import net.kigawa.kivra.core.hierarchy.RunStopPort
import net.kigawa.kivra.core.hierarchy.StopConfirm
import net.kigawa.kivra.core.hierarchy.StopDispatch
import net.kigawa.kivra.core.hierarchy.StopDispatchPolicy
import net.kigawa.kivra.core.hierarchy.Task
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskRun
import net.kigawa.kivra.core.hierarchy.TaskRunId
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.core.hierarchy.TaskRunStatus
import net.kigawa.kivra.core.hierarchy.TaskStatus

/**
 * exkes 停止連携の呼び出し側 (仕様判断 #6): 停止要求の送信・再試行・通知と停止確認。
 * 状態遷移は [TaskRunManager]、失敗の判定は [StopDispatchPolicy]、送信と観測は [RunStopPort]。
 */
class HierarchyRunStopServiceTest {
    private class FakePort(
        private val dispatches: List<StopDispatch>,
        private val confirms: List<StopConfirm> = listOf(StopConfirm.Running),
    ) : RunStopPort {
        var dispatchCalls = 0
            private set
        var confirmCalls = 0
            private set

        override suspend fun requestStop(run: TaskRun): StopDispatch =
            dispatches.getOrElse(dispatchCalls) { dispatches.last() }.also { dispatchCalls++ }

        override suspend fun confirmStop(run: TaskRun): StopConfirm =
            confirms.getOrElse(confirmCalls) { confirms.last() }.also { confirmCalls++ }
    }

    private class RecordingNotifier : RunStopNotifier {
        val details = mutableListOf<String>()
        override fun notifyStopFailed(run: TaskRun, detail: String) {
            details += detail
        }
    }

    private class Env {
        val tasks = InMemoryTaskStore()
        val runs = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        val sleeps = mutableListOf<Long>()
        val notifier = RecordingNotifier()

        fun service(
            port: RunStopPort,
            policy: StopDispatchPolicy = StopDispatchPolicy(maxAttempts = 3),
        ) = HierarchyRunStopService(
            runs = runs,
            port = port,
            notifier = notifier,
            policy = policy,
            backoffSeconds = listOf(1L, 5L),
            sleep = { seconds -> sleeps += seconds },
        )

        fun runningRun(id: String = "t"): TaskRunId {
            tasks.put(
                Task(
                    id = TaskId(id), orderId = OrderId("o"), parentId = null,
                    title = id, description = "", execPerms = emptySet(),
                    revision = 0, status = TaskStatus.PENDING,
                ),
            )
            return runs.start(TaskId(id))!!.id
        }
    }

    @Test
    fun `a stop request transitions and asks the executor once`() = kotlinx.coroutines.runBlocking {
        val e = Env()
        val runId = e.runningRun()
        val port = FakePort(listOf(StopDispatch.Accepted))
        val service = e.service(port)

        assertEquals(Decision.Allowed, service.requestStop(runId))
        assertEquals(TaskRunStatus.CANCELLING, e.runs.get(runId)?.status, "stop request is not terminal")
        assertEquals(1, port.dispatchCalls, "the executor is asked once")
        assertTrue(e.notifier.details.isEmpty(), "an accepted stop is not a failure")
        assertTrue(e.sleeps.isEmpty(), "no retry without a failure")
    }

    @Test
    fun `unsent failures are retried and then succeed`() = kotlinx.coroutines.runBlocking {
        val e = Env()
        val runId = e.runningRun()
        val port = FakePort(listOf(StopDispatch.Retry, StopDispatch.Accepted))
        val service = e.service(port)

        assertEquals(Decision.Allowed, service.requestStop(runId))
        assertEquals(2, port.dispatchCalls, "an unsent failure may be resent")
        assertEquals(listOf(1L), e.sleeps, "one backoff between the attempts")
        assertTrue(e.notifier.details.isEmpty())
        assertEquals(TaskRunStatus.CANCELLING, e.runs.get(runId)?.status)
    }

    @Test
    fun `retry exhaustion notifies instead of retrying forever`() = kotlinx.coroutines.runBlocking {
        val e = Env()
        val runId = e.runningRun()
        val port = FakePort(listOf(StopDispatch.Retry))
        val service = e.service(port, StopDispatchPolicy(maxAttempts = 3))

        assertEquals(Decision.Allowed, service.requestStop(runId))
        assertEquals(3, port.dispatchCalls, "the retry has a bound")
        assertEquals(listOf(1L, 5L), e.sleeps)
        assertEquals(1, e.notifier.details.size)
        assertTrue(e.notifier.details[0].contains("dispatch=RETRY"), e.notifier.details[0])
        assertEquals(TaskRunStatus.CANCELLING, e.runs.get(runId)?.status, "no terminal state is forced")
    }

    @Test
    fun `an unknown outcome is never resent and is notified`() = kotlinx.coroutines.runBlocking {
        val e = Env()
        val runId = e.runningRun()
        val port = FakePort(listOf(StopDispatch.Unknown), listOf(StopConfirm.Unknown))
        val service = e.service(port)

        assertEquals(Decision.Allowed, service.requestStop(runId))
        assertEquals(1, port.dispatchCalls, "a mutating call with an unknown outcome is never resent (ADR 0005)")
        assertEquals(1, port.confirmCalls, "the outcome is observed instead")
        assertEquals(1, e.notifier.details.size)
        assertTrue(e.notifier.details[0].contains("confirm=UNKNOWN"), e.notifier.details[0])
        assertEquals(TaskRunStatus.CANCELLING, e.runs.get(runId)?.status)
    }

    @Test
    fun `a refusal and a missing capability notify without a resend`() = kotlinx.coroutines.runBlocking {
        val refused = Env()
        val refusedRun = refused.runningRun()
        val refusedPort = FakePort(listOf(StopDispatch.Refused))
        refused.service(refusedPort).requestStop(refusedRun)
        assertEquals(1, refusedPort.dispatchCalls)
        assertEquals(1, refused.notifier.details.size)

        val unsupported = Env()
        val unsupportedRun = unsupported.runningRun()
        val unsupportedPort = FakePort(listOf(StopDispatch.Unsupported))
        unsupported.service(unsupportedPort).requestStop(unsupportedRun)
        assertEquals(1, unsupportedPort.dispatchCalls)
        assertEquals(1, unsupported.notifier.details.size)
        assertTrue(unsupported.notifier.details[0].contains("dispatch=UNSUPPORTED"))
    }

    @Test
    fun `the unlinked default only transitions and stays silent`() = kotlinx.coroutines.runBlocking {
        val e = Env()
        val runId = e.runningRun()

        // 既定の RunStopPort.None (未連携): 何も送らず、通知もしない (連携実装は別途)。
        val service = HierarchyRunStopService(runs = e.runs, notifier = e.notifier, sleep = { e.sleeps += it })
        assertEquals(Decision.Allowed, service.requestStop(runId))
        assertEquals(TaskRunStatus.CANCELLING, e.runs.get(runId)?.status)
        assertTrue(e.notifier.details.isEmpty(), "an unlinked run is not a stop failure")
        assertTrue(e.sleeps.isEmpty(), "nothing is retried")
    }

    @Test
    fun `only the executor's confirmation closes the run`() = kotlinx.coroutines.runBlocking {
        val e = Env()
        val runId = e.runningRun()
        // 1 件目は停止確認済み、2 件目はまだ動いている。
        val port = FakePort(listOf(StopDispatch.Accepted), listOf(StopConfirm.Confirmed, StopConfirm.Running))
        val service = e.service(port)

        // 受付だけでは閉じず、停止確認 (Confirmed) で初めて CANCELLED になる。
        assertEquals(Decision.Allowed, service.requestStop(runId))
        assertEquals(TaskRunStatus.CANCELLED, e.runs.get(runId)?.status, "the confirmation closed it")

        // 二重確認は WRONG_STATUS (終端済み)。
        val again = service.confirmStop(runId)
        assertTrue(again is Decision.Refused && again.reason == Refusal.WRONG_STATUS, "$again")

        // 停止を確認できない Run は CANCELLING のまま (確認前に CANCELLED にしない)。
        val moving = e.runningRun("t2")
        assertEquals(Decision.Allowed, service.requestStop(moving))
        assertEquals(TaskRunStatus.CANCELLING, e.runs.get(moving)?.status)
    }

    @Test
    fun `confirm stop needs a cancelling run and an existing one`() = kotlinx.coroutines.runBlocking {
        val e = Env()
        val service = e.service(FakePort(listOf(StopDispatch.Accepted), listOf(StopConfirm.Running)))

        val unknown = service.confirmStop(TaskRunId("missing"))
        assertTrue(unknown is Decision.Refused && unknown.reason == Refusal.NOT_FOUND, "$unknown")

        val running = e.runningRun()
        val wrongStatus = service.confirmStop(running)
        assertTrue(wrongStatus is Decision.Refused && wrongStatus.reason == Refusal.WRONG_STATUS, "$wrongStatus")
    }

    @Test
    fun `dispatch stop only speaks to cancelling runs`() = kotlinx.coroutines.runBlocking {
        val e = Env()
        val runId = e.runningRun()
        val port = FakePort(listOf(StopDispatch.Accepted))
        val service = e.service(port)

        // 遷移前 (RUNNING) には送らない: 状態遷移は requestStop の仕事。
        service.dispatchStop(runId)
        assertEquals(0, port.dispatchCalls)
        assertEquals(TaskRunStatus.RUNNING, e.runs.get(runId)?.status)
    }
}
