package net.kigawa.kivra.ui.api

import kotlinx.serialization.Serializable

/**
 * API response models for the Compose UI.
 * These mirror the server-side @Serializable classes but are defined in the UI module
 * to avoid depending on kivra-app. Each class names the server class it mirrors.
 * Unknown keys are ignored (ignoreUnknownKeys = true in ApiClient), so only the fields the UI reads are listed where noted.
 */

/**
 * `GET /api/selfdev/me` (server `MeResponse`). mode は off / shadow / enforce、role と permissions は権限の名前(文字列)。
 * 判定は PermissionRules.kt の CallerPermissions.of で行う。
 */
@Serializable
data class ApiMe(
    val mode: String,
    val role: String,
    val permissions: List<String>,
    val source: String? = null,
)

/**
 * `GET /api/selfdev/status` (server `selfDevStatusBody`). Only `enabled` is read; when disabled the server sends nothing else.
 * The other settings are not read (the UI shows only whether self-development is on).
 */
@Serializable
data class ApiSelfDevStatus(
    val enabled: Boolean,
)

/**
 * `GET /api/selfdev/autopilot` = server `AutopilotStatusResponse`. 503 `AUTOPILOT_DISABLED` while the autopilot is off (the
 * section is then hidden). [targetRepo] is null when it is not set.
 */
@Serializable
data class ApiAutopilot(
    val enabled: Boolean,
    val targetRepo: String? = null,
    val paused: Boolean,
    val autoMergePaused: Boolean,
    val breakerOpen: Boolean,
    val consecutiveFailures: Int,
    val runsToday: Int,
    val maxRunsPerDay: Int,
    val maxConsecutiveFailures: Int,
    val approval: String,
    /** The post-merge watch of main (ADR 0030). Null when the automatic merge is off. */
    val postMerge: ApiPostMerge? = null,
    /** Why queued tasks were left alone in the last dispatch pass. Null before the first pass. */
    val waiting: ApiWaiting? = null,
    /** The memory citation totals of the last 7 days. Null when memory is off. */
    val citations: ApiCitations? = null,
)

/** The citation totals: how many tags the agents reported and how many were served to them. Counts only. */
@Serializable
data class ApiCitations(
    val runs: Int = 0,
    val total: Int = 0,
    val served: Int = 0,
    val unknown: Int = 0,
)

/** The dispatcher's waiting summary: counts and the time only. */
@Serializable
data class ApiWaiting(
    val dependencyPending: Int = 0,
    val dependencyFailed: Int = 0,
    val orderHeld: Int = 0,
    val siblingInFlight: Int = 0,
    val refused: Int = 0,
    val at: String? = null,
    /** The queued tasks left alone in the last pass: ids and fixed reasons only. */
    val tasks: List<ApiWaitingTask> = emptyList(),
)

@Serializable
data class ApiWaitingTask(val taskId: String, val reason: String, val detail: String? = null)

/** The post-merge watch readout: counts, the last reason code and the merge SHA. Nothing about runs or logs. */
@Serializable
data class ApiPostMerge(
    val watching: Int = 0,
    val redLast24h: Int = 0,
    val lastReasonCode: String? = null,
    val lastMergeSha: String? = null,
)

@Serializable
data class ApiRun(
    val runId: String,
    val taskId: String,
    val title: String,
    /** 手動の本文(自己開発のみ)。詳細(GET /api/runs/{id} または /api/admin/runs/{id})にだけ入る。一覧では null。 */
    val taskBody: String? = null,
    /** PR の AI レビューの最新の結果。詳細にだけ入る。一覧・レビュー未実施の Run では null。 */
    val prReview: ApiPrReview? = null,
    val state: String,
    val mode: String,
    val executed: Boolean?,
    val effect: String,
    val reasonCode: String?,
    val createdAt: String,
    val updatedAt: String,
    val pullRequestRepository: String? = null,
    val pullRequestNumber: Long? = null,
    val pullRequestUrl: String? = null,
    val taskSource: String? = null,
    val createdBy: String? = null,
    val projectId: String? = null,
    val projectName: String? = null,
    /** Only in a detail response (`GET /api/runs/{id}`): the run's audit events, in order. Null in a list. */
    val events: List<ApiRunEvent>? = null,
)

/** PR の AI レビューの最新の結果。state は POSTED / FAILED / INVALID / UNKNOWN / CLAIMED / SKIPPED、verdict は POSTED のとき PASS / CONCERNS。 */
@Serializable
data class ApiPrReview(val state: String, val verdict: String? = null, val findingCount: Int = 0)

/** Server `RunEventResponse`: one audit event of a run. [toState] is set only for a state transition; [reasonCode] for a state transition or an automatic-merge judgement. */
@Serializable
data class ApiRunEvent(
    val seq: Long,
    val occurredAt: String,
    val action: String,
    val result: String,
    val toState: String? = null,
    val reasonCode: String? = null,
)

@Serializable
data class ApiProject(
    val projectId: String,
    val name: String,
    val description: String?,
    /** Plan / Project の列 (読み取り専用、docs/design/30-existing-project-api.md)。古い応答では null。 */
    val status: String? = null,
    val parentId: String? = null,
    val parentActivityId: String? = null,
    val currentRevisionId: String? = null,
)

/**
 * `GET /api/selfdev/tasks/{id}` = server `TaskSummaryResponse` (a task of the cycle tree; the former goal).
 */
@Serializable
data class ApiTask(
    val taskId: String,
    val title: String,
    val state: String,
    val stateReason: String? = null,
    val revision: Int,
    val version: Long,
    val targetRepo: String,
    val requiresApproval: Boolean,
    val dependencies: List<String>,
    val runId: String? = null,
    val attempts: Int,
    val createdAt: String,
    val updatedAt: String,
    val projectId: String? = null,
)

/**
 * `GET /api/selfdev/tasks/{id}` = server `TaskDetailResponse`: the task ([task]) and its body (null when empty).
 */
@Serializable
data class ApiTaskDetail(
    val task: ApiTask,
    val body: String? = null,
)

/**
 * `GET /api/selfdev/orders/{id}` = server `OrderDetailResponse`. The server's title and policy are not listed: the old UI does not
 * show them on this screen either.
 */
@Serializable
data class ApiOrderDetail(
    val order: ApiOrder,
    val pendingStopRequest: ApiStopRequest? = null,
    /** 進行中の周の状態(2026-11-11 に追加)。周が無い(`currentGoalId` が null)ときと、古いサーバーでは null。 */
    val currentCycle: ApiCurrentCycle? = null,
)

/**
 * server `CurrentCycleResponse`。`currentGoalId` が指す Task の状態。[taskMissing] が true なら、その ID の Task が無い
 * (V40 で消えた旧 Goal)ので、[taskState] と [taskReason] は null。
 */
@Serializable
data class ApiCurrentCycle(
    val taskId: String,
    val taskState: String? = null,
    val taskReason: String? = null,
    val taskMissing: Boolean = false,
)

/**
 * `GET /api/selfdev/orders/{id}/split-proposals` element = server `SplitProposalResponse` (ADR 0015 追補 2026-11-22, PR2). [title] and [instruction]
 * are the Planner's text: shown as plain text only. [createdChildOrderId] is set once the proposal is APPROVED.
 */
@Serializable
data class ApiSplitProposal(
    val proposalId: String,
    val planId: String,
    val ordinal: Int,
    val title: String,
    val instruction: String,
    val maxCycles: Int,
    val state: String,
    val createdAt: String,
    val createdChildOrderId: String? = null,
)

/** `GET /api/selfdev/orders/{id}/cycles` element = server `CycleResponse`. [goalId] is the goal the cycle started. */
@Serializable
data class ApiOrderCycle(
    val cycleNo: Int,
    val goalId: String,
    val goalState: String,
    val stateReason: String? = null,
    val createdAt: String,
)

/**
 * `GET /api/selfdev/orders` element = server `OrderSummaryResponse`. The summary has no title (the detail view has it).
 * Amounts are whole yen as JSON numbers.
 */
@Serializable
data class ApiOrder(
    val orderId: String,
    val parentOrderId: String? = null,
    val depth: Int,
    val state: String,
    val stateReason: String? = null,
    val cyclesStarted: Int,
    val maxCycles: Int,
    val currentGoalId: String? = null,
    val consecutiveFailedCycles: Int,
    val expiresAt: String,
    val version: Long,
    val createdAt: String,
    val updatedAt: String,
    val orderBudgetJpy: Long,
    val allocatedJpy: Long,
    val childCount: Int,
    val spentJpy: Long,
    val cycleBudgetJpy: Long,
    val remainingJpy: Long,
    /** Null means unassigned to a project. */
    val projectId: String? = null,
    val assigneeId: String? = null,
    val assignedAt: String? = null,
)

/**
 * `GET /api/selfdev/stop-requests?state=PENDING` element = server `StopRequestResponse`. These are the approvals of the
 * old UI's approval page. [digest] is shown to the root approver only (null otherwise).
 */
@Serializable
data class ApiStopRequest(
    val requestId: String,
    val orderId: String,
    val requesterKind: String,
    val reasonCode: String,
    val state: String,
    val orderVersion: Long,
    val digest: String? = null,
    val expiresAt: String,
    val createdAt: String,
    val targetIsRoot: Boolean,
)

/**
 * `GET /api/projects/{id}/requests` element = server `TaskRequestResponse` (ADR 0025). The requester sees its own requests;
 * a decider also sees the PENDING ones of the others ([requestedBy] is set only then). [runId] is set once an approval created
 * the Run. [decisionNote] is the rejecter's reason.
 */
@Serializable
data class ApiTaskRequest(
    val requestId: String,
    val projectId: String,
    val title: String,
    val state: String,
    val createdAt: String,
    val decidedAt: String? = null,
    val decisionNote: String? = null,
    val runId: String? = null,
    val requestedBy: String? = null,
)

/**
 * `GET /api/selfdev/memory` element = server `MemoryItemResponse`. The list wrapper (`MemoryListResponse`) is unwrapped in ApiClient.
 * [body] is null for an untrusted note and for a fact; [bodyWithheld] is true when an untrusted note has a text that is not returned.
 */
@Serializable
data class ApiMemory(
    val recordId: String,
    val kind: String,
    val source: String,
    val tier: String,
    val goalId: String? = null,
    val body: String? = null,
    val bodyWithheld: Boolean,
    val code: String? = null,
    val countValue: Int? = null,
    val createdAt: String,
)

/**
 * `GET /api/admin/budget/status` = server `BudgetStatusResponse`. Money fields are decimal strings in yen (e.g. "100000"),
 * not numbers. The `*Value` helpers parse them and return null when a value is not a number.
 */
@Serializable
data class ApiBudget(
    val period: String,
    val limitJpy: String,
    val committedJpy: String,
    val reservedJpy: String,
    val remainingJpy: String,
    val paths: ApiBudgetPaths,
    val unpricedCount: Long,
    val unpriced: List<ApiUnpricedReservation>,
    // The current JST day's daily budget. All null when the tenant has no daily limit (the server omits them).
    val dailyPeriod: String? = null,
    val dailyLimitJpy: String? = null,
    val dailyCommittedJpy: String? = null,
    val dailyReservedJpy: String? = null,
    val dailyRemainingJpy: String? = null,
    val dailyLimitSource: String = if (dailyLimitJpy == null) "none" else "env",
    val canEditDailyLimit: Boolean = false,
) {
    val limitValue: Double? get() = limitJpy.toDoubleOrNull()

    /** 確定 + 予約中 (committed + reserved), the amount the limit is compared with (the old UI shows the same two). */
    val usedValue: Double? get() {
        val committed = committedJpy.toDoubleOrNull() ?: return null
        val reserved = reservedJpy.toDoubleOrNull() ?: return null
        return committed + reserved
    }
}

@Serializable
data class SetDailyLimitRequest(val dailyLimitJpy: String)

@Serializable
data class ApiBudgetPaths(val api: ApiBudgetPathAmount, val cli: ApiBudgetPathAmount)

@Serializable
data class ApiBudgetPathAmount(val committedJpy: String)

/** Server `UnpricedBody`. */
@Serializable
data class ApiUnpricedReservation(
    val reservationKey: String,
    val scopeId: String,
    val period: String,
    val state: String,
    val path: String,
    val amountJpy: String,
    val reason: String,
)

/**
 * `GET /api/selfdev/assignees` element = server `AssigneeResponse`.
 */
@Serializable
data class ApiAssignee(
    val assigneeId: String,
    /** The worker id (ADR 0033 stage 2 parallel naming). Absent on old payloads. */
    val workerId: String? = null,
    val displayName: String,
    val role: String,
    val state: String,
    val version: Long,
    val memberCount: Int,
    val activeTokenCount: Int,
    /** Null means unassigned to a project. */
    val projectId: String? = null,
) {
    /** The worker-basis identity (ADR 0033 stage 2): the worker id when the server sends one, else the assignee id. */
    val workerRef: String get() = workerId ?: assigneeId
}
