package net.kigawa.kivra.hierarchy

import net.kigawa.kivra.core.hierarchy.RunStopPort
import net.kigawa.kivra.core.hierarchy.StopConfirm
import net.kigawa.kivra.core.hierarchy.StopDispatch
import net.kigawa.kivra.core.hierarchy.TaskRun
import net.kigawa.kivra.exkes.ExecutionPort
import net.kigawa.kivra.exkes.KivraNaming
import net.kigawa.kivra.exkes.PortResult
import net.kigawa.kivra.exkes.RuntimeState
import net.kigawa.kivra.exkes.WorkspaceState

/**
 * exkes 停止連携の実アダプタ (docs/design/18「exkes 停止連携 (port)」、仕様判断 #6)。
 *
 * 階層 Run ([TaskRun]) の実行者側の資源は、既存の Run と同じ命名規約
 * ([KivraNaming.workspaceName]: `kivra-run-<runId>`) の Workspace と Runtime で表される。
 * 停止要求は Workspace を名前で引き、生きている Runtime を `stopRuntime` する (冪等)。
 * 停止確認は Workspace / Runtime の状態を観測し、生きている Runtime が 1 つも無いときだけ
 * [StopConfirm.Confirmed] を返す (確認前に CANCELLED にしない)。
 *
 * 失敗は ADR 0005 に合わせて [PortResult] から写像する: 未送信 ([PortResult.Transient]) だけ再送可、
 * 送信済みで結果不明 ([PortResult.Unknown] / [PortResult.IdentityMismatch]) は自動再送しない。
 */
class ExkesRunStopPort(
    private val port: ExecutionPort,
) : RunStopPort {

    override suspend fun requestStop(run: TaskRun): StopDispatch {
        val name = workspaceNameOf(run) ?: return StopDispatch.Unsupported
        val workspace = when (val found = port.findWorkspaceByName(name)) {
            is PortResult.Ok -> found.value ?: return StopDispatch.Absent
            PortResult.NotFound -> return StopDispatch.Absent
            is PortResult.Transient, is PortResult.Retryable -> return StopDispatch.Retry
            is PortResult.Unknown, is PortResult.IdentityMismatch -> return StopDispatch.Unknown
            is PortResult.Unsupported -> return StopDispatch.Unsupported
            is PortResult.Conflict, is PortResult.Rejected -> return StopDispatch.Refused
        }
        // 削除・アーカイブ済み、または削除中なら新たに止める対象は無い。確認経路で確定を待つ。
        if (workspace.state == WorkspaceState.DELETING ||
            workspace.state == WorkspaceState.DELETED ||
            workspace.state == WorkspaceState.ARCHIVED
        ) {
            return StopDispatch.Accepted
        }
        val runtimes = when (val listed = port.listRuntimes(workspace.id)) {
            is PortResult.Ok -> listed.value
            PortResult.NotFound -> return StopDispatch.Absent
            is PortResult.Transient, is PortResult.Retryable -> return StopDispatch.Retry
            is PortResult.Unknown, is PortResult.IdentityMismatch -> return StopDispatch.Unknown
            is PortResult.Unsupported -> return StopDispatch.Unsupported
            is PortResult.Conflict, is PortResult.Rejected -> return StopDispatch.Refused
        }
        val live = runtimes.filter { it.state.isLive() }
        if (live.isEmpty()) return StopDispatch.Accepted
        var sent = false
        var unknown = false
        for (runtime in live) {
            when (port.stopRuntime(runtime.id)) {
                is PortResult.Ok -> sent = true
                PortResult.NotFound -> Unit
                // 未送信の失敗は、まだ何も送っていなければ全体を再送してよい。
                is PortResult.Transient, is PortResult.Retryable -> if (!sent) return StopDispatch.Retry else unknown = true
                is PortResult.Unknown, is PortResult.IdentityMismatch -> unknown = true
                is PortResult.Unsupported -> return StopDispatch.Unsupported
                is PortResult.Conflict, is PortResult.Rejected -> return StopDispatch.Refused
            }
        }
        return if (unknown) StopDispatch.Unknown else StopDispatch.Accepted
    }

    override suspend fun confirmStop(run: TaskRun): StopConfirm {
        val name = workspaceNameOf(run) ?: return StopConfirm.Unknown
        val workspace = when (val found = port.findWorkspaceByName(name)) {
            is PortResult.Ok -> found.value ?: return StopConfirm.Confirmed
            PortResult.NotFound -> return StopConfirm.Confirmed
            else -> return StopConfirm.Unknown
        }
        if (workspace.state == WorkspaceState.DELETED ||
            workspace.state == WorkspaceState.ARCHIVED
        ) {
            return StopConfirm.Confirmed
        }
        val runtimes = when (val listed = port.listRuntimes(workspace.id)) {
            is PortResult.Ok -> listed.value
            PortResult.NotFound -> return StopConfirm.Confirmed
            else -> return StopConfirm.Unknown
        }
        return if (runtimes.none { it.state.isLive() }) StopConfirm.Confirmed else StopConfirm.Running
    }

    private fun workspaceNameOf(run: TaskRun): String? =
        runCatching { KivraNaming.workspaceName(run.id.value) }.getOrNull()

    /** まだ動いている (または停止の途中)。観測できない UNRECOGNIZED も安全側で生きているとみなす。 */
    private fun RuntimeState.isLive(): Boolean = when (this) {
        RuntimeState.STOPPED, RuntimeState.FAILED, RuntimeState.DELETED, RuntimeState.EXPIRED -> false
        RuntimeState.RUNNING, RuntimeState.STOPPING, RuntimeState.CREATING, RuntimeState.STARTING,
        RuntimeState.DELETING, RuntimeState.UNRECOGNIZED -> true
    }
}
