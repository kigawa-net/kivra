package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * exkes 停止連携の port (仕様判断 #6、2026-12-19) の契約:失敗の区分と再試行・通知の判定。
 * 状態機械は [TaskRunManager] が担い、この port は実行者への指示と観測だけを担う。
 */
class RunStopTest {
    private fun task(id: String) = Task(
        id = TaskId(id),
        orderId = OrderId("o"),
        parentId = null,
        title = id,
        description = "",
        execPerms = emptySet(),
        revision = 0,
        status = TaskStatus.PENDING,
    )

    @Test
    fun `only unsent failures are retried and the retry has a bound`() {
        val policy = StopDispatchPolicy(maxAttempts = 3)
        // 未送信の失敗だけを再送する (ADR 0005 Transient)。上限を超えたら通知。
        assertEquals(StopAction.Retry, policy.next(1, StopDispatch.Retry))
        assertEquals(StopAction.Retry, policy.next(2, StopDispatch.Retry))
        assertEquals(StopAction.Notify, policy.next(3, StopDispatch.Retry))
        assertEquals(StopAction.Notify, policy.next(4, StopDispatch.Retry))
        // 送信済みで結果不明は自動で再送せず、観測で確定を待つ (ADR 0005 Unknown)。
        assertEquals(StopAction.Observe, policy.next(1, StopDispatch.Unknown))
        // 受付済みも観測へ。404 (権威的) は確認経路へ。
        assertEquals(StopAction.Observe, policy.next(1, StopDispatch.Accepted))
        assertEquals(StopAction.Confirm, policy.next(1, StopDispatch.Absent))
        // 拒否・対応なしは再試行しても同じなので即時通知。
        assertEquals(StopAction.Notify, policy.next(1, StopDispatch.Refused))
        assertEquals(StopAction.Notify, policy.next(1, StopDispatch.Unsupported))
        // 未連携は何もしない (状態は CANCELLING のまま)。
        assertEquals(StopAction.Ignore, policy.next(1, StopDispatch.NotLinked))
    }

    @Test
    fun `the retry bound must be positive`() {
        val failed = runCatching { StopDispatchPolicy(maxAttempts = 0) }
        assertTrue(failed.isFailure, "maxAttempts must be >= 1")
    }

    @Test
    fun `the none port sends nothing and cannot confirm`() = kotlinx.coroutines.runBlocking {
        // 未連携 (既定): 送信は NotLinked、観測は Unknown。CANCELLED にはしない。
        val run = TaskRun(
            id = TaskRunId("r"),
            taskId = TaskId("t"),
            status = TaskRunStatus.CANCELLING,
            createdAt = java.time.Instant.parse("2026-12-19T00:00:00Z"),
        )
        assertEquals(StopDispatch.NotLinked, RunStopPort.None.requestStop(run))
        assertEquals(StopConfirm.Unknown, RunStopPort.None.confirmStop(run))
    }

    @Test
    fun `dispatch kinds are machine readable`() {
        // journal / 通知に載せる値は機械値だけ (メッセージ本文は含めない)。
        assertEquals("RETRY", StopDispatch.Retry.kindCode())
        assertEquals("UNKNOWN", StopDispatch.Unknown.kindCode())
        assertEquals("NOT_LINKED", StopDispatch.NotLinked.kindCode())
        assertEquals("UNSUPPORTED", StopDispatch.Unsupported.kindCode())
        assertEquals("ABSENT", StopDispatch.Absent.kindCode())
        assertEquals("REFUSED", StopDispatch.Refused.kindCode())
        assertEquals("ACCEPTED", StopDispatch.Accepted.kindCode())
    }
}
