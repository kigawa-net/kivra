package net.kigawa.kivra.core.plan

import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.allowed
import net.kigawa.kivra.core.hierarchy.refused

/**
 * Plan / Planner / Project の判定則 (全体設計仕様 2026-12-15 §5〜§10, §19)。
 *
 * 状態遷移・親子の循環・Revision の競合を純粋関数で検査する。判定に必要な情報が
 * 欠落している場合は fail-closed で拒否する。
 */

private val PLAN_TRANSITIONS: Map<PlanStatus, Set<PlanStatus>> = mapOf(
    PlanStatus.CREATED to setOf(PlanStatus.INVITING, PlanStatus.CANCELLED, PlanStatus.ARCHIVED),
    PlanStatus.INVITING to setOf(PlanStatus.PLANNING, PlanStatus.CANCELLED, PlanStatus.ARCHIVED),
    PlanStatus.PLANNING to setOf(PlanStatus.REVIEWING, PlanStatus.SUSPENDED, PlanStatus.CANCELLED, PlanStatus.ARCHIVED),
    PlanStatus.REVIEWING to setOf(PlanStatus.PLANNING, PlanStatus.FINALIZED, PlanStatus.SUSPENDED, PlanStatus.CANCELLED),
    PlanStatus.SUSPENDED to setOf(PlanStatus.PLANNING, PlanStatus.REVIEWING, PlanStatus.CANCELLED, PlanStatus.ARCHIVED),
    PlanStatus.FINALIZED to setOf(PlanStatus.APPLYING, PlanStatus.ARCHIVED),
    PlanStatus.APPLYING to setOf(PlanStatus.APPLIED, PlanStatus.APPLY_FAILED),
    PlanStatus.APPLY_FAILED to setOf(PlanStatus.APPLYING, PlanStatus.CANCELLED, PlanStatus.ARCHIVED),
    PlanStatus.APPLIED to setOf(PlanStatus.ARCHIVED),
    PlanStatus.CANCELLED to setOf(PlanStatus.ARCHIVED),
    PlanStatus.ARCHIVED to emptySet(),
)

private val PLANNER_TRANSITIONS: Map<PlannerStatus, Set<PlannerStatus>> = mapOf(
    PlannerStatus.ACTIVE to setOf(
        PlannerStatus.THINKING, PlannerStatus.WAITING, PlannerStatus.SUSPENDED,
        PlannerStatus.LEFT, PlannerStatus.REMOVED,
    ),
    PlannerStatus.THINKING to setOf(
        PlannerStatus.ACTIVE, PlannerStatus.WAITING, PlannerStatus.SUSPENDED,
        PlannerStatus.LEFT, PlannerStatus.REMOVED,
    ),
    PlannerStatus.WAITING to setOf(
        PlannerStatus.ACTIVE, PlannerStatus.THINKING, PlannerStatus.SUSPENDED,
        PlannerStatus.LEFT, PlannerStatus.REMOVED,
    ),
    PlannerStatus.SUSPENDED to setOf(PlannerStatus.ACTIVE, PlannerStatus.LEFT, PlannerStatus.REMOVED),
    PlannerStatus.LEFT to emptySet(),
    PlannerStatus.REMOVED to emptySet(),
)

private val PROJECT_TRANSITIONS: Map<ProjectStatus, Set<ProjectStatus>> = mapOf(
    ProjectStatus.CREATED to setOf(ProjectStatus.ACTIVE, ProjectStatus.CANCELLED, ProjectStatus.ARCHIVED),
    ProjectStatus.ACTIVE to setOf(ProjectStatus.SUSPENDED, ProjectStatus.COMPLETED, ProjectStatus.CANCELLED),
    ProjectStatus.SUSPENDED to setOf(ProjectStatus.ACTIVE, ProjectStatus.CANCELLED),
    ProjectStatus.COMPLETED to setOf(ProjectStatus.ARCHIVED),
    ProjectStatus.CANCELLED to setOf(ProjectStatus.ARCHIVED),
    ProjectStatus.ARCHIVED to emptySet(),
)

fun checkPlanStatusTransition(from: PlanStatus, to: PlanStatus): Decision =
    if (to in (PLAN_TRANSITIONS[from] ?: emptySet())) allowed() else refused(Refusal.WRONG_STATUS)

fun checkPlannerStatusTransition(from: PlannerStatus, to: PlannerStatus): Decision =
    if (to in (PLANNER_TRANSITIONS[from] ?: emptySet())) allowed() else refused(Refusal.WRONG_STATUS)

fun checkProjectStatusTransition(from: ProjectStatus, to: ProjectStatus): Decision =
    if (to in (PROJECT_TRANSITIONS[from] ?: emptySet())) allowed() else refused(Refusal.WRONG_STATUS)

/** 招待の応答は PENDING からのみ。 */
fun checkInvitationResponse(status: InvitationStatus): Decision =
    if (status == InvitationStatus.PENDING) allowed() else refused(Refusal.WRONG_STATUS)

/** 計画・提案・確定に参加できる Planner か (§7.2 離脱者/解除者は履歴のみ)。 */
fun isActivePlanner(status: PlannerStatus): Boolean =
    status == PlannerStatus.ACTIVE || status == PlannerStatus.THINKING || status == PlannerStatus.WAITING

/** 新しい Revision を提案できるのは ACTIVE な Planner だけである (SUSPENDED は待機)。 */
fun canAuthorRevision(status: PlannerStatus): Boolean = isActivePlanner(status)

/**
 * 計画中の Plan か (Planner の追加・離脱・Revision の追加ができる)。
 * FINALIZED 以降は内容を変えられない。
 */
fun isPlanning(status: PlanStatus): Boolean =
    status == PlanStatus.CREATED || status == PlanStatus.INVITING || status == PlanStatus.PLANNING ||
        status == PlanStatus.REVIEWING || status == PlanStatus.SUSPENDED

/**
 * Project の親子に循環がないことを検査する (§19 Hierarchy)。
 * [parentId] が null なら Root。親が存在しない場合は NOT_FOUND、
 * 自分自身または子孫を親にしようとした場合は CYCLIC_DEPENDENCY。
 */
fun checkProjectParent(
    projectId: ProjectId,
    parentId: ProjectId?,
    lookup: (ProjectId) -> Project?,
): Decision {
    if (parentId == null) return allowed()
    if (parentId == projectId) return refused(Refusal.CYCLIC_DEPENDENCY)
    var current: ProjectId? = parentId
    val seen = HashSet<ProjectId>()
    while (current != null) {
        if (!seen.add(current)) return refused(Refusal.CYCLIC_DEPENDENCY)
        val project = lookup(current) ?: return refused(Refusal.NOT_FOUND)
        if (project.id == projectId) return refused(Refusal.CYCLIC_DEPENDENCY)
        current = project.parentId
    }
    return allowed()
}

/**
 * 確定した Revision と Plan の現在 Revision の一致 (§19 Finalization)。
 * 確定後に Revision が差し替えられた Plan は適用できない。
 */
fun checkFinalizedRevision(plan: Plan, finalizedRevisionId: PlanRevisionId): Decision =
    if (plan.activeRevisionId == finalizedRevisionId) allowed() else refused(Refusal.REVISION_MISMATCH)

/**
 * Replan の基準 Revision が Project の現在 Revision と一致するか (§19 Revision の競合検知)。
 * 作成時・確定時・適用時のすべてで使い、基準が古ければ `REVISION_MISMATCH` で拒否する。
 * 両方 null は Revision を持たない既存 Project の初回 Replan だけ (docs/design/28)。基準を省いたのに
 * Project が Revision を持つときも不一致 (現在 Revision を基準に指定し直す必要がある)。
 */
fun checkReplanBase(type: PlanType, base: ProjectRevisionId?, currentProjectRevisionId: ProjectRevisionId?): Decision {
    if (type != PlanType.REPLAN) return allowed()
    return if (base == currentProjectRevisionId) allowed() else refused(Refusal.REVISION_MISMATCH)
}

fun checkReplanBase(plan: Plan, currentProjectRevisionId: ProjectRevisionId?): Decision =
    checkReplanBase(plan.type, plan.baseProjectRevisionId, currentProjectRevisionId)
