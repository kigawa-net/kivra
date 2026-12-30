package net.kigawa.kivra.core.plan

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Refusal

/** Revision を持たない既存 Project の初回 Replan (docs/design/28-first-replan.md)。 */
class PlanFirstReplanTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC)
    private val plans = InMemoryPlanStore()
    private val planners = InMemoryPlannerStore()
    private val invitations = InMemoryPlanInvitationStore()
    private val revisions = InMemoryPlanRevisionStore()
    private val projects = InMemoryProjectStore()
    private var seq = 0
    private val manager = PlanManager(
        plans, planners, invitations, revisions, projects, clock,
        newPlanId = { "plan-${++seq}" },
        newPlannerId = { "planner-${++seq}" },
        newInvitationId = { "inv-${++seq}" },
        newRevisionId = { "rev-${++seq}" },
        newProjectRevisionId = { "prev-${++seq}" },
        newProjectId = { newUlid(clock.instant()) },
    )

    private val creator = ActivityId("act-creator")
    private val backend = ActivityId("act-backend")
    private val security = ActivityId("act-security")

    /** Plan を経ずに作られた既存 Project (V38 の `projects` 行と同じく Revision を持たず ACTIVE)。 */
    private fun legacyProject(): Project {
        val at = clock.instant().minusSeconds(3_600)
        val project = Project(
            id = ProjectId(newUlid(at)),
            parentId = null,
            currentRevisionId = null,
            status = ProjectStatus.ACTIVE,
            createdAt = at,
            updatedAt = at,
        )
        projects.put(project)
        return project
    }

    private fun inviteAndJoin(planId: PlanId, actor: ActivityId): Planner {
        val invitation = assertIs<PlanInvitationResult.Created>(
            manager.invite(planId, actor, EntityRef.Activity(creator)),
        ).invitation
        assertEquals(Decision.Allowed, manager.acceptInvitation(invitation.id))
        return manager.plannersOf(planId).first { it.activityId == actor }
    }

    private fun definition(name: String) = ProjectDefinition(
        name = name,
        description = "再計画",
        requirements = listOf(Requirement("OIDC")),
    )

    /** 招待 → 提案 → 評価 → 確定。確定の結果を返す。 */
    private fun driveToFinalized(plan: Plan, actor: ActivityId, name: String): PlanRevision {
        val planner = inviteAndJoin(plan.id, actor)
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(name), "初回の再計画"),
        ).revision
        assertEquals(Decision.Allowed, manager.openReview(plan.id))
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id))
        return revision
    }

    @Test
    fun `a project without a revision is replanned with revision 1 and keeps its id`() {
        val legacy = legacyProject()

        // 基準を省いて REPLAN を作れる。存在しない基準は INVALID_TARGET、無い対象は NOT_FOUND。
        val replan = assertIs<PlanCreationResult.Created>(
            manager.createPlan(creator, PlanType.REPLAN, "既存 Project の再計画", "", targetProjectId = legacy.id),
        ).plan
        assertNull(replan.baseProjectRevisionId)
        assertEquals(
            PlanCreationResult.Refused(Refusal.INVALID_TARGET),
            manager.createPlan(
                creator, PlanType.REPLAN, "x", "",
                targetProjectId = legacy.id, baseProjectRevisionId = ProjectRevisionId("no-such"),
            ),
        )
        assertEquals(
            PlanCreationResult.Refused(Refusal.NOT_FOUND),
            manager.createPlan(creator, PlanType.REPLAN, "x", "", targetProjectId = ProjectId(newUlid(clock.instant()))),
        )

        val revision = driveToFinalized(replan, backend, "既存 Project 改訂")
        val applied = assertIs<PlanApplyResult.Applied>(manager.apply(replan.id))
        assertFalse(applied.created)
        assertEquals(legacy.id, applied.project.id)
        assertEquals(revision.id, applied.revision.sourcePlanRevisionId)
        assertEquals(1L, applied.revision.revision)
        assertNull(applied.revision.previousRevisionId)
        assertEquals(applied.revision.id, applied.project.currentRevisionId)
        // ID・状態・作成時刻は変えない (名前と説明は Definition から写す)。
        val stored = projects.get(legacy.id)
        assertEquals(ProjectStatus.ACTIVE, stored?.status)
        assertEquals(legacy.createdAt, stored?.createdAt)
        assertEquals(listOf(1L), projects.revisionsOf(legacy.id).map { it.revision })

        // 再適用は冪等 (同じ Revision を返して新しく作らない)。
        val again = assertIs<PlanApplyResult.Applied>(manager.apply(replan.id))
        assertFalse(again.created)
        assertEquals(applied.revision.id, again.revision.id)
        assertEquals(1, projects.revisionsOf(legacy.id).size)

        // Revision を持ったら、基準を省いた REPLAN はもう作れない (現在 Revision を基準に指定する)。
        assertEquals(
            PlanCreationResult.Refused(Refusal.REVISION_MISMATCH),
            manager.createPlan(creator, PlanType.REPLAN, "x", "", targetProjectId = legacy.id),
        )
        // 改訂後は通常の REPLAN として基準を指定できる。
        assertIs<PlanCreationResult.Created>(
            manager.createPlan(
                creator, PlanType.REPLAN, "2 回目", "",
                targetProjectId = legacy.id, baseProjectRevisionId = applied.revision.id,
            ),
        )
    }

    @Test
    fun `only the first of two replans of a project without a revision is finalized`() {
        val legacy = legacyProject()
        // どちらも基準なしで作れているうちに、先に適用した方だけが通る。
        fun replan(name: String) = assertIs<PlanCreationResult.Created>(
            manager.createPlan(creator, PlanType.REPLAN, name, "", targetProjectId = legacy.id),
        ).plan

        val winner = replan("winner")
        val loser = replan("loser")
        driveToFinalized(winner, backend, "winner")
        assertEquals(1L, assertIs<PlanApplyResult.Applied>(manager.apply(winner.id)).revision.revision)

        // 遅れた方の基準 (なし) は古い (§19 Revision の競合)。評価の段階で拒否して REVIEWING に残る。
        val loserPlanner = inviteAndJoin(loser.id, security)
        val loserRevision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(loser.id, loserPlanner.id, definition("loser"), "loser"),
        ).revision
        assertEquals(Decision.Allowed, manager.openReview(loser.id))
        assertEquals(Decision.Refused(Refusal.REVISION_MISMATCH), manager.finalize(loser.id, loserRevision.id))
        assertEquals(PlanStatus.REVIEWING, manager.get(loser.id)?.status)
        assertEquals(1, projects.revisionsOf(legacy.id).size)
    }

    @Test
    fun `an omitted base of a plan made before this change is checked at apply`() {
        // checkReplanBase は作成・確定・適用のすべてで基準 (null を含む) と現在 Revision の一致を見る。
        val legacy = legacyProject()
        val replan = assertIs<PlanCreationResult.Created>(
            manager.createPlan(creator, PlanType.REPLAN, "初回", "", targetProjectId = legacy.id),
        ).plan
        val revision = driveToFinalized(replan, backend, "初回")

        // 確定後・適用前に、別の経路で Project が Revision を持ったとすると、適用は拒否する。
        val otherRevision = ProjectRevision(
            id = ProjectRevisionId("prev-elsewhere"),
            projectId = legacy.id,
            sourcePlanId = PlanId("plan-elsewhere"),
            sourcePlanRevisionId = PlanRevisionId("rev-elsewhere"),
            previousRevisionId = null,
            revision = 1,
            definition = definition("elsewhere"),
            createdAt = clock.instant(),
        )
        assertTrue(
            projects.putWithRevision(
                projects.get(legacy.id)!!.copy(currentRevisionId = otherRevision.id, updatedAt = clock.instant()),
                otherRevision,
            ),
        )
        val refused = assertIs<PlanApplyResult.Refused>(manager.apply(replan.id))
        assertEquals(Refusal.REVISION_MISMATCH, refused.reason)
        assertEquals(PlanStatus.APPLY_FAILED, manager.get(replan.id)?.status)
        assertEquals(otherRevision.id, projects.get(legacy.id)?.currentRevisionId)
        assertEquals(1, projects.revisionsOf(legacy.id).size)
        assertNull(projects.revisionBySourcePlanRevision(revision.id))
    }
}
