package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStore
import net.kigawa.kivra.core.hierarchy.CostTotal
import net.kigawa.kivra.core.hierarchy.CostType
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Money
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.plan.JudgementSummary
import net.kigawa.kivra.core.plan.JudgementVerdict
import net.kigawa.kivra.core.plan.Milestone
import net.kigawa.kivra.core.plan.ParticipantPlan
import net.kigawa.kivra.core.plan.Plan
import net.kigawa.kivra.core.plan.PlanAgreementRule
import net.kigawa.kivra.core.plan.PlanApplyResult
import net.kigawa.kivra.core.plan.PlanAuditEvent
import net.kigawa.kivra.core.plan.PlanCostResult
import net.kigawa.kivra.core.plan.PlanCreationResult
import net.kigawa.kivra.core.plan.PlanId
import net.kigawa.kivra.core.plan.PlanInvitation
import net.kigawa.kivra.core.plan.PlanInvitationId
import net.kigawa.kivra.core.plan.PlanJudgement
import net.kigawa.kivra.core.plan.PlanJudgementResult
import net.kigawa.kivra.core.plan.PlanManager
import net.kigawa.kivra.core.plan.PlanMemoryResult
import net.kigawa.kivra.core.plan.PlanMessage
import net.kigawa.kivra.core.plan.PlanRevision
import net.kigawa.kivra.core.plan.PlanRevisionId
import net.kigawa.kivra.core.plan.PlanRevisionResult
import net.kigawa.kivra.core.plan.PlanStatus
import net.kigawa.kivra.core.plan.PlanType
import net.kigawa.kivra.core.plan.Planner
import net.kigawa.kivra.core.plan.PlannerContext
import net.kigawa.kivra.core.plan.PlannerCost
import net.kigawa.kivra.core.plan.PlannerId
import net.kigawa.kivra.core.plan.PlannerMemory
import net.kigawa.kivra.core.plan.Project
import net.kigawa.kivra.core.plan.ProjectDefinition
import net.kigawa.kivra.core.plan.ProjectId
import net.kigawa.kivra.core.plan.ProjectRevision
import net.kigawa.kivra.core.plan.ProjectRevisionId
import net.kigawa.kivra.core.plan.ProjectStatus
import net.kigawa.kivra.core.plan.ProjectStore
import net.kigawa.kivra.core.plan.Requirement
import net.kigawa.kivra.core.plan.Risk
import net.kigawa.kivra.core.plan.changeStatus

/**
 * Plan / Planner / Project の REST API (docs/design/20-plan-project.md)。
 *
 * Task API と同じ条件 (KIVRA_AUTH_MODE 設定時) で登録する。読み取りは READ、
 * 作成・招待・参加・Revision・確定・適用は ORDER_MANAGE。Plan の確定と
 * Project への反映は別の操作であり、この API でも分けている (§12)。
 * ID はサーバ採番。Plan は親を持たず、`/api/plans` の下だけに現れる。
 */
@Serializable
data class PlanRequirementJson(val title: String, val detail: String = "")

@Serializable
data class PlanParticipantJson(val activityId: String, val role: String? = null)

@Serializable
data class PlanMilestoneJson(val name: String, val target: String? = null)

@Serializable
data class PlanRiskJson(val description: String, val mitigation: String? = null)

@Serializable
data class PlanDefinitionJson(
    val name: String,
    val description: String = "",
    val parentProjectId: String? = null,
    val parentActivityId: String? = null,
    val requirements: List<PlanRequirementJson> = emptyList(),
    val architecture: String = "",
    val scope: String = "",
    val strategy: String = "",
    val participants: List<PlanParticipantJson> = emptyList(),
    val budgetMinor: Long? = null,
    val currency: String = "JPY",
    val milestones: List<PlanMilestoneJson> = emptyList(),
    val completionCriteria: List<String> = emptyList(),
    val risks: List<PlanRiskJson> = emptyList(),
)

@Serializable
data class PlanJson(
    val id: String,
    val createdBy: String,
    val type: String,
    val targetProjectId: String? = null,
    val baseProjectRevisionId: String? = null,
    val activeRevisionId: String? = null,
    val name: String,
    val description: String,
    val status: String,
    /** 合意形成ルール (docs/design/29-agreement-rule.md)。RECORD_ONLY / UNANIMOUS / MAJORITY。 */
    val agreementRule: String = "RECORD_ONLY",
    /** 適用済み (APPLIED) のとき、その Plan から作られた Project。再適用は冪等で同じ Project を返す (§19)。 */
    val appliedProjectId: String? = null,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
data class PlanPlannerJson(
    val id: String,
    val planId: String,
    val activityId: String,
    val role: String? = null,
    val status: String,
    val joinedAt: String,
    val leftAt: String? = null,
)

@Serializable
data class PlanInvitationJson(
    val id: String,
    val planId: String,
    val activityId: String,
    val invitedBy: EntityRefJson,
    val status: String,
    val createdAt: String,
    /**
     * 招待対象者 (または Plan の参加者 / 特権) にだけ返す最小限のメタデータ (Plan 名)。
     * まだ参加していない招待待ちの一覧で、Plan 本体 (説明や Definition) を読めなくても名前だけ表示するため。
     */
    val planName: String? = null,
)

@Serializable
data class PlanRevisionJson(
    val id: String,
    val planId: String,
    val revision: Long,
    val definition: PlanDefinitionJson,
    val rationale: String,
    val createdBy: String,
    val createdAt: String,
)

@Serializable
data class PlanProjectJson(
    val id: String,
    val parentId: String? = null,
    val parentActivityId: String? = null,
    val currentRevisionId: String? = null,
    val status: String,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
data class PlanProjectRevisionJson(
    val id: String,
    val projectId: String,
    val sourcePlanId: String,
    val sourcePlanRevisionId: String,
    val previousRevisionId: String? = null,
    val revision: Long,
    val definition: PlanDefinitionJson,
    val createdAt: String,
)

@Serializable
data class PlanMessageJson(
    val id: String,
    val planId: String,
    val senderPlannerId: String,
    /** null はその Plan の Planner 全員への共有 (Discussion は基本全員に見える)。 */
    val recipientPlannerId: String? = null,
    val content: String,
    val createdAt: String,
)

/** 議論の送信 (server `PlanManager.sendMessage`)。recipientPlannerId は省略で全 Planner 共有。 */
@Serializable
data class SendPlanMessageRequest(
    val senderPlannerId: String,
    val recipientPlannerId: String? = null,
    val content: String,
)

/** 監査イベント (docs/design/24-plan-audit.md)。追記専用で、書き換え・削除の API は無い。 */
@Serializable
data class PlanAuditEventJson(
    val id: String,
    /** Plan に紐づく操作だけ。Project の状態変更は null。 */
    val planId: String? = null,
    /** Project に紐づく操作だけ (生成・改変・状態変更)。 */
    val projectId: String? = null,
    val action: String,
    val reason: String,
    val detail: String? = null,
    /** 通常モードの操作主体 (User Activity)。特権モード・LEGACY は null。 */
    val actorActivityId: String? = null,
    val occurredAt: String,
)

/** Planner の判断 1 件 (docs/design/27-plan-judgement.md)。verdict は APPROVE / REJECT。 */
@Serializable
data class PlanJudgementJson(
    val id: String,
    val planId: String,
    val revisionId: String,
    val plannerId: String,
    val verdict: String,
    val comment: String,
    val createdAt: String,
)

/** Revision への判断の集計。判断できる状態の Planner ごとの最新の判断で数える。 */
@Serializable
data class PlanJudgementSummaryJson(
    val revisionId: String,
    val approved: List<String> = emptyList(),
    val rejected: List<String> = emptyList(),
    val pending: List<String> = emptyList(),
)

@Serializable
data class PlanJudgementsJson(
    val summary: PlanJudgementSummaryJson,
    val judgements: List<PlanJudgementJson> = emptyList(),
)

/** 判断の記録の本文 (server `JudgePlanRevisionRequest`)。comment は任意。 */
@Serializable
data class JudgePlanRevisionRequest(
    val plannerId: String,
    val verdict: String,
    val comment: String = "",
)

/** Planner の作業メモ 1 件 (docs/design/26-plan-context-memory.md)。 */
@Serializable
data class PlannerMemoryJson(
    val id: String,
    val planId: String,
    val plannerId: String,
    val content: String,
    val createdAt: String,
)

@Serializable
data class SavePlannerMemoryRequest(val content: String)

/** Planner のコンテキスト (docs/design/26-plan-context-memory.md)。永続化しない読み取りビュー。 */
@Serializable
data class PlanPlannerContextJson(
    val plan: PlanJson,
    val planner: PlanPlannerJson,
    val planners: List<PlanPlannerJson>,
    val activeRevision: PlanRevisionJson? = null,
    val targetProject: PlanProjectJson? = null,
    val messages: List<PlanMessageJson> = emptyList(),
    val memories: List<PlannerMemoryJson> = emptyList(),
)

/** Planner の計画策定費用 1 件 (docs/design/25-plan-cost.md)。 */
@Serializable
data class PlannerCostJson(
    val id: String,
    val planId: String,
    val plannerId: String,
    val activityId: String,
    val amountMinor: Long,
    val currency: String,
    val costType: String,
    val note: String,
    val createdAt: String,
)

/** 通貨別の合計 (件数つき)。 */
@Serializable
data class PlanCostTotalJson(val currency: String, val amountMinor: Long, val entries: Int)

/** Planner ごとの費用合計。 */
@Serializable
data class PlanPlannerCostsJson(
    val plannerId: String,
    val activityId: String,
    val totals: List<PlanCostTotalJson>,
)

/** Plan の計画策定費用 (Planner ごとの合計・全体の合計・記録の一覧)。 */
@Serializable
data class PlanCostsJson(
    val planners: List<PlanPlannerCostsJson>,
    val total: List<PlanCostTotalJson>,
    val costs: List<PlannerCostJson>,
)

/** 費用記録の本文 (server `RecordPlannerCostRequest`)。amountMinor は正の整数。 */
@Serializable
data class RecordPlannerCostRequest(
    val amountMinor: Long,
    val currency: String = "JPY",
    val costType: String = "LLM",
    val note: String = "",
)

/**
 * Plan 作成の本文。CREATE は `targetProjectId` / `baseProjectRevisionId` を持たない。REPLAN は `targetProjectId` が必須で、
 * `baseProjectRevisionId` は対象 Project の現在 Revision と一致する必要がある (不一致は 409 `REVISION_MISMATCH`)。
 * Revision を持たない既存 Project は基準を省略でき、適用で Revision 1 が作られる (docs/design/28)。
 */
@Serializable
data class CreatePlanRequest(
    val type: String,
    val createdBy: String,
    val name: String,
    val description: String = "",
    val targetProjectId: String? = null,
    val baseProjectRevisionId: String? = null,
    /** 合意形成ルール (docs/design/29-agreement-rule.md)。省略時は RECORD_ONLY (判断は記録のみ)。 */
    val agreementRule: String? = null,
)

@Serializable
data class InvitePlannerRequest(val activityId: String, val invitedByActivityId: String? = null)

@Serializable
data class AcceptInvitationRequest(val role: String? = null)

@Serializable
data class AddPlanRevisionRequest(
    val plannerId: String,
    val definition: PlanDefinitionJson,
    val rationale: String = "",
)

@Serializable
data class FinalizePlanRequest(val revisionId: String)

@Serializable
data class PlanStatusRequest(val status: String, val reason: String = "")

@Serializable
data class PlanDecisionJson(val status: String = "ok")

@Serializable
data class PlanApplyResponse(
    val planId: String,
    val projectId: String,
    val projectRevisionId: String,
    val revision: Long,
    val created: Boolean,
)

@Serializable
private data class PlanApiError(val error: String)

internal fun PlanDefinitionJson.toModel(): ProjectDefinition = ProjectDefinition(
    name = name,
    description = description,
    parentProjectId = parentProjectId?.let(::ProjectId),
    parentActivityId = parentActivityId?.let { runCatching { ActivityId(it) }.getOrNull() },
    requirements = requirements.map { Requirement(it.title, it.detail) },
    architecture = architecture,
    scope = scope,
    strategy = strategy,
    participants = participants.map { ParticipantPlan(ActivityId(it.activityId), it.role) },
    budget = budgetMinor?.let { Money(it, currency) },
    milestones = milestones.map { Milestone(it.name, it.target) },
    completionCriteria = completionCriteria,
    risks = risks.map { Risk(it.description, it.mitigation) },
)

private fun ProjectDefinition.toJson(): PlanDefinitionJson = PlanDefinitionJson(
    name = name,
    description = description,
    parentProjectId = parentProjectId?.value,
    parentActivityId = parentActivityId?.value,
    requirements = requirements.map { PlanRequirementJson(it.title, it.detail) },
    architecture = architecture,
    scope = scope,
    strategy = strategy,
    participants = participants.map { PlanParticipantJson(it.activityId.value, it.role) },
    budgetMinor = budget?.amountMinor,
    currency = budget?.currency ?: "JPY",
    milestones = milestones.map { PlanMilestoneJson(it.name, it.target) },
    completionCriteria = completionCriteria,
    risks = risks.map { PlanRiskJson(it.description, it.mitigation) },
)

private fun Plan.toJson(projects: ProjectStore): PlanJson = PlanJson(
    id = id.value,
    createdBy = createdBy.value,
    type = type.name,
    targetProjectId = targetProjectId?.value,
    baseProjectRevisionId = baseProjectRevisionId?.value,
    activeRevisionId = activeRevisionId?.value,
    name = name,
    description = description,
    status = status.name,
    agreementRule = agreementRule.name,
    appliedProjectId = activeRevisionId?.let { projects.revisionBySourcePlanRevision(it)?.projectId?.value },
    createdAt = createdAt.toString(),
    updatedAt = updatedAt.toString(),
)

private fun Planner.toJson(): PlanPlannerJson = PlanPlannerJson(
    id = id.value,
    planId = planId.value,
    activityId = activityId.value,
    role = role,
    status = status.name,
    joinedAt = joinedAt.toString(),
    leftAt = leftAt?.toString(),
)

private fun PlanInvitation.toJson(planName: String? = null): PlanInvitationJson {
    val inviter = invitedBy
    val inviterJson = when (inviter) {
        is EntityRef.Activity -> EntityRefJson("ACTIVITY", inviter.id.value)
        is EntityRef.Order -> EntityRefJson("ORDER", inviter.id.value)
        is EntityRef.Task -> EntityRefJson("TASK", inviter.id.value)
    }
    return PlanInvitationJson(
        id = id.value,
        planId = planId.value,
        activityId = activityId.value,
        invitedBy = inviterJson,
        status = status.name,
        createdAt = createdAt.toString(),
        planName = planName,
    )
}

private fun PlanMessage.toJson(): PlanMessageJson = PlanMessageJson(
    id = id.value,
    planId = planId.value,
    senderPlannerId = senderPlannerId.value,
    recipientPlannerId = recipientPlannerId?.value,
    content = content,
    createdAt = createdAt.toString(),
)

private fun PlanRevision.toJson(): PlanRevisionJson = PlanRevisionJson(
    id = id.value,
    planId = planId.value,
    revision = revision,
    definition = definition.toJson(),
    rationale = rationale,
    createdBy = createdBy.value,
    createdAt = createdAt.toString(),
)

private fun Project.toJson(): PlanProjectJson = PlanProjectJson(
    id = id.value,
    parentId = parentId?.value,
    parentActivityId = parentActivityId?.value,
    currentRevisionId = currentRevisionId?.value,
    status = status.name,
    createdAt = createdAt.toString(),
    updatedAt = updatedAt.toString(),
)

private fun ProjectRevision.toJson(): PlanProjectRevisionJson = PlanProjectRevisionJson(
    id = id.value,
    projectId = projectId.value,
    sourcePlanId = sourcePlanId.value,
    sourcePlanRevisionId = sourcePlanRevisionId.value,
    previousRevisionId = previousRevisionId?.value,
    revision = revision,
    definition = definition.toJson(),
    createdAt = createdAt.toString(),
)

private fun PlanJudgement.toJson(): PlanJudgementJson = PlanJudgementJson(
    id = id.value,
    planId = planId.value,
    revisionId = revisionId.value,
    plannerId = plannerId.value,
    verdict = verdict.name,
    comment = comment,
    createdAt = createdAt.toString(),
)

private fun JudgementSummary.toJson(): PlanJudgementSummaryJson = PlanJudgementSummaryJson(
    revisionId = revisionId.value,
    approved = approved.map { it.value },
    rejected = rejected.map { it.value },
    pending = pending.map { it.value },
)

private fun PlannerMemory.toJson(): PlannerMemoryJson = PlannerMemoryJson(
    id = id.value,
    planId = planId.value,
    plannerId = plannerId.value,
    content = content,
    createdAt = createdAt.toString(),
)

private fun PlannerContext.toJson(projects: ProjectStore): PlanPlannerContextJson = PlanPlannerContextJson(
    plan = plan.toJson(projects),
    planner = planner.toJson(),
    planners = planners.map { it.toJson() },
    activeRevision = activeRevision?.toJson(),
    targetProject = targetProject?.toJson(),
    messages = messages.map { it.toJson() },
    memories = memories.map { it.toJson() },
)

private fun PlannerCost.toJson(): PlannerCostJson = PlannerCostJson(
    id = id.value,
    planId = planId.value,
    plannerId = plannerId.value,
    activityId = activityId.value,
    amountMinor = amount.amountMinor,
    currency = amount.currency,
    costType = costType.name,
    note = note,
    createdAt = createdAt.toString(),
)

private fun CostTotal.toJson(): PlanCostTotalJson = PlanCostTotalJson(currency, amountMinor, entries)

private fun PlanAuditEvent.toJson(): PlanAuditEventJson = PlanAuditEventJson(
    id = id.value,
    planId = planId?.value,
    projectId = projectId?.value,
    action = action.name,
    reason = reason,
    detail = detail,
    actorActivityId = actorActivityId,
    occurredAt = occurredAt.toString(),
)

private fun Refusal.httpStatus(): HttpStatusCode = when (this) {
    Refusal.NOT_FOUND -> HttpStatusCode.NotFound
    Refusal.ACTING_MISMATCH -> HttpStatusCode.Forbidden
    Refusal.ALREADY_EXISTS, Refusal.REVISION_MISMATCH, Refusal.CYCLIC_DEPENDENCY,
    Refusal.WRONG_STATUS, Refusal.INVALID_TARGET, Refusal.NO_ACTIVE_PLANNERS, Refusal.AGREEMENT_NOT_MET,
    Refusal.NO_BASE_REVISION, Refusal.PROJECT_MISMATCH, Refusal.INSUFFICIENT_BUDGET,
    -> HttpStatusCode.Conflict
    else -> HttpStatusCode.BadRequest
}

/**
 * 本人操作の主体 (docs/design/23-acting-activity.md)。
 * Planner と 1:1 の操作 (招待の応答・離脱・Revision の提案・議論の送信) では、
 * 対象の Planner / 招待に対応する Activity をヘッダで示し、サーバが一致を検査する。
 * 権限判定は従来どおり ORDER_MANAGE (仕様 §20 の未確定事項に依存しないため)。
 */
private const val ACTING_ACTIVITY_HEADER = "X-Acting-Activity"

private fun ApplicationCall.actingActivityId(): String? = request.headers[ACTING_ACTIVITY_HEADER]

/**
 * 本人操作の前処理。[expected] が null のとき (対象が見つからなかったとき) は呼び出し側で 404 を出す。
 * ヘッダが無ければ 400 (ACTING_REQUIRED)、対象と一致しなければ 403 (ACTING_MISMATCH)。
 * false のときは応答済み。
 */
private suspend fun ApplicationCall.checkActing(expected: String?): Boolean {
    if (expected == null) return true
    val header = actingActivityId()
    if (header == null) {
        respond(HttpStatusCode.BadRequest, PlanApiError(Refusal.ACTING_REQUIRED.name))
        return false
    }
    if (header != expected) {
        respond(HttpStatusCode.Forbidden, PlanApiError(Refusal.ACTING_MISMATCH.name))
        return false
    }
    return true
}

/** 監査ログに残す操作主体。通常モードは選択中の User Activity、特権モード・LEGACY は null (偽装しない、docs/design/23)。 */
private fun OperationContext.auditActor(): String? =
    if (mode == OperationMode.NORMAL) actingActivity?.id?.value else null

/** 認証と権限。false のときは応答済みなので、呼び出し側はそのまま return する。 */
private suspend fun ApplicationCall.authorized(
    identity: TaskApiIdentity,
    guard: PermissionGuard,
    permission: Permission,
    route: String,
    operations: OperationContextService? = null,
): Boolean {
    val principal = identity.principal(request.headers)
    if (principal == null) {
        respond(HttpStatusCode.Unauthorized, PlanApiError("unauthorized"))
        return false
    }
    if (!guard.permits(principal, permission, route)) {
        respond(HttpStatusCode.Forbidden, PlanApiError("forbidden"))
        return false
    }
    if (resolveOperation(principal, guard, operations) == null) return false
    return true
}

/** 操作コンテキスト (V87)。LEGACY では従来の X-Acting-Activity 検査、NORMAL では選択中の User Activity と一致、PRIVILEGED は上書き。 */
private suspend fun ApplicationCall.checkPlanActing(operation: OperationContext, expected: String?): Boolean {
    if (expected == null) return true
    return when (operation.mode) {
        OperationMode.PRIVILEGED -> true
        OperationMode.NORMAL -> {
            if (operation.actingActivity?.id?.value == expected) true else {
                respond(HttpStatusCode.Forbidden, PlanApiError(Refusal.ACTING_MISMATCH.name))
                false
            }
        }
        OperationMode.LEGACY -> checkActing(expected)
    }
}

/** NORMAL では選択中の User Activity が Plan の作成者か Planner のときだけ操作・閲覧できる。 */
private suspend fun ApplicationCall.planScopeAllows(
    operation: OperationContext,
    plans: PlanManager,
    plan: net.kigawa.kivra.core.plan.Plan?,
): Boolean {
    if (operation.mode != OperationMode.NORMAL) return true
    if (plan == null) return true
    val acting = operation.actingActivity?.id ?: return false
    val participant = plan.createdBy == acting || plans.plannersOf(plan.id).any { it.activityId == acting }
    if (!participant) {
        respond(HttpStatusCode.Forbidden, PlanApiError("forbidden_scope"))
        return false
    }
    return true
}

private suspend fun ApplicationCall.requirePlanActing(operation: OperationContext, expected: String): Boolean {
    if (operation.mode == OperationMode.PRIVILEGED) return true
    if (operation.mode != OperationMode.NORMAL) return true
    if (operation.actingActivity?.id?.value == expected) return true
    respond(HttpStatusCode.Forbidden, PlanApiError(Refusal.ACTING_MISMATCH.name))
    return false
}

/**
 * 通常モードで Plan の定義が参照する親 Project / 親 Activity も選択中 User Activity の範囲内かを検査する。
 * Plan は選択中 Activity のもの (participant) でも、その定義で範囲外の親へ Project を作る/付け替えることは許さない。
 */
private suspend fun ApplicationCall.planDefinitionScopeAllows(
    operation: OperationContext,
    operations: OperationContextService?,
    definition: ProjectDefinition,
): Boolean {
    if (operation.mode != OperationMode.NORMAL || operations == null) return true
    val scope = operations.scope(operation)
    val parentActivity = definition.parentActivityId
    if (parentActivity != null && !scope.allowsActivity(parentActivity)) {
        respond(HttpStatusCode.Forbidden, PlanApiError("forbidden_scope"))
        return false
    }
    val parentProject = definition.parentProjectId
    if (parentProject != null && !scope.allowsProject(parentProject.value)) {
        respond(HttpStatusCode.Forbidden, PlanApiError("forbidden_scope"))
        return false
    }
    return true
}

private suspend fun ApplicationCall.refuse(reason: Refusal) {
    respond(reason.httpStatus(), PlanApiError(reason.name))
}

private suspend fun ApplicationCall.respondDecision(decision: Decision) {
    when (decision) {
        is Decision.Allowed -> respond(HttpStatusCode.OK, PlanDecisionJson())
        is Decision.Refused -> refuse(decision.reason)
    }
}

private fun ApplicationCall.planId(): PlanId = PlanId(pathParam("id").orEmpty())

private fun ApplicationCall.projectIdOrNull(): ProjectId? =
    runCatching { ProjectId(pathParam("id").orEmpty()) }.getOrNull()

internal fun Route.configurePlanRoutes(
    plans: PlanManager,
    projects: ProjectStore,
    activities: ActivityStore,
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
    operations: OperationContextService? = null,
) {
    /** Plan 作成 (§5.1)。REPLAN の基準 Revision の一致はサーバで検査する (docs/design/20 §4.2、docs/design/28)。 */
    post("/api/plans") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_create", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val body = call.receive<CreatePlanRequest>()
        val type = runCatching { PlanType.valueOf(body.type.uppercase()) }.getOrNull()
        if (type == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("unknown plan type"))
            return@post
        }
        val creatorId = runCatching { ActivityId(body.createdBy) }.getOrNull()
        if (creatorId == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid createdBy"))
            return@post
        }
        if (activities.get(creatorId) == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        if (!call.requirePlanActing(operation, creatorId.value)) return@post
        val target = body.targetProjectId?.let { runCatching { ProjectId(it) }.getOrNull() }
        if (body.targetProjectId != null && target == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid targetProjectId"))
            return@post
        }
        if (target != null && !call.requireProjectScope(operations, target.value)) return@post
        val base = body.baseProjectRevisionId?.let(::ProjectRevisionId)
        val agreementRule = body.agreementRule?.let {
            runCatching { PlanAgreementRule.valueOf(it.uppercase()) }.getOrNull()
        }
        if (body.agreementRule != null && agreementRule == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("unknown agreementRule"))
            return@post
        }
        when (
            val result = plans.createPlan(
                createdBy = creatorId,
                type = type,
                name = body.name,
                description = body.description,
                targetProjectId = target,
                baseProjectRevisionId = base,
                agreementRule = agreementRule ?: PlanAgreementRule.RECORD_ONLY,
            )
        ) {
            is PlanCreationResult.Created -> call.respond(HttpStatusCode.Created, result.plan.toJson(projects))
            is PlanCreationResult.Refused -> call.refuse(result.reason)
        }
    }

    get("/api/plans") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_list", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val createdBy = call.request.queryParameters["createdBy"]
        // 参加中の一覧 (docs/design/21 §2.5)。createdBy と併用も可 (作成かつ参加)。
        val plannerActivityId = call.request.queryParameters["plannerActivityId"]
        if (operation.mode == OperationMode.NORMAL) {
            val acting = operation.actingActivity?.id
            if ((!createdBy.isNullOrBlank() && createdBy != acting?.value) ||
                (!plannerActivityId.isNullOrBlank() && plannerActivityId != acting?.value)
            ) {
                call.respond(HttpStatusCode.Forbidden, PlanApiError("forbidden_scope"))
                return@get
            }
        }
        val list = when {
            !createdBy.isNullOrBlank() -> plans.createdBy(ActivityId(createdBy))
            else -> plans.all()
        }.filter { plan ->
            plannerActivityId.isNullOrBlank() ||
                plans.plannersOf(plan.id).any { it.activityId.value == plannerActivityId }
        }
        val scopedList = if (operation.mode == OperationMode.NORMAL) {
            val acting = operation.actingActivity?.id
            list.filter { p -> p.createdBy == acting || plans.plannersOf(p.id).any { it.activityId == acting } }
        } else {
            list
        }
        call.respond(scopedList.map { it.toJson(projects) })
    }

    /** ある Activity が受けた招待 (「招待待ち」)。`GET /api/invitations?activityId=&pending=`。 */
    get("/api/invitations") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_invitation_list", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val activityId = call.request.queryParameters["activityId"]
        if (activityId.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("activityId is required"))
            return@get
        }
        if (!call.requirePlanActing(operation, activityId)) return@get
        val pendingOnly = call.request.queryParameters["pending"]?.lowercase() != "false"
        call.respond(
            plans.invitationsFor(ActivityId(activityId), pendingOnly).map { invitation ->
                // 通常モードは requirePlanActing で activityId が選択中 User Activity と一致している。
                // 特権 / LEGACY は全 Plan を読めるため、招待対象者への最小メタデータとして Plan 名だけを付ける。
                invitation.toJson(plans.get(invitation.planId)?.name)
            },
        )
    }

    get("/api/plans/{id}") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_get", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val plan = plans.get(call.planId())
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        call.respond(plan.toJson(projects))
    }

    post("/api/plans/{id}/invitations") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_invite", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        val body = call.receive<InvitePlannerRequest>()
        val activityId = runCatching { ActivityId(body.activityId) }.getOrNull()
        if (activityId == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid activityId"))
            return@post
        }
        if (activities.get(activityId) == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        // 通常モードで招待できるのは選択中 User Activity の配下の Activity だけ (通常の範囲検査)。
        // 特権モードは全 Activity を管理操作として招待できる。範囲外への招待は UI だけでなくサーバでも拒否する。
        if (operation.mode == OperationMode.NORMAL && operations != null) {
            if (!operations.scope(operation).allowsActivity(activityId)) {
                call.respond(HttpStatusCode.Forbidden, PlanApiError("forbidden_scope"))
                return@post
            }
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@post
        val invitedBy = body.invitedByActivityId?.let { runCatching { ActivityId(it) }.getOrNull() }
            ?: if (operation.mode == OperationMode.NORMAL) operation.actingActivity?.id ?: plan.createdBy else plan.createdBy
        if (!call.requirePlanActing(operation, invitedBy.value)) return@post
        when (val result = plans.invite(planId, activityId, EntityRef.Activity(invitedBy))) {
            is net.kigawa.kivra.core.plan.PlanInvitationResult.Created ->
                call.respond(HttpStatusCode.Created, result.invitation.toJson(plan.name))
            is net.kigawa.kivra.core.plan.PlanInvitationResult.Refused -> call.refuse(result.reason)
        }
    }

    /** 招待を 1 件だけ読む (`#/invitations/<invitationId>` の入口)。planId を知らなくても開ける。 */
    get("/api/invitations/{invitationId}") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_invitation_get", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val invitationId = PlanInvitationId(call.pathParam("invitationId").orEmpty())
        val invitation = plans.invitation(invitationId)
        if (invitation == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (operation.mode == OperationMode.NORMAL) {
            val acting = operation.actingActivity?.id
            val plan = plans.get(invitation.planId)
            val participant = plan != null && (plan.createdBy == acting || plans.plannersOf(plan.id).any { it.activityId == acting })
            if (invitation.activityId != acting && !participant) {
                call.respond(HttpStatusCode.Forbidden, PlanApiError("forbidden_scope"))
                return@get
            }
        }
        // ここに来る通常モードは招待対象者本人か Plan 参加者。Plan 名だけを最小メタデータとして返す。
        call.respond(invitation.toJson(plans.get(invitation.planId)?.name))
    }

    get("/api/plans/{id}/invitations") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_invitations", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        call.respond(plans.invitationsOf(planId).map { it.toJson(plan.name) })
    }

    get("/api/plans/{id}/planners") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_planners", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        call.respond(plans.plannersOf(planId).map { it.toJson() })
    }

    post("/api/plans/{id}/invitations/{invitationId}/accept") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_invitation_accept", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val invitationId = PlanInvitationId(call.pathParam("invitationId").orEmpty())
        val invitation = plans.invitation(invitationId)
        if (invitation == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        // 承諾は招待された Activity の意思 (docs/design/23)。
        if (!call.checkPlanActing(operation, invitation.activityId.value)) return@post
        val role = runCatching { call.receive<AcceptInvitationRequest>().role }.getOrNull()
        call.respondDecision(plans.acceptInvitation(invitationId, role))
    }

    post("/api/plans/{id}/invitations/{invitationId}/decline") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_invitation_decline", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val invitationId = PlanInvitationId(call.pathParam("invitationId").orEmpty())
        val invitation = plans.invitation(invitationId)
        if (invitation == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        if (!call.checkPlanActing(operation, invitation.activityId.value)) return@post
        call.respondDecision(plans.declineInvitation(invitationId))
    }

    /** 招待の取消 (docs/design/21 §2.5)。PENDING からのみ。承諾後は離脱で扱う。 */
    post("/api/plans/{id}/invitations/{invitationId}/revoke") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_invitation_revoke", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val invitationId = PlanInvitationId(call.pathParam("invitationId").orEmpty())
        val scopedInvitation = plans.invitation(invitationId)
        if (operation.mode == OperationMode.NORMAL) {
            val plan = scopedInvitation?.let { plans.get(it.planId) }
            if (plan != null) {
                if (!call.planScopeAllows(operation, plans, plan)) return@post
            } else if (operation.actingActivity == null) {
                call.respond(HttpStatusCode.Forbidden, PlanApiError("forbidden_scope"))
                return@post
            }
        }
        call.respondDecision(plans.revokeInvitation(invitationId))
    }

    post("/api/plans/{id}/planners/{plannerId}/leave") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_planner_leave", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val plannerId = PlannerId(call.pathParam("plannerId").orEmpty())
        val planner = plans.planner(plannerId)
        if (planner == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        // 離脱は本人 (対応する Activity) の操作 (docs/design/23)。参加解除 (remove) は運用者の操作なので不要。
        if (!call.checkPlanActing(operation, planner.activityId.value)) return@post
        if (!call.planScopeAllows(operation, plans, plans.get(planner.planId))) return@post
        call.respondDecision(plans.leave(plannerId))
    }

    post("/api/plans/{id}/planners/{plannerId}/remove") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_planner_remove", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val plannerId = PlannerId(call.pathParam("plannerId").orEmpty())
        val scopedPlanner = plans.planner(plannerId)
        if (!call.planScopeAllows(operation, plans, scopedPlanner?.let { plans.get(it.planId) })) return@post
        call.respondDecision(plans.remove(plannerId))
    }

    post("/api/plans/{id}/revisions") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_revision_add", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val body = call.receive<AddPlanRevisionRequest>()
        val author = plans.planner(PlannerId(body.plannerId))
        if (author == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        // 提案は提案する Planner の意思 (docs/design/23)。
        if (!call.checkPlanActing(operation, author.activityId.value)) return@post
        val plan = plans.get(planId)
        val targetProject = plan?.targetProjectId
        if (targetProject != null && !call.requireProjectScope(operations, targetProject.value)) return@post
        if (!call.planScopeAllows(operation, plans, plan)) return@post
        val definition = body.definition.toModel()
        if (!call.planDefinitionScopeAllows(operation, operations, definition)) return@post
        val result = plans.addRevision(
            planId,
            PlannerId(body.plannerId),
            definition,
            body.rationale,
        )
        when (result) {
            is PlanRevisionResult.Created -> call.respond(HttpStatusCode.Created, result.revision.toJson())
            is PlanRevisionResult.Refused -> call.refuse(result.reason)
        }
    }

    /** Plan 内の議論 (Discussion)。確定後も読める (履歴)。 */
    get("/api/plans/{id}/messages") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_messages", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        call.respond(plans.messagesOf(planId).map { it.toJson() })
    }

    /** 議論への書き込み。送信者は書き込める状態の Planner で、確定後の計画には書けない (§11, docs/design/22)。 */
    post("/api/plans/{id}/messages") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_message_send", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val body = call.receive<SendPlanMessageRequest>()
        val sender = plans.planner(PlannerId(body.senderPlannerId))
        if (sender == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        // 送信は送信する Planner の意思 (docs/design/23)。
        if (!call.checkPlanActing(operation, sender.activityId.value)) return@post
        when (
            val result = plans.sendMessage(
                planId = planId,
                senderPlannerId = PlannerId(body.senderPlannerId),
                content = body.content,
                recipientPlannerId = body.recipientPlannerId?.let(::PlannerId),
            )
        ) {
            is net.kigawa.kivra.core.plan.PlanMessageResult.Created ->
                call.respond(HttpStatusCode.Created, result.message.toJson())
            is net.kigawa.kivra.core.plan.PlanMessageResult.Refused -> call.refuse(result.reason)
        }
    }

    /**
     * Planner のコンテキスト (docs/design/26-plan-context-memory.md、仕様 §6.2 Context)。
     * Plan の状態・参加者・Active Revision・対象 Project・議論・この Planner の作業メモを合成して返す。
     */
    get("/api/plans/{id}/planners/{plannerId}/context") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_planner_context", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        val plannerId = PlannerId(call.pathParam("plannerId").orEmpty())
        val context = plans.contextOf(planId, plannerId)
        if (context == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        call.respond(context.toJson(projects))
    }

    /** Planner の作業メモ (docs/design/26-plan-context-memory.md)。確定後も読める (履歴)。 */
    get("/api/plans/{id}/planners/{plannerId}/memory") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_planner_memory", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        val plannerId = PlannerId(call.pathParam("plannerId").orEmpty())
        val planner = plans.planner(plannerId)
        if (planner == null || planner.planId != planId) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        call.respond(plans.memoriesOf(planId, plannerId).map { it.toJson() })
    }

    /**
     * Planner の作業メモの追加。書けるのは書き込める状態の Planner で、確定後は書けない
     * (§6.2 Memory、docs/design/26)。書き込みはその Planner の本人操作 (docs/design/23)。
     */
    post("/api/plans/{id}/planners/{plannerId}/memory") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_planner_memory_add", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@post
        val plannerId = PlannerId(call.pathParam("plannerId").orEmpty())
        val planner = plans.planner(plannerId)
        if (planner == null || planner.planId != planId) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        if (!call.checkPlanActing(operation, planner.activityId.value)) return@post
        val body = runCatching { call.receive<SavePlannerMemoryRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid body"))
            return@post
        }
        when (val result = plans.addMemory(planId, plannerId, body.content)) {
            is PlanMemoryResult.Created -> call.respond(HttpStatusCode.Created, result.memory.toJson())
            is PlanMemoryResult.Refused -> call.refuse(result.reason)
        }
    }

    /** 計画策定費用 (docs/design/25-plan-cost.md)。Planner ごとの合計・全体の合計・記録の一覧。 */
    get("/api/plans/{id}/costs") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_costs", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        val byPlanner = plans.costTotalsByPlanner(planId)
        call.respond(
            PlanCostsJson(
                planners = plans.plannersOf(planId).mapNotNull { planner ->
                    byPlanner[planner.id]?.let { totals ->
                        PlanPlannerCostsJson(planner.id.value, planner.activityId.value, totals.map { it.toJson() })
                    }
                },
                total = plans.costTotals(planId).map { it.toJson() },
                costs = plans.costsOf(planId).map { it.toJson() },
            ),
        )
    }

    /**
     * Planner の計画策定費用を記録する (運用者。docs/design/25-plan-cost.md)。
     * 費用は Planner の対応 Activity の予算から消費する (足りないと 409 INSUFFICIENT_BUDGET)。
     */
    post("/api/plans/{id}/planners/{plannerId}/costs") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_planner_cost_add", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@post
        val plannerId = PlannerId(call.pathParam("plannerId").orEmpty())
        if (plans.planner(plannerId) == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        val body = runCatching { call.receive<RecordPlannerCostRequest>() }.getOrNull()
        val costType = body?.let { runCatching { CostType.valueOf(it.costType.uppercase()) }.getOrNull() }
        if (body == null || costType == null || body.currency.isBlank() || body.amountMinor <= 0) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid cost"))
            return@post
        }
        when (
            val result = plans.recordPlannerCost(
                planId,
                plannerId,
                Money(body.amountMinor, body.currency),
                costType,
                body.note,
            )
        ) {
            is PlanCostResult.Created -> call.respond(HttpStatusCode.Created, result.cost.toJson())
            is PlanCostResult.Refused -> call.refuse(result.reason)
        }
    }

    /** 監査ログ (docs/design/24-plan-audit.md)。順序は (occurredAt, id) 昇順。確定・適用の後も読める。 */
    get("/api/plans/{id}/audit") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_audit", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        call.respond(plans.auditEventsOf(planId).map { it.toJson() })
    }

    get("/api/plans/{id}/revisions") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_revisions", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        call.respond(plans.revisionsOf(planId).map { it.toJson() })
    }

    /** Revision への Planner の判断 (docs/design/27-plan-judgement.md)。集計と履歴を返す。 */
    get("/api/plans/{id}/revisions/{revisionId}/judgements") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_judgements", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@get
        val revisionId = PlanRevisionId(call.pathParam("revisionId").orEmpty())
        if (plans.revisionsOf(planId).none { it.id == revisionId }) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        call.respond(
            PlanJudgementsJson(
                summary = plans.judgementSummary(planId, revisionId).toJson(),
                judgements = plans.judgementsOf(planId, revisionId).map { it.toJson() },
            ),
        )
    }

    /**
     * Planner の判断を Revision に記録する (docs/design/27)。書き込みはその Planner の本人操作 (docs/design/23)。
     * 一時停止中・確定後の Plan、提案できない状態の Planner は拒否する。
     */
    post("/api/plans/{id}/revisions/{revisionId}/judgements") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_judge", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (plan == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        if (!call.planScopeAllows(operation, plans, plan)) return@post
        val revisionId = PlanRevisionId(call.pathParam("revisionId").orEmpty())
        if (plans.revisionsOf(planId).none { it.id == revisionId }) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        val body = runCatching { call.receive<JudgePlanRevisionRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid body"))
            return@post
        }
        val plannerId = runCatching { PlannerId(body.plannerId) }.getOrNull()
        val planner = plannerId?.let { plans.planner(it) }
        if (planner == null || planner.planId != planId) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@post
        }
        val verdict = runCatching { JudgementVerdict.valueOf(body.verdict.uppercase()) }.getOrNull()
        if (verdict == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("unknown verdict"))
            return@post
        }
        // 判断はその Planner の意思 (docs/design/23)。
        if (!call.checkPlanActing(operation, planner.activityId.value)) return@post
        when (val result = plans.judge(planId, revisionId, planner.id, verdict, body.comment)) {
            is PlanJudgementResult.Created -> call.respond(HttpStatusCode.Created, result.judgement.toJson())
            is PlanJudgementResult.Refused -> call.refuse(result.reason)
        }
    }

    post("/api/plans/{id}/review") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_review", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        if (!call.planScopeAllows(operation, plans, plans.get(planId))) return@post
        call.respondDecision(plans.openReview(planId, actorActivityId = operation.auditActor()))
    }

    post("/api/plans/{id}/finalize") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_finalize", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val body = call.receive<FinalizePlanRequest>()
        val planId = call.planId()
        if (!call.planScopeAllows(operation, plans, plans.get(planId))) return@post
        call.respondDecision(plans.finalize(planId, PlanRevisionId(body.revisionId), actorActivityId = operation.auditActor()))
    }

    post("/api/plans/{id}/apply") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_apply", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val planId = call.planId()
        val plan = plans.get(planId)
        if (!call.planScopeAllows(operation, plans, plan)) return@post
        if (plan != null) {
            val targetProject = plan.targetProjectId
            if (targetProject != null && !call.requireProjectScope(operations, targetProject.value)) return@post
            val activeId = plan.activeRevisionId
            val active = plans.revisionsOf(planId).firstOrNull { it.id == activeId }
            if (active != null && !call.planDefinitionScopeAllows(operation, operations, active.definition)) return@post
        }
        when (val result = plans.apply(planId, actorActivityId = operation.auditActor())) {
            is PlanApplyResult.Applied -> call.respond(
                if (result.created) HttpStatusCode.Created else HttpStatusCode.OK,
                PlanApplyResponse(
                    planId = planId.value,
                    projectId = result.project.id.value,
                    projectRevisionId = result.revision.id.value,
                    revision = result.revision.revision,
                    created = result.created,
                ),
            )
            is PlanApplyResult.Refused -> call.refuse(result.reason)
        }
    }

    post("/api/plans/{id}/status") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_status", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val body = call.receive<PlanStatusRequest>()
        val status = runCatching { PlanStatus.valueOf(body.status.uppercase()) }.getOrNull()
        if (status == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("unknown status"))
            return@post
        }
        val planId = call.planId()
        if (!call.planScopeAllows(operation, plans, plans.get(planId))) return@post
        call.respondDecision(plans.changeStatus(planId, status, reason = body.reason, actorActivityId = operation.auditActor()))
    }

    get("/api/plan-projects/{id}") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_project_get", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val projectId = call.projectIdOrNull()
        if (projectId == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid project id"))
            return@get
        }
        val project = projects.get(projectId)
        if (project == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.requireProjectScope(operations, projectId.value)) return@get
        call.respond(project.toJson())
    }

    get("/api/plan-projects/{id}/children") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_project_children", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val projectId = call.projectIdOrNull()
        if (projectId == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid project id"))
            return@get
        }
        if (!call.requireProjectScope(operations, projectId.value)) return@get
        call.respond(
            projects.childrenOf(projectId)
                .filter { operations?.scope(call.operationContextOrLegacy())?.allowsProject(it.id.value) ?: true }
                .map { it.toJson() },
        )
    }

    /** Project の監査ログ (生成・改変・状態変更、docs/design/24-plan-audit.md)。 */
    get("/api/plan-projects/{id}/audit") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_project_audit", operations)) return@get
        call.operationContextOrLegacy()
        val projectId = call.projectIdOrNull()
        if (projectId == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid project id"))
            return@get
        }
        if (projects.get(projectId) == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.requireProjectScope(operations, projectId.value)) return@get
        call.respond(plans.projectAuditEvents(projectId).map { it.toJson() })
    }

    get("/api/plan-projects/{id}/revisions") {
        if (!call.authorized(identity, guard, Permission.READ, "plan_project_revisions", operations)) return@get
        val operation = call.operationContextOrLegacy()
        val projectId = call.projectIdOrNull()
        if (projectId == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid project id"))
            return@get
        }
        if (projects.get(projectId) == null) {
            call.respond(HttpStatusCode.NotFound, PlanApiError(Refusal.NOT_FOUND.name))
            return@get
        }
        if (!call.requireProjectScope(operations, projectId.value)) return@get
        call.respond(projects.revisionsOf(projectId).map { it.toJson() })
    }

    post("/api/plan-projects/{id}/status") {
        if (!call.authorized(identity, guard, Permission.ORDER_MANAGE, "plan_project_status", operations)) return@post
        val operation = call.operationContextOrLegacy()
        val projectId = call.projectIdOrNull()
        if (projectId == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("invalid project id"))
            return@post
        }
        val body = call.receive<PlanStatusRequest>()
        val status = runCatching { ProjectStatus.valueOf(body.status.uppercase()) }.getOrNull()
        if (status == null) {
            call.respond(HttpStatusCode.BadRequest, PlanApiError("unknown status"))
            return@post
        }
        if (!call.requireProjectScope(operations, projectId.value)) return@post
        call.respondDecision(
            plans.changeProjectStatus(projectId, status, reason = body.reason, actorActivityId = operation.auditActor()),
        )
    }
}
