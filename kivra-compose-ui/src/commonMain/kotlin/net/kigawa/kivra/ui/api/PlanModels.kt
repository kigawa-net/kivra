package net.kigawa.kivra.ui.api

import kotlinx.serialization.Serializable

/**
 * Plan / Planner / Project (server `PlanRoutes.kt`、`docs/design/20-plan-project.md`)。
 * 読み取りは `GET /api/plans`、書き込みは `POST /api/plans/...`。
 */

/** Plan (server `PlanJson`)。`createdBy` と `targetProjectId` は参照であり、親子関係ではない。 */
@Serializable
data class ApiPlan(
    val id: String,
    val createdBy: String,
    val type: String,
    val targetProjectId: String? = null,
    val baseProjectRevisionId: String? = null,
    val activeRevisionId: String? = null,
    val name: String,
    val description: String = "",
    val status: String,
    /** 合意形成ルール (docs/design/29-agreement-rule.md)。RECORD_ONLY (既定) / UNANIMOUS / MAJORITY。 */
    val agreementRule: String = "RECORD_ONLY",
    /** 適用済み (APPLIED) のとき、この Plan から作られた Project。 */
    val appliedProjectId: String? = null,
    val createdAt: String = "",
    val updatedAt: String = "",
)

/** Planner (server `PlanPlannerJson`)。Plan ごとに独立した意思決定インスタンス。 */
@Serializable
data class ApiPlanPlanner(
    val id: String,
    val planId: String,
    val activityId: String,
    val role: String? = null,
    val status: String,
    val joinedAt: String = "",
    val leftAt: String? = null,
)

/** 招待 (server `PlanInvitationJson`)。 */
@Serializable
data class ApiPlanInvitation(
    val id: String,
    val planId: String,
    val activityId: String,
    val invitedBy: ApiHierarchyEntityRef? = null,
    val status: String,
    val createdAt: String = "",
    /** 招待対象者に認可された最小メタデータ (Plan 名)。未設定なら非表示。 */
    val planName: String? = null,
)

/** Project Definition (server `PlanDefinitionJson`)。計画段階で決まる Project の定義。 */
@Serializable
data class ApiPlanRequirement(val title: String, val detail: String = "")

@Serializable
data class ApiPlanParticipant(val activityId: String, val role: String? = null)

@Serializable
data class ApiPlanMilestone(val name: String, val target: String? = null)

@Serializable
data class ApiPlanRisk(val description: String, val mitigation: String? = null)

@Serializable
data class ApiPlanDefinition(
    val name: String,
    val description: String = "",
    val parentProjectId: String? = null,
    val parentActivityId: String? = null,
    val requirements: List<ApiPlanRequirement> = emptyList(),
    val architecture: String = "",
    val scope: String = "",
    val strategy: String = "",
    val participants: List<ApiPlanParticipant> = emptyList(),
    val budgetMinor: Long? = null,
    val currency: String = "JPY",
    val milestones: List<ApiPlanMilestone> = emptyList(),
    val completionCriteria: List<String> = emptyList(),
    val risks: List<ApiPlanRisk> = emptyList(),
)

/** Plan Revision (server `PlanRevisionJson`)。議論はここに固定されて初めて計画変更になる。 */
@Serializable
data class ApiPlanRevision(
    val id: String,
    val planId: String,
    val revision: Long,
    val definition: ApiPlanDefinition,
    val rationale: String = "",
    val createdBy: String,
    val createdAt: String = "",
)

/** Project (server `PlanProjectJson`)。`currentRevisionId` が null は Plan を経ない既存行。 */
@Serializable
data class ApiPlanProject(
    val id: String,
    val parentId: String? = null,
    val parentActivityId: String? = null,
    val currentRevisionId: String? = null,
    val status: String,
    val createdAt: String = "",
    val updatedAt: String = "",
)

/** Project Revision (server `PlanProjectRevisionJson`)。`sourcePlanRevisionId` と 1:1。 */
@Serializable
data class ApiPlanProjectRevision(
    val id: String,
    val projectId: String,
    val sourcePlanId: String,
    val sourcePlanRevisionId: String,
    val previousRevisionId: String? = null,
    val revision: Long,
    val definition: ApiPlanDefinition,
    val createdAt: String = "",
)

/** Planner の判断 1 件 (server `PlanJudgementJson`、docs/design/27-plan-judgement.md)。verdict は APPROVE / REJECT。 */
@Serializable
data class ApiPlanJudgement(
    val id: String,
    val planId: String,
    val revisionId: String,
    val plannerId: String,
    val verdict: String,
    val comment: String = "",
    val createdAt: String = "",
)

/** Revision への判断の集計 (server `PlanJudgementSummaryJson`)。id は Planner の id。 */
@Serializable
data class ApiPlanJudgementSummary(
    val revisionId: String,
    val approved: List<String> = emptyList(),
    val rejected: List<String> = emptyList(),
    val pending: List<String> = emptyList(),
)

/** Revision への判断 (server `PlanJudgementsJson`)。集計と履歴。 */
@Serializable
data class ApiPlanJudgements(
    val summary: ApiPlanJudgementSummary,
    val judgements: List<ApiPlanJudgement> = emptyList(),
)

/** Planner の作業メモ 1 件 (server `PlannerMemoryJson`、docs/design/26-plan-context-memory.md)。 */
@Serializable
data class ApiPlanMemory(
    val id: String,
    val planId: String,
    val plannerId: String,
    val content: String,
    val createdAt: String = "",
)

/** Planner のコンテキスト (server `PlanPlannerContextJson`、docs/design/26)。永続化しない読み取りビュー。 */
@Serializable
data class ApiPlanPlannerContext(
    val plan: ApiPlan,
    val planner: ApiPlanPlanner,
    val planners: List<ApiPlanPlanner> = emptyList(),
    val activeRevision: ApiPlanRevision? = null,
    val targetProject: ApiPlanProject? = null,
    val messages: List<ApiPlanMessage> = emptyList(),
    val memories: List<ApiPlanMemory> = emptyList(),
)

/** 通貨別の費用合計 (server `PlanCostTotalJson`、docs/design/25-plan-cost.md)。 */
@Serializable
data class ApiPlanCostTotal(val currency: String, val amountMinor: Long, val entries: Int = 0)

/** Planner ごとの費用合計 (server `PlanPlannerCostsJson`)。 */
@Serializable
data class ApiPlanPlannerCosts(
    val plannerId: String,
    val activityId: String,
    val totals: List<ApiPlanCostTotal> = emptyList(),
)

/** 計画策定費用 1 件 (server `PlannerCostJson`)。 */
@Serializable
data class ApiPlanPlannerCost(
    val id: String,
    val planId: String,
    val plannerId: String,
    val activityId: String,
    val amountMinor: Long,
    val currency: String = "JPY",
    val costType: String = "LLM",
    val note: String = "",
    val createdAt: String = "",
)

/** Plan の計画策定費用 (server `PlanCostsJson`)。 */
@Serializable
data class ApiPlanCosts(
    val planners: List<ApiPlanPlannerCosts> = emptyList(),
    val total: List<ApiPlanCostTotal> = emptyList(),
    val costs: List<ApiPlanPlannerCost> = emptyList(),
)

/**
 * 監査イベント (server `PlanAuditEventJson`、docs/design/24-plan-audit.md)。
 * 追記専用で、書き換え・削除の API は無い。`planId` は Plan に紐づく操作だけ、`projectId` は Project に紐づく操作だけ。
 */
@Serializable
data class ApiPlanAuditEvent(
    val id: String,
    val planId: String? = null,
    val projectId: String? = null,
    val action: String,
    val reason: String = "",
    val detail: String? = null,
    val actorActivityId: String? = null,
    val occurredAt: String = "",
)

/** Plan 内の議論の 1 件 (server `PlanMessageJson`, docs/design/22)。recipientPlannerId が null は全 Planner 共有。 */
@Serializable
data class ApiPlanMessage(
    val id: String,
    val planId: String,
    val senderPlannerId: String,
    val recipientPlannerId: String? = null,
    val content: String,
    val createdAt: String = "",
)

/** 適用の応答 (server `PlanApplyResponse`)。`created` が false なら既存の Project を返した (冪等)。 */
@Serializable
data class ApiPlanApplyReply(
    val planId: String,
    val projectId: String,
    val projectRevisionId: String,
    val revision: Long,
    val created: Boolean,
)
