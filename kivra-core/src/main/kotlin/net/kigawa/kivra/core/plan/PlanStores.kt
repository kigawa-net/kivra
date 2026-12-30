package net.kigawa.kivra.core.plan

import java.util.concurrent.ConcurrentHashMap

/**
 * Plan 系の Store 契約 (全体設計仕様 2026-12-15 §18 永続化構造案)。
 *
 * 永続化 (MariaDB / Flyway) は app 側の実装が担う。ここでは Manager の振る舞いを
 * 固定するための契約と、テスト用のスレッドセーフなインメモリ実装だけを持つ。
 */
interface PlanStore {
    fun get(id: PlanId): Plan?
    fun all(): List<Plan>
    fun createdBy(activityId: net.kigawa.kivra.core.hierarchy.ActivityId): List<Plan>
    fun put(plan: Plan)
}

interface PlannerStore {
    fun get(id: PlannerId): Planner?
    fun ofPlan(planId: PlanId): List<Planner>
    fun put(planner: Planner)
}

interface PlanInvitationStore {
    fun get(id: PlanInvitationId): PlanInvitation?
    fun ofPlan(planId: PlanId): List<PlanInvitation>

    /** ある Activity が受けた招待 (計画一覧の「招待待ち」、docs/design/21 §2.5)。順序は (createdAt, id) 昇順。 */
    fun ofActivity(activityId: net.kigawa.kivra.core.hierarchy.ActivityId): List<PlanInvitation>
    fun put(invitation: PlanInvitation)
}

interface PlanRevisionStore {
    fun get(id: PlanRevisionId): PlanRevision?
    fun ofPlan(planId: PlanId): List<PlanRevision>
    fun put(revision: PlanRevision)
}

/**
 * Project と Project Revision の Store。既存 `projects` 行 (Plan を経ないもの) も
 * 同じ [ProjectId] 空間で読めることを前提とする。
 */
interface ProjectStore {
    fun get(id: ProjectId): Project?
    fun all(): List<Project>
    fun childrenOf(parentId: ProjectId): List<Project>
    fun revisionsOf(projectId: ProjectId): List<ProjectRevision>
    fun revision(id: ProjectRevisionId): ProjectRevision?
    fun revisionBySourcePlanRevision(planRevisionId: PlanRevisionId): ProjectRevision?

    /**
     * Project と Revision を 1 つの単位で書く (§19 Idempotency)。同じ
     * [ProjectRevision.sourcePlanRevisionId] が既に存在する場合は何も書かず false を返す。
     * これにより同じ確定 Plan の再適用で Project が重複しない。
     */
    fun putWithRevision(project: Project, revision: ProjectRevision): Boolean

    /** Project の状態・親・現在 Revision だけを更新する (Revision は追加しない)。 */
    fun put(project: Project)
}

class InMemoryPlanStore : PlanStore {
    private val rows = ConcurrentHashMap<PlanId, Plan>()
    override fun get(id: PlanId): Plan? = rows[id]
    override fun all(): List<Plan> = rows.values.sortedBy { it.createdAt }
    override fun createdBy(activityId: net.kigawa.kivra.core.hierarchy.ActivityId): List<Plan> =
        all().filter { it.createdBy == activityId }
    override fun put(plan: Plan) { rows[plan.id] = plan }
}

class InMemoryPlannerStore : PlannerStore {
    private val rows = ConcurrentHashMap<PlannerId, Planner>()
    override fun get(id: PlannerId): Planner? = rows[id]
    override fun ofPlan(planId: PlanId): List<Planner> =
        rows.values.filter { it.planId == planId }.sortedBy { it.joinedAt }
    override fun put(planner: Planner) { rows[planner.id] = planner }
}

class InMemoryPlanInvitationStore : PlanInvitationStore {
    private val rows = ConcurrentHashMap<PlanInvitationId, PlanInvitation>()
    override fun get(id: PlanInvitationId): PlanInvitation? = rows[id]
    override fun ofPlan(planId: PlanId): List<PlanInvitation> =
        rows.values.filter { it.planId == planId }
            .sortedWith(compareBy({ it.createdAt }, { it.id.value }))

    override fun ofActivity(activityId: net.kigawa.kivra.core.hierarchy.ActivityId): List<PlanInvitation> =
        rows.values.filter { it.activityId == activityId }
            .sortedWith(compareBy({ it.createdAt }, { it.id.value }))
    override fun put(invitation: PlanInvitation) { rows[invitation.id] = invitation }
}

class InMemoryPlanRevisionStore : PlanRevisionStore {
    private val rows = ConcurrentHashMap<PlanRevisionId, PlanRevision>()
    override fun get(id: PlanRevisionId): PlanRevision? = rows[id]
    override fun ofPlan(planId: PlanId): List<PlanRevision> =
        rows.values.filter { it.planId == planId }.sortedBy { it.revision }
    override fun put(revision: PlanRevision) { rows[revision.id] = revision }
}

/**
 * Plan 内の議論 (Discussion) の永続化。読み出しの順序は (createdAt, id) の昇順で確定する
 * (hierarchy MessageStore と同じ流儀)。編集・削除はなく、履歴を保持する (§7.2)。
 */
interface PlanMessageStore {
    fun ofPlan(planId: PlanId): List<PlanMessage>
    fun put(message: PlanMessage)
}

class InMemoryPlanMessageStore : PlanMessageStore {
    private val rows = ConcurrentHashMap<PlanMessageId, PlanMessage>()
    override fun ofPlan(planId: PlanId): List<PlanMessage> =
        rows.values.filter { it.planId == planId }.sortedWith(compareBy({ it.createdAt }, { it.id.value }))
    override fun put(message: PlanMessage) { rows[message.id] = message }
}

/**
 * Plan / Project の監査ログ (docs/design/24-plan-audit.md)。追記専用で、書き換え・削除の操作は持たない。
 * 読み出しの順序は (occurredAt, id) の昇順。
 */
interface PlanAuditStore {
    fun ofPlan(planId: PlanId): List<PlanAuditEvent>
    fun ofProject(projectId: ProjectId): List<PlanAuditEvent>
    fun put(event: PlanAuditEvent)
}

class InMemoryPlanAuditStore : PlanAuditStore {
    private val rows = ConcurrentHashMap<PlanAuditEventId, PlanAuditEvent>()
    override fun ofPlan(planId: PlanId): List<PlanAuditEvent> =
        rows.values.filter { it.planId == planId }.sortedWith(compareBy({ it.occurredAt }, { it.id.value }))
    override fun ofProject(projectId: ProjectId): List<PlanAuditEvent> =
        rows.values.filter { it.projectId == projectId }.sortedWith(compareBy({ it.occurredAt }, { it.id.value }))
    override fun put(event: PlanAuditEvent) { rows[event.id] = event }
}

/**
 * Planner の判断の Store (docs/design/27-plan-judgement.md)。追記専用で、書き換え・削除は無い。
 * 読み出しの順序は (createdAt, id) 昇順。
 */
interface PlanJudgementStore {
    fun ofRevision(planId: PlanId, revisionId: PlanRevisionId): List<PlanJudgement>
    fun ofPlan(planId: PlanId): List<PlanJudgement>
    fun put(judgement: PlanJudgement)
}

class InMemoryPlanJudgementStore : PlanJudgementStore {
    private val rows = ConcurrentHashMap<PlanJudgementId, PlanJudgement>()
    override fun ofRevision(planId: PlanId, revisionId: PlanRevisionId): List<PlanJudgement> =
        ofPlan(planId).filter { it.revisionId == revisionId }
    override fun ofPlan(planId: PlanId): List<PlanJudgement> =
        rows.values.filter { it.planId == planId }.sortedWith(compareBy({ it.createdAt }, { it.id.value }))
    override fun put(judgement: PlanJudgement) { rows[judgement.id] = judgement }
}

/**
 * Planner の作業メモの Store (docs/design/26-plan-context-memory.md)。追記専用で、書き換え・削除は無い。
 * 読み出しの順序は (createdAt, id) 昇順。
 */
interface PlannerMemoryStore {
    fun ofPlan(planId: PlanId): List<PlannerMemory>
    fun ofPlanner(planId: PlanId, plannerId: PlannerId): List<PlannerMemory>
    fun put(memory: PlannerMemory)
}

class InMemoryPlannerMemoryStore : PlannerMemoryStore {
    private val rows = ConcurrentHashMap<PlannerMemoryId, PlannerMemory>()
    override fun ofPlan(planId: PlanId): List<PlannerMemory> =
        rows.values.filter { it.planId == planId }.sortedWith(compareBy({ it.createdAt }, { it.id.value }))
    override fun ofPlanner(planId: PlanId, plannerId: PlannerId): List<PlannerMemory> =
        ofPlan(planId).filter { it.plannerId == plannerId }
    override fun put(memory: PlannerMemory) { rows[memory.id] = memory }
}

/**
 * Planner の計画策定費用の Store (docs/design/25-plan-cost.md)。追記専用で、書き換え・削除は無い。
 * 読み出しの順序は (createdAt, id) 昇順。
 */
interface PlanCostStore {
    fun ofPlan(planId: PlanId): List<PlannerCost>
    fun put(cost: PlannerCost)
}

class InMemoryPlanCostStore : PlanCostStore {
    private val rows = ConcurrentHashMap<PlanCostId, PlannerCost>()
    override fun ofPlan(planId: PlanId): List<PlannerCost> =
        rows.values.filter { it.planId == planId }.sortedWith(compareBy({ it.createdAt }, { it.id.value }))
    override fun put(cost: PlannerCost) { rows[cost.id] = cost }
}

class InMemoryProjectStore : ProjectStore {
    private val projects = ConcurrentHashMap<ProjectId, Project>()
    private val revisions = ConcurrentHashMap<ProjectRevisionId, ProjectRevision>()
    private val bySource = ConcurrentHashMap<PlanRevisionId, ProjectRevisionId>()

    override fun get(id: ProjectId): Project? = projects[id]
    override fun all(): List<Project> = projects.values.sortedBy { it.createdAt }
    override fun childrenOf(parentId: ProjectId): List<Project> = all().filter { it.parentId == parentId }
    override fun revisionsOf(projectId: ProjectId): List<ProjectRevision> =
        revisions.values.filter { it.projectId == projectId }.sortedBy { it.revision }
    override fun revision(id: ProjectRevisionId): ProjectRevision? = revisions[id]
    override fun revisionBySourcePlanRevision(planRevisionId: PlanRevisionId): ProjectRevision? =
        bySource[planRevisionId]?.let { revisions[it] }

    @Synchronized
    override fun putWithRevision(project: Project, revision: ProjectRevision): Boolean {
        if (bySource.containsKey(revision.sourcePlanRevisionId)) return false
        revisions[revision.id] = revision
        bySource[revision.sourcePlanRevisionId] = revision.id
        projects[project.id] = project
        return true
    }

    override fun put(project: Project) { projects[project.id] = project }
}
