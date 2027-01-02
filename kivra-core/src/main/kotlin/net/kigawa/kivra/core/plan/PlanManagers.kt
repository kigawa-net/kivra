package net.kigawa.kivra.core.plan

import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStore
import net.kigawa.kivra.core.hierarchy.BudgetManager
import net.kigawa.kivra.core.hierarchy.CostTotal
import net.kigawa.kivra.core.hierarchy.CostType
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Money
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.allowed
import net.kigawa.kivra.core.hierarchy.refused

/** 作成の結果。ID はサーバー側で採番するため、成功時だけ値を返す。 */
sealed interface PlanCreationResult {
    data class Created(val plan: Plan) : PlanCreationResult
    data class Refused(val reason: Refusal) : PlanCreationResult
}

sealed interface PlanRevisionResult {
    data class Created(val revision: PlanRevision) : PlanRevisionResult
    data class Refused(val reason: Refusal) : PlanRevisionResult
}

/** 適用の結果。同じ確定 Revision の再適用は [Applied.created] = false で既存を返す (§19 Idempotency)。 */
/** 議論への書き込みの結果。ID はサーバー側で採番する。 */
sealed interface PlanMessageResult {
    data class Created(val message: PlanMessage) : PlanMessageResult
    data class Refused(val reason: Refusal) : PlanMessageResult
}

/** 招待の結果。ID はサーバー側で採番するため、成功時だけ値を返す (一覧の「最後」に頼らない)。 */
sealed interface PlanInvitationResult {
    data class Created(val invitation: PlanInvitation) : PlanInvitationResult
    data class Refused(val reason: Refusal) : PlanInvitationResult
}

sealed interface PlanApplyResult {
    data class Applied(
        val project: Project,
        val revision: ProjectRevision,
        val created: Boolean,
    ) : PlanApplyResult

    data class Refused(val reason: Refusal) : PlanApplyResult
}

/**
 * Plan の作成・招待・参加・離脱・Revision・確定を担う (§5〜§8, §14)。
 *
 * 認可は「その Plan の Planner か」だけをここで判定する。Activity が保持する
 * 権限の合成は行わず (§12)、確定と Project への反映の認可は呼び出し側
 * (REST / Control Plane) が別に検査する。
 */
class PlanManager(
    private val plans: PlanStore,
    private val planners: PlannerStore,
    private val invitations: PlanInvitationStore,
    private val revisions: PlanRevisionStore,
    private val projects: ProjectStore,
    private val clock: Clock = Clock.systemUTC(),
    private val newPlanId: () -> String = { UUID.randomUUID().toString() },
    private val newPlannerId: () -> String = { UUID.randomUUID().toString() },
    private val newInvitationId: () -> String = { UUID.randomUUID().toString() },
    private val newRevisionId: () -> String = { UUID.randomUUID().toString() },
    private val newProjectRevisionId: () -> String = { UUID.randomUUID().toString() },
    private val newProjectId: () -> String = { newUlid(clock.instant()) },
    private val newMessageId: () -> String = { UUID.randomUUID().toString() },
    /** Plan 内の議論 (Discussion)。指定しないときはテスト用のインメモリ。本番配線は DB Store を渡す。 */
    private val messages: PlanMessageStore = InMemoryPlanMessageStore(),
    /** 親 Activity 指定の存在確認に使う。未配線のときは parentActivityId 付きの定義を拒否する (fail-closed)。 */
    private val activities: ActivityStore? = null,
    /** 監査ログ (docs/design/24-plan-audit.md)。本番配線は DB Store を渡す。 */
    private val audit: PlanAuditStore = InMemoryPlanAuditStore(),
    private val newAuditId: () -> String = { UUID.randomUUID().toString() },
    /** 計画策定費用の記録先 (docs/design/25-plan-cost.md)。本番配線は DB Store を渡す。 */
    private val costs: PlanCostStore = InMemoryPlanCostStore(),
    /** 費用を消費する Activity 予算。未配線のときは予算の検査をせずに費用だけ残す (テスト用)。 */
    private val budgets: BudgetManager? = null,
    private val newCostId: () -> String = { UUID.randomUUID().toString() },
    /** Planner の作業メモ (docs/design/26-plan-context-memory.md)。本番配線は DB Store を渡す。 */
    private val memories: PlannerMemoryStore = InMemoryPlannerMemoryStore(),
    private val newMemoryId: () -> String = { UUID.randomUUID().toString() },
    /** Planner の判断 (docs/design/27-plan-judgement.md)。本番配線は DB Store を渡す。 */
    private val judgements: PlanJudgementStore = InMemoryPlanJudgementStore(),
    private val newJudgementId: () -> String = { UUID.randomUUID().toString() },
) {
    fun get(planId: PlanId): Plan? = plans.get(planId)

    fun all(): List<Plan> = plans.all()

    fun createdBy(activityId: ActivityId): List<Plan> = plans.createdBy(activityId)

    fun plannersOf(planId: PlanId): List<Planner> = planners.ofPlan(planId)

    fun planner(plannerId: PlannerId): Planner? = planners.get(plannerId)

    fun invitationsOf(planId: PlanId): List<PlanInvitation> = invitations.ofPlan(planId)

    fun invitation(id: PlanInvitationId): PlanInvitation? = invitations.get(id)

    fun revisionsOf(planId: PlanId): List<PlanRevision> = revisions.ofPlan(planId)

    /** その Activity が Planner として参加している Plan (計画一覧の「参加中」、docs/design/21 §2.5)。 */
    fun plansOfPlanner(activityId: ActivityId): List<Plan> =
        all().filter { plan -> planners.ofPlan(plan.id).any { it.activityId == activityId } }

    /** その Activity が受けた招待 (「招待待ち」)。[pendingOnly] で PENDING だけに絞る。 */
    fun invitationsFor(activityId: ActivityId, pendingOnly: Boolean = true): List<PlanInvitation> =
        invitations.ofActivity(activityId).filter { !pendingOnly || it.status == InvitationStatus.PENDING }

    /** Plan 内の議論 (Discussion)。順序は (createdAt, id) 昇順。確定後も読める (履歴)。 */
    fun messagesOf(planId: PlanId): List<PlanMessage> = messages.ofPlan(planId)

    /** Plan の監査ログ (docs/design/24-plan-audit.md)。順序は (occurredAt, id) 昇順。 */
    fun auditEventsOf(planId: PlanId): List<PlanAuditEvent> = audit.ofPlan(planId)

    /** Project の監査ログ (生成・改変・状態変更)。順序は (occurredAt, id) 昇順。 */
    fun projectAuditEvents(projectId: ProjectId): List<PlanAuditEvent> = audit.ofProject(projectId)

    /** ある Revision への判断の履歴 (記録順)。判断を変えた Planner の行はすべて残る。 */
    fun judgementsOf(planId: PlanId, revisionId: PlanRevisionId): List<PlanJudgement> =
        judgements.ofRevision(planId, revisionId)

    /**
     * ある Revision への判断の集計 (docs/design/27)。判断できる状態の Planner ごとの最新の判断で数える。
     * 確定 (`finalize`) はこの集計を見ない (合意形成の方式は未確定。現状は Review 済み + ACTIVE Planner 1 人以上)。
     */
    fun judgementSummary(planId: PlanId, revisionId: PlanRevisionId): JudgementSummary {
        val rows = judgements.ofRevision(planId, revisionId)
        val eligible = planners.ofPlan(planId).filter { canAuthorRevision(it.status) }
        val latest = rows.groupBy { it.plannerId }
            .mapValues { (_, list) -> list.maxWith(compareBy({ it.createdAt }, { it.id.value })) }
        return JudgementSummary(
            revisionId = revisionId,
            approved = eligible.filter { latest[it.id]?.verdict == JudgementVerdict.APPROVE }.map { it.id },
            rejected = eligible.filter { latest[it.id]?.verdict == JudgementVerdict.REJECT }.map { it.id },
            pending = eligible.filter { it.id !in latest }.map { it.id },
        )
    }

    /**
     * Planner の判断を Revision に記録する (docs/design/27、仕様 §7.2 の「判断」)。
     *
     * - 判断できるのは、その Plan に属し提案できる状態 ([canAuthorRevision]) の Planner。LEFT / REMOVED / SUSPENDED は不可。
     * - Plan は Revision を提案できる状態 (PLANNING / REVIEWING) のときだけ。一時停止中・確定後は読み取りだけ。
     * - [revisionId] はその Plan の Revision (別 Plan の Revision は INVALID_TARGET)。
     * - コメントは任意 (2000 文字まで)。判断を変えた場合は新しい行として残す (上書きしない)。
     */
    fun judge(
        planId: PlanId,
        revisionId: PlanRevisionId,
        plannerId: PlannerId,
        verdict: JudgementVerdict,
        comment: String = "",
    ): PlanJudgementResult {
        val plan = plans.get(planId) ?: return PlanJudgementResult.Refused(Refusal.NOT_FOUND)
        if (plan.status != PlanStatus.PLANNING && plan.status != PlanStatus.REVIEWING) {
            return PlanJudgementResult.Refused(Refusal.WRONG_STATUS)
        }
        val revision = revisions.get(revisionId) ?: return PlanJudgementResult.Refused(Refusal.NOT_FOUND)
        if (revision.planId != planId) return PlanJudgementResult.Refused(Refusal.INVALID_TARGET)
        val planner = planners.get(plannerId) ?: return PlanJudgementResult.Refused(Refusal.NOT_PLANNER)
        if (planner.planId != planId || !canAuthorRevision(planner.status)) {
            return PlanJudgementResult.Refused(Refusal.NOT_PLANNER)
        }
        val judgement = try {
            PlanJudgement(
                id = PlanJudgementId(newJudgementId()),
                planId = planId,
                revisionId = revisionId,
                plannerId = plannerId,
                verdict = verdict,
                comment = comment,
                createdAt = clock.instant(),
            )
        } catch (e: IllegalArgumentException) {
            return PlanJudgementResult.Refused(Refusal.INVALID_MODIFICATION)
        }
        judgements.put(judgement)
        return PlanJudgementResult.Created(judgement)
    }

    /** Plan の作業メモ (全 Planner、記録順 (createdAt, id) 昇順)。 */
    fun memoriesOf(planId: PlanId): List<PlannerMemory> = memories.ofPlan(planId)

    /** Plan の指定 Planner の作業メモ (記録順)。 */
    fun memoriesOf(planId: PlanId, plannerId: PlannerId): List<PlannerMemory> = memories.ofPlanner(planId, plannerId)

    /**
     * Planner の作業メモを追加する (docs/design/26-plan-context-memory.md、仕様 §6.2 Memory)。
     *
     * - 書き込めるのはその Plan に属する Planner で、議論に参加できる状態 ([canDiscuss] と
     *   [canSpeakInDiscussion]) のとき。LEFT / REMOVED の Planner と確定後の Plan は読み取りだけ。
     * - 本文は空でなく 2000 文字まで (INVALID_MODIFICATION)。
     */
    fun addMemory(planId: PlanId, plannerId: PlannerId, content: String): PlanMemoryResult {
        val plan = plans.get(planId) ?: return PlanMemoryResult.Refused(Refusal.NOT_FOUND)
        if (!canDiscuss(plan.status)) return PlanMemoryResult.Refused(Refusal.WRONG_STATUS)
        val planner = planners.get(plannerId) ?: return PlanMemoryResult.Refused(Refusal.NOT_PLANNER)
        if (planner.planId != planId || !canSpeakInDiscussion(planner.status)) {
            return PlanMemoryResult.Refused(Refusal.NOT_PLANNER)
        }
        val memory = try {
            PlannerMemory(
                id = PlannerMemoryId(newMemoryId()),
                planId = planId,
                plannerId = plannerId,
                content = content,
                createdAt = clock.instant(),
            )
        } catch (e: IllegalArgumentException) {
            return PlanMemoryResult.Refused(Refusal.INVALID_MODIFICATION)
        }
        memories.put(memory)
        return PlanMemoryResult.Created(memory)
    }

    /**
     * Planner のコンテキスト (docs/design/26-plan-context-memory.md、仕様 §6.2 Context)。
     * Plan とその Plan に属する Planner が無ければ null。
     */
    fun contextOf(planId: PlanId, plannerId: PlannerId): PlannerContext? {
        val plan = plans.get(planId) ?: return null
        val planner = planners.get(plannerId)?.takeIf { it.planId == planId } ?: return null
        return PlannerContext(
            plan = plan,
            planner = planner,
            planners = planners.ofPlan(planId),
            activeRevision = plan.activeRevisionId?.let { revisions.get(it) },
            targetProject = plan.targetProjectId?.let { projects.get(it) },
            messages = messages.ofPlan(planId),
            memories = memories.ofPlanner(planId, plannerId),
        )
    }

    /** Plan の計画策定費用。順序は (createdAt, id) 昇順。 */
    fun costsOf(planId: PlanId): List<PlannerCost> = costs.ofPlan(planId)

    /** Plan 全体の費用合計 (通貨別)。記録が無ければ空。 */
    fun costTotals(planId: PlanId): List<CostTotal> = sumPlannerCosts(costs.ofPlan(planId))

    /** Planner ごとの費用合計 (通貨別)。記録のある Planner だけを Planner の参加順に返す。 */
    fun costTotalsByPlanner(planId: PlanId): Map<PlannerId, List<CostTotal>> {
        val rows = costs.ofPlan(planId)
        return planners.ofPlan(planId)
            .mapNotNull { planner ->
                val mine = rows.filter { it.plannerId == planner.id }
                if (mine.isEmpty()) null else planner.id to sumPlannerCosts(mine)
            }
            .toMap()
    }

    /**
     * Planner の計画策定費用を記録する (docs/design/25-plan-cost.md、仕様 §6.2 Cost / §13)。
     *
     * - 対象は Plan に属する Planner。LEFT / REMOVED の Planner も、実際に使った費用は記録できる。
     * - 金額は正の整数 (0 以下は INVALID_MODIFICATION)。
     * - 費用は Planner の対応 Activity の予算から消費する ([budgets] が配線されていれば
     *   利用可能額を検査し、足りなければ INSUFFICIENT_BUDGET で予算を消費しない)。
     * - 計画の状態は問わない (確定・適用の後でも、実際に使った費用は記録できる)。
     */
    fun recordPlannerCost(
        planId: PlanId,
        plannerId: PlannerId,
        amount: Money,
        costType: CostType = CostType.LLM,
        note: String = "",
    ): PlanCostResult {
        val plan = plans.get(planId) ?: return PlanCostResult.Refused(Refusal.NOT_FOUND)
        val planner = planners.get(plannerId) ?: return PlanCostResult.Refused(Refusal.NOT_PLANNER)
        if (planner.planId != plan.id) return PlanCostResult.Refused(Refusal.NOT_PLANNER)
        if (amount.amountMinor <= 0) return PlanCostResult.Refused(Refusal.INVALID_MODIFICATION)
        if (note.length > MAX_PLANNER_COST_NOTE_LENGTH) return PlanCostResult.Refused(Refusal.INVALID_MODIFICATION)
        budgets?.let { store ->
            val decision = store.recordCost(planner.activityId, EntityRef.Activity(planner.activityId), costType, amount)
            if (decision is Decision.Refused) return PlanCostResult.Refused(decision.reason)
        }
        val cost = PlannerCost(
            id = PlanCostId(newCostId()),
            planId = planId,
            plannerId = plannerId,
            activityId = planner.activityId,
            amount = amount,
            costType = costType,
            note = note,
            createdAt = clock.instant(),
        )
        costs.put(cost)
        return PlanCostResult.Created(cost)
    }

    /** 監査ログに 1 件残す。理由・補足は上限で丸める (監査を落とすより、記録が残ることを優先する)。 */
    private fun recordAudit(
        planId: PlanId?,
        projectId: ProjectId?,
        action: PlanAuditAction,
        reason: String,
        detail: String? = null,
        actorActivityId: String? = null,
    ) {
        audit.put(
            PlanAuditEvent(
                id = PlanAuditEventId(newAuditId()),
                planId = planId,
                projectId = projectId,
                action = action,
                reason = reason.take(MAX_AUDIT_REASON_LENGTH),
                detail = detail?.take(MAX_AUDIT_DETAIL_LENGTH),
                actorActivityId = actorActivityId,
                occurredAt = clock.instant(),
            ),
        )
    }

    /**
     * 議論への書き込み (§11)。送信者は書き込める状態の Planner ([canSpeakInDiscussion]) で、
     * 宛先は同じ Plan の Planner ([canSpeakInDiscussion] ではない終端の Planner には送れない)。
     * 宛先 null は全 Planner への共有。確定後の計画には書けない ([canDiscuss])。
     */
    fun sendMessage(
        planId: PlanId,
        senderPlannerId: PlannerId,
        content: String,
        recipientPlannerId: PlannerId? = null,
    ): PlanMessageResult {
        val plan = plans.get(planId) ?: return PlanMessageResult.Refused(Refusal.NOT_FOUND)
        if (!canDiscuss(plan.status)) return PlanMessageResult.Refused(Refusal.WRONG_STATUS)
        val sender = planners.get(senderPlannerId)
            ?: return PlanMessageResult.Refused(Refusal.NOT_PLANNER)
        if (sender.planId != planId || !canSpeakInDiscussion(sender.status)) {
            return PlanMessageResult.Refused(Refusal.NOT_PLANNER)
        }
        if (recipientPlannerId != null) {
            val recipient = planners.get(recipientPlannerId)
                ?: return PlanMessageResult.Refused(Refusal.NOT_PLANNER)
            if (recipient.planId != planId || !canSpeakInDiscussion(recipient.status)) {
                return PlanMessageResult.Refused(Refusal.NOT_PLANNER)
            }
        }
        val message = try {
            PlanMessage(
                id = PlanMessageId(newMessageId()),
                planId = planId,
                senderPlannerId = senderPlannerId,
                recipientPlannerId = recipientPlannerId,
                content = content,
                createdAt = clock.instant(),
            )
        } catch (e: IllegalArgumentException) {
            return PlanMessageResult.Refused(Refusal.INVALID_MODIFICATION)
        }
        messages.put(message)
        return PlanMessageResult.Created(message)
    }

    /**
     * Plan の作成 (§5.1)。Plan は親を持たず、Activity / Project に所属しない。
     * REPLAN は対象 Project の現在 Revision を基準として固定する。対象が Revision を持たない
     * (Plan を経ていない既存行) ときは基準を省略でき、適用で Revision 1 を作る (docs/design/28)。
     * [agreementRule] は確定の条件に判断の集計を使うか (docs/design/29-agreement-rule.md、既定は記録のみ)。
     */
    fun createPlan(
        createdBy: ActivityId,
        type: PlanType,
        name: String,
        description: String,
        targetProjectId: ProjectId? = null,
        baseProjectRevisionId: ProjectRevisionId? = null,
        agreementRule: PlanAgreementRule = PlanAgreementRule.RECORD_ONLY,
    ): PlanCreationResult {
        if (name.isBlank() || name.length > 256) return PlanCreationResult.Refused(Refusal.INVALID_MODIFICATION)
        when (type) {
            PlanType.CREATE -> {
                if (targetProjectId != null || baseProjectRevisionId != null) {
                    return PlanCreationResult.Refused(Refusal.INVALID_TARGET)
                }
            }
            PlanType.REPLAN -> {
                val target = targetProjectId ?: return PlanCreationResult.Refused(Refusal.INVALID_TARGET)
                val project = projects.get(target) ?: return PlanCreationResult.Refused(Refusal.NOT_FOUND)
                if (baseProjectRevisionId != null) {
                    val base = projects.revision(baseProjectRevisionId) ?: return PlanCreationResult.Refused(Refusal.INVALID_TARGET)
                    if (base.projectId != target) return PlanCreationResult.Refused(Refusal.INVALID_TARGET)
                }
                // 基準 (省略時は null) は対象 Project の現在 Revision と一致する必要がある。
                // 両方 null は Revision を持たない既存 Project の初回 Replan。
                val baseCheck = checkReplanBase(type, baseProjectRevisionId, project.currentRevisionId)
                if (baseCheck is Decision.Refused) return PlanCreationResult.Refused(baseCheck.reason)
            }
        }
        val now = clock.instant()
        val plan = Plan(
            id = PlanId(newPlanId()),
            createdBy = createdBy,
            type = type,
            targetProjectId = targetProjectId,
            baseProjectRevisionId = baseProjectRevisionId,
            activeRevisionId = null,
            name = name,
            description = description,
            status = PlanStatus.CREATED,
            createdAt = now,
            updatedAt = now,
            agreementRule = agreementRule,
        )
        plans.put(plan)
        recordAudit(
            planId = plan.id,
            projectId = null,
            action = PlanAuditAction.PLAN_CREATED,
            reason = description,
            detail = type.name,
            actorActivityId = createdBy.value,
        )
        return PlanCreationResult.Created(plan)
    }

    /** Planner の招待 (§7.1)。開始後も追加できる (§7.2)。成功時は作った招待を返す。 */
    fun invite(planId: PlanId, activityId: ActivityId, invitedBy: EntityRef): PlanInvitationResult {
        val plan = plans.get(planId) ?: return PlanInvitationResult.Refused(Refusal.NOT_FOUND)
        if (!isPlanning(plan.status) || plan.status == PlanStatus.SUSPENDED) {
            return PlanInvitationResult.Refused(Refusal.WRONG_STATUS)
        }
        if (planners.ofPlan(planId).any { it.activityId == activityId }) {
            return PlanInvitationResult.Refused(Refusal.ALREADY_EXISTS)
        }
        if (invitations.ofPlan(planId).any { it.activityId == activityId && it.status == InvitationStatus.PENDING }) {
            return PlanInvitationResult.Refused(Refusal.ALREADY_EXISTS)
        }
        val now = clock.instant()
        val invitation = PlanInvitation(
            id = PlanInvitationId(newInvitationId()),
            planId = planId,
            activityId = activityId,
            invitedBy = invitedBy,
            status = InvitationStatus.PENDING,
            createdAt = now,
        )
        invitations.put(invitation)
        if (plan.status == PlanStatus.CREATED) {
            plans.put(plan.copy(status = PlanStatus.INVITING, updatedAt = now))
        }
        return PlanInvitationResult.Created(invitation)
    }

    /**
     * 招待の承諾 (§7.1)。承諾時に Plan 専用の Planner を生成し、最初の参加で計画を開始する。
     * 同一 Plan 内の Activity と Planner は 1:1 とする (§6.1 案)。
     */
    fun acceptInvitation(invitationId: PlanInvitationId, role: String? = null): Decision {
        val invitation = invitations.get(invitationId) ?: return refused(Refusal.NOT_FOUND)
        val response = checkInvitationResponse(invitation.status)
        if (response is Decision.Refused) return response
        val plan = plans.get(invitation.planId) ?: return refused(Refusal.NOT_FOUND)
        if (!isPlanning(plan.status) || plan.status == PlanStatus.SUSPENDED) return refused(Refusal.WRONG_STATUS)
        val now = clock.instant()
        if (planners.ofPlan(plan.id).any { it.activityId == invitation.activityId }) {
            invitations.put(invitation.copy(status = InvitationStatus.ACCEPTED))
            return refused(Refusal.ALREADY_EXISTS)
        }
        planners.put(
            Planner(
                id = PlannerId(newPlannerId()),
                planId = plan.id,
                activityId = invitation.activityId,
                role = role,
                status = PlannerStatus.ACTIVE,
                joinedAt = now,
                leftAt = null,
            ),
        )
        invitations.put(invitation.copy(status = InvitationStatus.ACCEPTED))
        if (plan.status == PlanStatus.CREATED || plan.status == PlanStatus.INVITING) {
            plans.put(plan.copy(status = PlanStatus.PLANNING, updatedAt = now))
        }
        return allowed()
    }

    fun declineInvitation(invitationId: PlanInvitationId): Decision {
        val invitation = invitations.get(invitationId) ?: return refused(Refusal.NOT_FOUND)
        val response = checkInvitationResponse(invitation.status)
        if (response is Decision.Refused) return response
        invitations.put(invitation.copy(status = InvitationStatus.DECLINED))
        return allowed()
    }

    fun revokeInvitation(invitationId: PlanInvitationId): Decision {
        val invitation = invitations.get(invitationId) ?: return refused(Refusal.NOT_FOUND)
        val response = checkInvitationResponse(invitation.status)
        if (response is Decision.Refused) return response
        invitations.put(invitation.copy(status = InvitationStatus.REVOKED))
        return allowed()
    }

    /** Planner の状態変更 (§14)。LEFT / REMOVED への変更では leftAt を記録する。 */
    fun changePlannerStatus(plannerId: PlannerId, to: PlannerStatus): Decision {
        val planner = planners.get(plannerId) ?: return refused(Refusal.NOT_FOUND)
        val transition = checkPlannerStatusTransition(planner.status, to)
        if (transition is Decision.Refused) return transition
        val now = clock.instant()
        val leftAt = if (to == PlannerStatus.LEFT || to == PlannerStatus.REMOVED) (planner.leftAt ?: now) else null
        planners.put(planner.copy(status = to, leftAt = leftAt))
        return allowed()
    }

    /** 自主的な離脱 (§7.2)。発言・提案・判断・変更履歴は保持する (行は消さない)。 */
    fun leave(plannerId: PlannerId): Decision = changePlannerStatus(plannerId, PlannerStatus.LEFT)

    /** 参加解除 (運用者による)。離脱と同じく履歴は保持する。 */
    fun remove(plannerId: PlannerId): Decision = changePlannerStatus(plannerId, PlannerStatus.REMOVED)

    /**
     * 計画内容 (Project Definition) の提案を Revision として固定する (§8)。
     * Message の議論はそのままでは計画変更にならない。
     */
    fun addRevision(
        planId: PlanId,
        authorPlannerId: PlannerId,
        definition: ProjectDefinition,
        rationale: String,
    ): PlanRevisionResult {
        val plan = plans.get(planId) ?: return PlanRevisionResult.Refused(Refusal.NOT_FOUND)
        if (plan.status != PlanStatus.PLANNING && plan.status != PlanStatus.REVIEWING) {
            return PlanRevisionResult.Refused(Refusal.WRONG_STATUS)
        }
        val author = planners.get(authorPlannerId)
            ?: return PlanRevisionResult.Refused(Refusal.NOT_PLANNER)
        if (author.planId != planId || !canAuthorRevision(author.status)) {
            return PlanRevisionResult.Refused(Refusal.NOT_PLANNER)
        }
        val validation = validateProjectDefinition(definition)
        if (validation is Decision.Refused) return PlanRevisionResult.Refused(validation.reason)
        val parentCheck = checkDefinitionParent(plan, definition)
        if (parentCheck is Decision.Refused) return PlanRevisionResult.Refused(parentCheck.reason)
        val now = clock.instant()
        val revisionNo = (revisions.ofPlan(planId).maxOfOrNull { it.revision } ?: 0L) + 1
        val revision = PlanRevision(
            id = PlanRevisionId(newRevisionId()),
            planId = planId,
            revision = revisionNo,
            definition = definition,
            rationale = rationale,
            createdBy = authorPlannerId,
            createdAt = now,
        )
        revisions.put(revision)
        plans.put(plan.copy(activeRevisionId = revision.id, updatedAt = now))
        recordAudit(
            planId = planId,
            projectId = null,
            action = PlanAuditAction.REVISION_PROPOSED,
            reason = rationale,
            detail = "revision $revisionNo",
            actorActivityId = author.activityId.value,
        )
        return PlanRevisionResult.Created(revision)
    }

    /** 評価フェーズへ移す (§8 Review)。確定の前に Review を必須とする。 */
    fun openReview(planId: PlanId, actorActivityId: String? = null): Decision {
        val plan = plans.get(planId) ?: return refused(Refusal.NOT_FOUND)
        val activeId = plan.activeRevisionId ?: return refused(Refusal.WRONG_STATUS)
        val transition = checkPlanStatusTransition(plan.status, PlanStatus.REVIEWING)
        if (transition is Decision.Refused) return transition
        plans.put(plan.copy(status = PlanStatus.REVIEWING, updatedAt = clock.instant()))
        val active = revisions.get(activeId)
        recordAudit(
            planId = planId,
            projectId = null,
            action = PlanAuditAction.REVIEW_OPENED,
            reason = active?.rationale ?: "",
            detail = active?.let { "revision ${it.revision}" },
            actorActivityId = actorActivityId,
        )
        return allowed()
    }

    /**
     * 計画の確定 (§8 Finalization)。確定する Revision を明示し、現在の Active Revision と
     * 一致することを要求する (§19 Finalization)。確定後は内容を変えられない。
     */
    fun finalize(planId: PlanId, revisionId: PlanRevisionId, actorActivityId: String? = null): Decision {
        val plan = plans.get(planId) ?: return refused(Refusal.NOT_FOUND)
        val transition = checkPlanStatusTransition(plan.status, PlanStatus.FINALIZED)
        if (transition is Decision.Refused) return transition
        val match = checkFinalizedRevision(plan, revisionId)
        if (match is Decision.Refused) return match
        val revision = revisions.get(revisionId) ?: return refused(Refusal.NOT_FOUND)
        if (revision.planId != planId) return refused(Refusal.INVALID_TARGET)
        // REPLAN は確定時点で基準 Revision が Project の現在 Revision と一致するかを確かめる
        // (§19 Revision の競合を、適用ではなく評価の段階で知らせる。適用時にもう一度検査する)。
        if (plan.type == PlanType.REPLAN) {
            val targetId = plan.targetProjectId ?: return refused(Refusal.INVALID_TARGET)
            val current = projects.get(targetId) ?: return refused(Refusal.NOT_FOUND)
            val baseCheck = checkReplanBase(plan, current.currentRevisionId)
            if (baseCheck is Decision.Refused) return baseCheck
        }
        if (planners.ofPlan(planId).none { isActivePlanner(it.status) }) {
            return refused(Refusal.NO_ACTIVE_PLANNERS)
        }
        // 合意形成ルール (docs/design/29-agreement-rule.md)。RECORD_ONLY は判断の集計を見ない。
        if (plan.agreementRule != PlanAgreementRule.RECORD_ONLY) {
            val summary = judgementSummary(planId, revisionId)
            if (!agreementSatisfied(plan.agreementRule, summary.approved.size, summary.rejected.size, summary.pending.size)) {
                return refused(Refusal.AGREEMENT_NOT_MET)
            }
        }
        plans.put(plan.copy(status = PlanStatus.FINALIZED, updatedAt = clock.instant()))
        recordAudit(
            planId = planId,
            projectId = null,
            action = PlanAuditAction.PLAN_FINALIZED,
            reason = revision.rationale,
            detail = "revision ${revision.revision}",
            actorActivityId = actorActivityId,
        )
        return allowed()
    }

    /**
     * 一時停止・取り消し・アーカイブなど (§14)。遷移表にない変更は拒否する。
     * [reason] は監査ログに残す (任意、API の入力)。
     */
    fun changeStatus(
        planId: PlanId,
        to: PlanStatus,
        reason: String = "",
        actorActivityId: String? = null,
    ): Decision {
        val plan = plans.get(planId) ?: return refused(Refusal.NOT_FOUND)
        val transition = checkPlanStatusTransition(plan.status, to)
        if (transition is Decision.Refused) return transition
        plans.put(plan.copy(status = to, updatedAt = clock.instant()))
        recordAudit(
            planId = planId,
            projectId = null,
            action = PlanAuditAction.PLAN_STATUS_CHANGED,
            reason = reason,
            detail = "${plan.status.name}→${to.name}",
            actorActivityId = actorActivityId,
        )
        return allowed()
    }

    /**
     * Project の状態変更 (§14)。Revision は増やさない。監査ログに理由と共に残す (docs/design/24)。
     * Plan を持たない操作なので [PlanAuditEvent.planId] は null。
     */
    fun changeProjectStatus(
        projectId: ProjectId,
        to: ProjectStatus,
        reason: String = "",
        actorActivityId: String? = null,
    ): Decision {
        val project = projects.get(projectId) ?: return refused(Refusal.NOT_FOUND)
        val decision = projects.changeStatus(projectId, to, clock)
        if (decision is Decision.Refused) return decision
        recordAudit(
            planId = null,
            projectId = projectId,
            action = PlanAuditAction.PROJECT_STATUS_CHANGED,
            reason = reason,
            detail = "${project.status.name}→${to.name}",
            actorActivityId = actorActivityId,
        )
        return allowed()
    }

    /**
     * 確定した Plan を Project へ反映する (§9, §10, §19)。
     *
     * - CREATE: Project を新規作成し、Revision 1 を書く。
     * - REPLAN: 基準 Revision が現在 Revision と一致するときだけ Revision を追加し、
     *   親・状態を更新する。失敗した場合は既存 Project の Revision を維持する。
     *   Revision を持たない既存 Project への初回 Replan は Revision 1 を作る (Project の ID・状態は変えない)。
     * - 同じ Plan Revision の再適用は既存の Project Revision を返す (Idempotency)。
     */
    fun apply(planId: PlanId, actorActivityId: String? = null): PlanApplyResult {
        val plan = plans.get(planId) ?: return PlanApplyResult.Refused(Refusal.NOT_FOUND)
        val revisionId = plan.activeRevisionId ?: return PlanApplyResult.Refused(Refusal.WRONG_STATUS)
        val planRevision = revisions.get(revisionId) ?: return PlanApplyResult.Refused(Refusal.NOT_FOUND)
        if (planRevision.planId != planId) return PlanApplyResult.Refused(Refusal.INVALID_TARGET)
        projects.revisionBySourcePlanRevision(planRevision.id)?.let { existing ->
            val project = projects.get(existing.projectId)
                ?: return PlanApplyResult.Refused(Refusal.NOT_FOUND)
            if (plan.status != PlanStatus.APPLIED) {
                plans.put(plan.copy(status = PlanStatus.APPLIED, updatedAt = clock.instant()))
            }
            return PlanApplyResult.Applied(project, existing, created = false)
        }
        if (plan.status != PlanStatus.FINALIZED && plan.status != PlanStatus.APPLY_FAILED) {
            return PlanApplyResult.Refused(Refusal.WRONG_STATUS)
        }
        val applying = checkPlanStatusTransition(plan.status, PlanStatus.APPLYING)
        if (applying is Decision.Refused) return PlanApplyResult.Refused(applying.reason)
        plans.put(plan.copy(status = PlanStatus.APPLYING, updatedAt = clock.instant()))
        val prepared = try {
            prepareProject(plan, planRevision)
        } catch (e: IllegalArgumentException) {
            Prepared.Failed(Refusal.INVALID_TARGET)
        }
        if (prepared is Prepared.Failed) {
            plans.put(plans.get(planId)?.copy(status = PlanStatus.APPLY_FAILED, updatedAt = clock.instant()) ?: plan)
            recordAudit(
                planId = planId,
                projectId = plan.targetProjectId,
                action = PlanAuditAction.APPLY_FAILED,
                reason = planRevision.rationale,
                detail = prepared.reason.name,
                actorActivityId = actorActivityId,
            )
            return PlanApplyResult.Refused(prepared.reason)
        }
        val (project, projectRevision) = prepared as Prepared.Ready
        if (!projects.putWithRevision(project, projectRevision)) {
            val existing = projects.revisionBySourcePlanRevision(planRevision.id)
                ?: return PlanApplyResult.Refused(Refusal.ALREADY_EXISTS)
            val stored = projects.get(existing.projectId) ?: return PlanApplyResult.Refused(Refusal.NOT_FOUND)
            plans.put(plans.get(planId)?.copy(status = PlanStatus.APPLIED, updatedAt = clock.instant()) ?: plan)
            return PlanApplyResult.Applied(stored, existing, created = false)
        }
        plans.put(plans.get(planId)?.copy(status = PlanStatus.APPLIED, updatedAt = clock.instant()) ?: plan)
        recordAudit(
            planId = planId,
            projectId = project.id,
            action = if (plan.type == PlanType.CREATE) PlanAuditAction.PROJECT_CREATED else PlanAuditAction.PROJECT_REVISED,
            reason = planRevision.rationale,
            detail = "project revision ${projectRevision.revision}",
            actorActivityId = actorActivityId,
        )
        return PlanApplyResult.Applied(project, projectRevision, created = plan.type == PlanType.CREATE)
    }

    private sealed interface Prepared {
        data class Ready(val project: Project, val revision: ProjectRevision) : Prepared
        data class Failed(val reason: Refusal) : Prepared
    }

    private fun prepareProject(plan: Plan, planRevision: PlanRevision): Prepared {
        val definition = planRevision.definition
        val now = clock.instant()
        return when (plan.type) {
            PlanType.CREATE -> {
                val parentId = definition.parentProjectId
                if (parentId != null && projects.get(parentId) == null) return Prepared.Failed(Refusal.NOT_FOUND)
                val projectId = try {
                    ProjectId(newProjectId())
                } catch (e: IllegalArgumentException) {
                    return Prepared.Failed(Refusal.INVALID_TARGET)
                }
                val projectRevision = ProjectRevision(
                    id = ProjectRevisionId(newProjectRevisionId()),
                    projectId = projectId,
                    sourcePlanId = plan.id,
                    sourcePlanRevisionId = planRevision.id,
                    previousRevisionId = null,
                    revision = 1,
                    definition = definition,
                    createdAt = now,
                )
                val project = Project(
                    id = projectId,
                    parentId = parentId,
                    currentRevisionId = projectRevision.id,
                    status = ProjectStatus.CREATED,
                    createdAt = now,
                    updatedAt = now,
                    parentActivityId = definition.parentActivityId,
                )
                Prepared.Ready(project, projectRevision)
            }
            PlanType.REPLAN -> {
                val targetId = plan.targetProjectId ?: return Prepared.Failed(Refusal.INVALID_TARGET)
                val current = projects.get(targetId) ?: return Prepared.Failed(Refusal.NOT_FOUND)
                val baseCheck = checkReplanBase(plan, current.currentRevisionId)
                if (baseCheck is Decision.Refused) return Prepared.Failed(baseCheck.reason)
                val parentCheck = checkProjectParent(targetId, definition.parentProjectId, projects::get)
                if (parentCheck is Decision.Refused) return Prepared.Failed(parentCheck.reason)
                // Revision を持たない既存 Project の初回 Replan は previousRevisionId = null の Revision 1 を作る
                // (checkReplanBase を通っているので、plan.baseProjectRevisionId と currentRevisionId は同じ値か両方 null)。
                val previousId = current.currentRevisionId
                val nextNo = (projects.revisionsOf(targetId).maxOfOrNull { it.revision } ?: 0L) + 1
                val projectRevision = ProjectRevision(
                    id = ProjectRevisionId(newProjectRevisionId()),
                    projectId = targetId,
                    sourcePlanId = plan.id,
                    sourcePlanRevisionId = planRevision.id,
                    previousRevisionId = previousId,
                    revision = nextNo,
                    definition = definition,
                    createdAt = now,
                )
                val project = current.copy(
                    parentId = definition.parentProjectId,
                    currentRevisionId = projectRevision.id,
                    updatedAt = now,
                    parentActivityId = definition.parentActivityId,
                )
                Prepared.Ready(project, projectRevision)
            }
        }
    }

    private fun checkDefinitionParent(plan: Plan, definition: ProjectDefinition): Decision {
        // 親 Activity 指定 (確定 UI 仕様)。存在しない Activity は fail-closed で拒否する。
        definition.parentActivityId?.let { parentActivity ->
            if (activities?.get(parentActivity) == null) return refused(Refusal.NOT_FOUND)
        }
        val parentId = definition.parentProjectId ?: return allowed()
        if (plan.type == PlanType.CREATE) {
            return if (projects.get(parentId) == null) refused(Refusal.NOT_FOUND) else allowed()
        }
        val targetId = plan.targetProjectId ?: return refused(Refusal.INVALID_TARGET)
        return checkProjectParent(targetId, parentId, projects::get)
    }
}

/** Project の状態変更 (§14)。Revision は増やさない。 */
fun ProjectStore.changeStatus(projectId: ProjectId, to: ProjectStatus, clock: Clock = Clock.systemUTC()): Decision {
    val project = get(projectId) ?: return refused(Refusal.NOT_FOUND)
    val transition = checkProjectStatusTransition(project.status, to)
    if (transition is Decision.Refused) return transition
    put(project.copy(status = to, updatedAt = clock.instant()))
    return allowed()
}

private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

/** 追加依存を避けるための最小 ULID (48bit 時刻 + 80bit 乱数)。 */
internal fun newUlid(instant: Instant, random: Random = Random.Default): String {
    val chars = CharArray(26)
    var time = instant.toEpochMilli()
    for (i in 9 downTo 0) {
        chars[i] = CROCKFORD[(time and 31L).toInt()]
        time = time ushr 5
    }
    for (i in 10..25) chars[i] = CROCKFORD[random.nextInt(32)]
    return String(chars)
}
