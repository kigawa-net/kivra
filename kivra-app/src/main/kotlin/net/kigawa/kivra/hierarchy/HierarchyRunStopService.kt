package net.kigawa.kivra.hierarchy

import kotlinx.coroutines.delay
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.RunStopNotifier
import net.kigawa.kivra.core.hierarchy.RunStopPort
import net.kigawa.kivra.core.hierarchy.StopAction
import net.kigawa.kivra.core.hierarchy.StopConfirm
import net.kigawa.kivra.core.hierarchy.StopDispatch
import net.kigawa.kivra.core.hierarchy.StopDispatchPolicy
import net.kigawa.kivra.core.hierarchy.TaskRun
import net.kigawa.kivra.core.hierarchy.TaskRunId
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.core.hierarchy.TaskRunStatus
import net.kigawa.kivra.core.hierarchy.allowed
import net.kigawa.kivra.core.hierarchy.kindCode
import net.kigawa.kivra.core.hierarchy.refused
import org.slf4j.LoggerFactory

/**
 * 停止要求の送信・再試行・通知と停止確認 (exkes 停止連携の呼び出し側、仕様判断 #6)。
 *
 * 状態遷移 (`RUNNING → CANCELLING`、停止確認での `CANCELLED`) は [TaskRunManager] が担い、
 * このサービスは [RunStopPort] の呼び出しと失敗の扱い (再試行と通知) だけを持つ。
 * 失敗の区分と再試行の可否は [StopDispatchPolicy] (ADR 0005 に準拠) が決める。
 *
 * 既定の [RunStopPort.None] では未連携として扱い、状態遷移のみ行って何も送らない
 * (連携実装は別途)。その場合 CANCELLED は実行者自身の `finish` を待つ。
 */
class HierarchyRunStopService(
    private val runs: TaskRunManager,
    private val port: RunStopPort = RunStopPort.None,
    private val notifier: RunStopNotifier = RunStopNotifier { run, detail ->
        log.warn("hierarchy run stop failed id=${run.id.value} taskId=${run.taskId.value} $detail")
    },
    private val policy: StopDispatchPolicy = StopDispatchPolicy(),
    /** 再試行の待機秒。既定は 1 秒後・5 秒後。テストは注入して即時化する。 */
    private val backoffSeconds: List<Long> = listOf(1L, 5L),
    private val sleep: suspend (Long) -> Unit = { seconds -> delay(seconds * 1000) },
) {
    /**
     * 停止要求: `RUNNING → CANCELLING` に遷移させてから実行者へ指示を送る (再試行・通知つき)。
     * 遷移できなかった Run (終端済み・CANCELLING 中など) には何も送らない。
     */
    suspend fun requestStop(runId: TaskRunId): Decision {
        val decision = runs.requestStop(runId)
        if (decision !is Decision.Allowed) return decision
        val run = runs.get(runId) ?: return decision
        dispatch(run, attempt = 1)
        return decision
    }

    /**
     * 既に `CANCELLING` になっている Run へ指示を送る。失効時の巻き戻し ([RevocationService] 相当) など、
     * 状態遷移が別経路で済んでいる場合に使う。CANCELLING 以外では何もしない。
     */
    suspend fun dispatchStop(runId: TaskRunId) {
        val run = runs.get(runId) ?: return
        if (run.status != TaskRunStatus.CANCELLING) return
        dispatch(run, attempt = 1)
    }

    /**
     * 停止の確認: 実行者が停止を確認した ([StopConfirm.Confirmed]) ときだけ `CANCELLING → CANCELLED` にする。
     * 確認できないときは CANCELLING のまま (確認前に CANCELLED にしない)。
     */
    suspend fun confirmStop(runId: TaskRunId): Decision {
        val run = runs.get(runId) ?: return refused(Refusal.NOT_FOUND)
        if (run.status != TaskRunStatus.CANCELLING) return refused(Refusal.WRONG_STATUS)
        return confirm(run)
    }

    private suspend fun dispatch(run: TaskRun, attempt: Int) {
        val result = port.requestStop(run)
        when (policy.next(attempt, result)) {
            StopAction.Retry -> {
                sleep(backoffSeconds.getOrElse(attempt - 1) { backoffSeconds.last() })
                dispatch(run, attempt + 1)
            }
            // 送信結果の観測と停止対象なしは、同じ確認経路で確定を待つ。
            StopAction.Observe, StopAction.Confirm -> confirm(run)
            StopAction.Notify -> notifier.notifyStopFailed(run, "dispatch=${result.kindCode()} attempt=$attempt")
            StopAction.Ignore -> Unit
        }
    }

    private suspend fun confirm(run: TaskRun): Decision = when (port.confirmStop(run)) {
        StopConfirm.Confirmed -> runs.finish(run.id, TaskRunStatus.CANCELLED)
        StopConfirm.Running -> allowed()
        StopConfirm.Unknown -> {
            notifier.notifyStopFailed(run, "confirm=UNKNOWN")
            allowed()
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(HierarchyRunStopService::class.java)
    }
}
