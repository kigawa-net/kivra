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

/** Server `RunEventResponse`: one audit event of a run. [toState] and [reasonCode] are set only for a state transition. */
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
)

/**
 * `GET /api/selfdev/goals` element = server `TaskSummaryResponse` (a goal is a task in the V40 model).
 */
@Serializable
data class ApiGoal(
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
)

/**
 * `GET /api/selfdev/goals/{id}` = server `TaskDetailResponse`: the goal ([task]) and its body (the plan text, null when empty).
 */
@Serializable
data class ApiGoalDetail(
    val task: ApiGoal,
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
    val displayName: String,
    val role: String,
    val state: String,
    val version: Long,
    val memberCount: Int,
    val activeTokenCount: Int,
    /** Null means unassigned to a project. */
    val projectId: String? = null,
)

/** Hierarchy Activity (server `HierarchyActivityJson`)。binds は表示専用。 */
@Serializable
data class ApiHierarchyActivity(
    val id: String,
    val parentId: String? = null,
    val type: String,
    val name: String,
    val description: String,
    val operationKind: String,
    val operationConfig: Map<String, String> = emptyMap(),
    val revision: Long,
    val status: String,
    val domainBinds: List<ApiHierarchyPerm> = emptyList(),
    val scopedBinds: List<ApiHierarchyPerm> = emptyList(),
    /** 所属プロジェクト (ULID)。null は無所属。 */
    val projectId: String? = null,
)

/** Hierarchy Order (server `HierarchyOrderJson`)。 */
@Serializable
data class ApiHierarchyOrder(
    val id: String,
    val activityId: String,
    val parentId: String? = null,
    val title: String,
    val description: String,
    val revision: Long,
    val status: String,
    val domainBinds: List<ApiHierarchyPerm> = emptyList(),
    val scopedBinds: List<ApiHierarchyPerm> = emptyList(),
)

/** Hierarchy Task (server `HierarchyTaskJson`)。 */
@Serializable
data class ApiHierarchyTask(
    val id: String,
    val orderId: String,
    val parentId: String? = null,
    val title: String,
    val description: String,
    val revision: Long = 0,
    val status: String,
    val execPerms: List<ApiHierarchyPerm> = emptyList(),
)

@Serializable
data class ApiHierarchyPerm(
    val resource: String,
    val actions: List<String>,
    val constraints: List<String> = emptyList(),
)

/** Hierarchy TaskRun (server `HierarchyRunJson`)。 */
@Serializable
data class ApiHierarchyRun(
    val id: String,
    val taskId: String,
    val status: String,
    val createdAt: String,
)

/** Hierarchy Artifact (server `HierarchyArtifactJson`)。名前のみ返す。 */
@Serializable
data class ApiHierarchyArtifact(
    val id: String,
    val taskRunId: String,
    val name: String,
    val createdAt: String,
)

/** Hierarchy Modification (server `ModificationJson`)。承認キュー表示用。 */
@Serializable
data class ApiHierarchyModification(
    val id: String,
    val target: ApiHierarchyEntityRef,
    val requester: ApiHierarchyEntityRef,
    val approver: ApiHierarchyEntityRef,
    val expectedRevision: Long,
    val status: String,
    val modificationKind: String = "UPDATE",
    val targetPath: String = "",
    val newValue: String = "",
    val reason: String = "",
)

@Serializable
data class ApiHierarchyModificationRevision(
    val seq: Long,
    val fromStatus: String,
    val toStatus: String,
    val at: String,
)

/** Hierarchy 依存関係 (server `HierarchyDependencyList`)。 */
@Serializable
data class ApiHierarchyDependencyList(
    val dependsOn: List<String> = emptyList(),
    val dependents: List<String> = emptyList(),
)

/** Hierarchy 割当記録 (server `HierarchyBindingJson`)。付与元・割当種別・権限集合。 */
@Serializable
data class ApiHierarchyBinding(
    val granter: ApiHierarchyEntityRef,
    val assignment: String,
    val execPerms: List<ApiHierarchyPerm> = emptyList(),
)

/** Hierarchy 失効結果 (server `HierarchyRevokeResponse`)。 */
@Serializable
data class ApiHierarchyRevokeResult(
    val revoked: Int = 0,
    val stripped: List<ApiHierarchyEntityRef> = emptyList(),
    val cancelledRuns: List<String> = emptyList(),
)

/** Hierarchy 受領応答 (server `HierarchyAckResponse`)。 */
@Serializable
data class ApiHierarchyAck(val id: String, val status: String)

/** Hierarchy Message (server `MessageJson`). content は運用者にだけ返す想定。 */
@Serializable
data class ApiHierarchyMessage(
    val id: String,
    val sender: ApiHierarchyEntityRef,
    val recipient: ApiHierarchyEntityRef,
    val type: String,
    val content: String,
    val conversationId: String,
    val replyToId: String? = null,
    val createdAt: String,
)

@Serializable
data class ApiHierarchyEntityRef(val kind: String, val id: String)
