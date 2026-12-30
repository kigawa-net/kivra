package net.kigawa.kivra.ui.api

import kotlinx.serialization.Serializable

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
    /** P3: 活動予算への参照 (V73)。 */
    val budgetIds: List<String> = emptyList(),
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
    /** 付与先 (role=granter で引いたときや新サーバーの応答に入る)。 */
    val target: ApiHierarchyEntityRef? = null,
)

/** Hierarchy 失効結果 (server `HierarchyRevokeResponse`)。 */
@Serializable
data class ApiHierarchyRevokeResult(
    val revoked: Int = 0,
    val stripped: List<ApiHierarchyEntityRef> = emptyList(),
    val stoppedRuns: List<String> = emptyList(),
)

/** Hierarchy 受領応答 (server `HierarchyAckResponse`)。 */
@Serializable
data class ApiHierarchyAck(val id: String, val status: String)

/** Hierarchy Budget (server `HierarchyBudgetJson`)。金額は最小通貨単位の整数。 */
@Serializable
data class ApiHierarchyBudget(
    val id: String,
    val activityId: String,
    val limitMinor: Long,
    val currency: String,
    val period: String,
    val policy: List<String> = emptyList(),
    val revision: Long,
)

/** Hierarchy 予算割当 (server `HierarchyAllocationJson`)。 */
@Serializable
data class ApiHierarchyBudgetAllocation(
    val id: String,
    val parentActivityId: String,
    val childActivityId: String,
    val amountMinor: Long,
    val currency: String,
    val period: String,
)

/** Hierarchy 予算予約 (server `HierarchyReservationJson`)。 */
@Serializable
data class ApiHierarchyBudgetReservation(
    val id: String,
    val activityId: String,
    val executorKind: String,
    val executorId: String,
    val estimatedMinor: Long,
    val currency: String,
    val expiresAt: String,
)

/** Hierarchy コスト記録 (server `HierarchyCostEntryJson`)。追記のみ。 */
@Serializable
data class ApiHierarchyCostEntry(
    val id: String,
    val activityId: String,
    val executorKind: String,
    val executorId: String,
    val costType: String,
    val amountMinor: Long,
    val currency: String,
    val createdAt: String,
)

/** Hierarchy の通貨別集計 (server `HierarchyCostTotalJson`)。金額は最小通貨単位の整数。 */
@Serializable
data class ApiHierarchyCostTotal(
    val currency: String,
    val amountMinor: Long,
    val entries: Int,
)

/**
 * Hierarchy の実行者単位の消費集計 (server `HierarchyExecutorCostsJson`)。
 * Order / Task は上限を持たず、消費の集計のみ (docs/design/18 S3b)。
 */
@Serializable
data class ApiHierarchyExecutorCosts(
    val executorKind: String,
    val executorId: String,
    val totals: List<ApiHierarchyCostTotal> = emptyList(),
    val costs: List<ApiHierarchyCostEntry> = emptyList(),
)

/** Hierarchy 追加予算申請 (server `HierarchyBudgetRequestJson`)。 */
@Serializable
data class ApiHierarchyBudgetRequest(
    val id: String,
    val activityId: String,
    val budgetId: String,
    val amountMinor: Long,
    val currency: String,
    val reason: String,
    val status: String,
)

/** Hierarchy 予算集計 (server `HierarchyBudgetSummaryJson`)。 */
@Serializable
data class ApiHierarchyBudgetSummary(
    val budgetId: String,
    val activityId: String,
    val period: String,
    val currency: String,
    val limitMinor: Long,
    val allocatedMinor: Long,
    val reservedMinor: Long,
    val consumedMinor: Long,
    val availableMinor: Long,
)

/** Hierarchy 予算概況 (server `HierarchyBudgetOverviewJson`)。Graph の Budget レイヤー用。 */
@Serializable
data class ApiHierarchyBudgetOverview(
    val summaries: List<ApiHierarchyBudgetSummary> = emptyList(),
    val allocations: List<ApiHierarchyBudgetAllocation> = emptyList(),
)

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

/** 通常モードで選択できる User Activity (`GET /api/operation-context/user-activities`)。対応付けられた ACTIVE な USER だけ。 */
@Serializable
data class ApiOperationUserActivity(
    val id: String,
    val name: String,
    val parentId: String? = null,
    val status: String = "ACTIVE",
)

/** User Activity の対応付け 1 件 (`GET /api/operation-context/activities/{id}/members`)。owner key は返らず memberRef だけ。 */
@Serializable
data class ApiOperationUserActivityMember(val memberRef: String)

/**
 * 対応付けの候補 1 件 (`GET /api/operation-context/member-candidates`)。担当に紐付く認証ユーザーで、owner key は返らない。
 * [displayName] / [role] / [state] は紐付く担当のもの。
 */
@Serializable
data class ApiOperationMemberCandidate(
    val memberRef: String,
    val displayName: String,
    val role: String,
    val state: String,
    /** 要求している認証ユーザー自身の候補なら true。 */
    val self: Boolean = false,
)

/** Keycloak ユーザー検索の候補 1 件 (`GET /api/operation-context/keycloak-users?query=`)。owner key / email は返らない。 */
@Serializable
data class ApiKeycloakUserCandidate(
    val sub: String,
    val displayName: String,
    val username: String? = null,
)

/** 特権モード開始の応答。トークンはこの応答でのみ返る。 */
@Serializable
data class ApiPrivilegedGrant(
    val token: String,
    val expiresAt: String,
    val expiresInSeconds: Long = 1800,
)
