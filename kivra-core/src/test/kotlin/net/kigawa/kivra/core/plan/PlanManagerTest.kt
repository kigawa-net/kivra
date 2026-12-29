package net.kigawa.kivra.core.plan

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.InMemoryActivityStore
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Refusal

class PlanManagerTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC)
    private val plans = InMemoryPlanStore()
    private val planners = InMemoryPlannerStore()
    private val invitations = InMemoryPlanInvitationStore()
    private val revisions = InMemoryPlanRevisionStore()
    private val projects = InMemoryProjectStore()
    private var seq = 0
    private val activities = InMemoryActivityStore()
    private val manager = PlanManager(
        plans, planners, invitations, revisions, projects, clock,
        newPlanId = { "plan-${++seq}" },
        newPlannerId = { "planner-${++seq}" },
        newInvitationId = { "inv-${++seq}" },
        newRevisionId = { "rev-${++seq}" },
        newProjectRevisionId = { "prev-${++seq}" },
        newProjectId = { newUlid(clock.instant()) },
        activities = activities,
    )

    private val creator = ActivityId("act-creator")
    private val backend = ActivityId("act-backend")
    private val security = ActivityId("act-security")

    private fun createPlan(name: String = "SSO Platform"): Plan {
        val result = manager.createPlan(creator, PlanType.CREATE, name, "OIDC 基盤")
        assertIs<PlanCreationResult.Created>(result)
        return result.plan
    }

    private fun inviteAndJoin(planId: PlanId, activity: ActivityId): Planner {
        val result = manager.invite(planId, activity, EntityRef.Activity(creator))
        val invitation = assertIs<PlanInvitationResult.Created>(result).invitation
        assertEquals(activity, invitation.activityId)
        assertEquals(Decision.Allowed, manager.acceptInvitation(invitation.id))
        return manager.plannersOf(planId).first { it.activityId == activity }
    }

    private fun definition(
        name: String = "SSO Platform",
        parent: ProjectId? = null,
        parentActivity: ActivityId? = null,
    ) = ProjectDefinition(
        name = name,
        description = "統合認証",
        parentProjectId = parent,
        parentActivityId = parentActivity,
        requirements = listOf(Requirement("OIDC")),
        completionCriteria = listOf("ログインできる"),
    )

    @Test
    fun `parent activity is validated and carried to the created project`() {
        activities.put(
            Activity(
                id = creator, parentId = null, type = ActivityType.AI, name = "creator", description = "",
                operation = OperationDefinition(kind = "noop"),
                domainBindPerms = setOf(DomainBindPerm(emptySet())),
                scopedBindPerms = setOf(ScopedBindPerm(emptySet())),
                revision = 0, status = ActivityStatus.ACTIVE,
            ),
        )
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        // 存在しない親 Activity は拒否する (fail-closed)。
        assertEquals(
            PlanRevisionResult.Refused(Refusal.NOT_FOUND),
            manager.addRevision(plan.id, planner.id, definition(parentActivity = ActivityId("no-such")), "x"),
        )
        assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(parentActivity = creator), "初版"),
        )
        assertEquals(Decision.Allowed, manager.openReview(plan.id))
        val active = assertNotNull(manager.get(plan.id)?.activeRevisionId)
        assertEquals(Decision.Allowed, manager.finalize(plan.id, active))
        val applied = assertIs<PlanApplyResult.Applied>(manager.apply(plan.id))
        assertEquals(creator, applied.project.parentActivityId)
        assertEquals(creator, projects.get(applied.project.id)?.parentActivityId)
    }

    @Test
    fun `create plan has no parent and starts CREATED`() {
        val plan = createPlan()
        assertEquals(PlanStatus.CREATED, plan.status)
        assertNull(plan.targetProjectId)
        assertNull(plan.baseProjectRevisionId)
        assertNull(plan.activeRevisionId)
        assertEquals(plan.id, manager.get(plan.id)?.id)
        assertEquals(listOf(plan.id), manager.createdBy(creator).map { it.id })
    }

    @Test
    fun `CREATE plan rejects a target project`() {
        val result = manager.createPlan(
            creator, PlanType.CREATE, "x", "",
            targetProjectId = ProjectId(newUlid(clock.instant())),
        )
        assertEquals(PlanCreationResult.Refused(Refusal.INVALID_TARGET), result)
    }

    @Test
    fun `invite accept and leave keep the history`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        assertEquals(PlanStatus.PLANNING, manager.get(plan.id)?.status)
        assertEquals(PlannerStatus.ACTIVE, planner.status)
        assertEquals(Decision.Allowed, manager.leave(planner.id))
        val left = assertNotNull(manager.planner(planner.id))
        assertEquals(PlannerStatus.LEFT, left.status)
        assertNotNull(left.leftAt)
        // 履歴は保持し、行は消さない (§7.2)。
        assertEquals(listOf(planner.id), manager.plannersOf(plan.id).map { it.id })
    }

    @Test
    fun `the same activity cannot join one plan twice`() {
        val plan = createPlan()
        inviteAndJoin(plan.id, backend)
        assertEquals(
            PlanInvitationResult.Refused(Refusal.ALREADY_EXISTS),
            manager.invite(plan.id, backend, EntityRef.Activity(creator)),
        )
    }

    @Test
    fun `only a planner of the plan can author a revision`() {
        val plan = createPlan()
        inviteAndJoin(plan.id, backend)
        val outsider = PlannerId("no-such-planner")
        assertEquals(
            PlanRevisionResult.Refused(Refusal.NOT_PLANNER),
            manager.addRevision(plan.id, outsider, definition(), "理由"),
        )
        val outsiderPlan = createPlan("Other")
        val otherPlanner = inviteAndJoin(outsiderPlan.id, security)
        assertEquals(
            PlanRevisionResult.Refused(Refusal.NOT_PLANNER),
            manager.addRevision(plan.id, otherPlanner.id, definition(), "理由"),
        )
    }

    @Test
    fun `apply creates the project once with revision 1`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(), "初版"),
        ).revision
        assertEquals(Decision.Allowed, manager.openReview(plan.id))
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id))
        assertEquals(PlanStatus.FINALIZED, manager.get(plan.id)?.status)

        val applied = assertIs<PlanApplyResult.Applied>(manager.apply(plan.id))
        assertTrue(applied.created)
        assertEquals(1, applied.revision.revision)
        assertEquals(plan.id, applied.revision.sourcePlanId)
        assertEquals(revision.id, applied.revision.sourcePlanRevisionId)
        assertNull(applied.revision.previousRevisionId)
        assertEquals(ProjectStatus.CREATED, applied.project.status)
        assertEquals(applied.revision.id, applied.project.currentRevisionId)
        assertEquals(PlanStatus.APPLIED, manager.get(plan.id)?.status)

        val again = assertIs<PlanApplyResult.Applied>(manager.apply(plan.id))
        assertEquals(false, again.created)
        assertEquals(applied.revision.id, again.revision.id)
        assertEquals(listOf(applied.revision.id), projects.revisionsOf(applied.project.id).map { it.id })
    }

    @Test
    fun `finalize needs a review and an active planner`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(), "初版"),
        ).revision
        assertEquals(Decision.Refused(Refusal.WRONG_STATUS), manager.finalize(plan.id, revision.id))

        assertEquals(Decision.Allowed, manager.openReview(plan.id))
        assertEquals(Decision.Allowed, manager.leave(planner.id))
        assertEquals(Decision.Refused(Refusal.NO_ACTIVE_PLANNERS), manager.finalize(plan.id, revision.id))
    }

    @Test
    fun `a stale finalized revision cannot be applied`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        val first = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(), "初版"),
        ).revision
        val second = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(), "改訂"),
        ).revision
        assertEquals(Decision.Allowed, manager.openReview(plan.id))
        assertEquals(Decision.Refused(Refusal.REVISION_MISMATCH), manager.finalize(plan.id, first.id))
        assertEquals(Decision.Allowed, manager.finalize(plan.id, second.id))
        assertEquals(2, second.revision)
    }

    @Test
    fun `replan adds a revision and keeps the project id`() {
        val createPlan = createPlan()
        val planner = inviteAndJoin(createPlan.id, backend)
        val firstDefinition = definition("SSO Platform")
        val firstPlanRevision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(createPlan.id, planner.id, firstDefinition, "初版"),
        ).revision
        manager.openReview(createPlan.id)
        assertEquals(Decision.Allowed, manager.finalize(createPlan.id, firstPlanRevision.id))
        val created = assertIs<PlanApplyResult.Applied>(manager.apply(createPlan.id))

        val replanResult = manager.createPlan(
            creator, PlanType.REPLAN, "SSO Platform 改訂", "アーキテクチャ変更",
            targetProjectId = created.project.id,
            baseProjectRevisionId = created.revision.id,
        )
        val replan = assertIs<PlanCreationResult.Created>(replanResult).plan
        assertEquals(PlanType.REPLAN, replan.type)

        // Creator は自動で Planner にならない (§5.3)。
        assertTrue(manager.plannersOf(replan.id).isEmpty())
        val reviewer = inviteAndJoin(replan.id, security)
        val nextDefinition = definition("SSO Platform", parent = null).copy(strategy = "認証基盤の分割")
        val secondPlanRevision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(replan.id, reviewer.id, nextDefinition, "改訂"),
        ).revision
        manager.openReview(replan.id)
        assertEquals(Decision.Allowed, manager.finalize(replan.id, secondPlanRevision.id))
        val applied = assertIs<PlanApplyResult.Applied>(manager.apply(replan.id))
        assertEquals(false, applied.created)
        assertEquals(created.project.id, applied.project.id)
        assertEquals(2, applied.revision.revision)
        assertEquals(created.revision.id, applied.revision.previousRevisionId)
        assertEquals(applied.revision.id, applied.project.currentRevisionId)
        assertEquals(listOf(1L, 2L), projects.revisionsOf(created.project.id).map { it.revision })
    }

    @Test
    fun `replan refuses a base revision that is no longer current`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        val rev = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(), "初版"),
        ).revision
        manager.openReview(plan.id)
        manager.finalize(plan.id, rev.id)
        val created = assertIs<PlanApplyResult.Applied>(manager.apply(plan.id))

        val stale = assertIs<PlanCreationResult.Refused>(
            manager.createPlan(
                creator, PlanType.REPLAN, "stale", "",
                targetProjectId = created.project.id,
                baseProjectRevisionId = ProjectRevisionId("missing"),
            ),
        )
        assertEquals(Refusal.INVALID_TARGET, stale.reason)

        val missingTarget = assertIs<PlanCreationResult.Refused>(
            manager.createPlan(
                creator, PlanType.REPLAN, "missing", "",
                targetProjectId = ProjectId(newUlid(clock.instant())),
                baseProjectRevisionId = created.revision.id,
            ),
        )
        assertEquals(Refusal.NOT_FOUND, missingTarget.reason)
    }

    @Test
    fun `a project cannot become its own parent or a descendant parent`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        val rev = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(), "初版"),
        ).revision
        manager.openReview(plan.id)
        manager.finalize(plan.id, rev.id)
        val root = assertIs<PlanApplyResult.Applied>(manager.apply(plan.id)).project

        val childPlan = createPlan("Child")
        val childPlanner = inviteAndJoin(childPlan.id, security)
        val childRev = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(childPlan.id, childPlanner.id, definition("Child", parent = root.id), "子"),
        ).revision
        manager.openReview(childPlan.id)
        manager.finalize(childPlan.id, childRev.id)
        val child = assertIs<PlanApplyResult.Applied>(manager.apply(childPlan.id)).project
        assertEquals(root.id, child.parentId)

        // 子を親にすると循環する: 提案の時点で拒否する (root の再計画で子を親に指名)。
        val replan = assertIs<PlanCreationResult.Created>(
            manager.createPlan(
                creator, PlanType.REPLAN, "root 再計画", "",
                targetProjectId = root.id,
                baseProjectRevisionId = root.currentRevisionId,
            ),
        ).plan
        val rootReviewer = inviteAndJoin(replan.id, backend)
        assertEquals(
            Refusal.CYCLIC_DEPENDENCY,
            assertIs<PlanRevisionResult.Refused>(
                manager.addRevision(replan.id, rootReviewer.id, definition("Root", parent = child.id), "循環"),
            ).reason,
        )
        // 自分自身を親にすることも拒否する。
        assertEquals(
            Refusal.CYCLIC_DEPENDENCY,
            assertIs<PlanRevisionResult.Refused>(
                manager.addRevision(replan.id, rootReviewer.id, definition("Root", parent = root.id), "自己"),
            ).reason,
        )
        assertTrue(projects.childrenOf(root.id).any { it.id == child.id })
    }

    @Test
    fun `a removed planner cannot author a revision`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        assertEquals(Decision.Allowed, manager.remove(planner.id))
        assertEquals(
            PlanRevisionResult.Refused(Refusal.NOT_PLANNER),
            manager.addRevision(plan.id, planner.id, definition(), "解除後"),
        )
    }

    @Test
    fun `plans and invitations of an activity are filterable`() {
        val plan = createPlan()
        inviteAndJoin(plan.id, backend)
        // 参加中の一覧 (docs/design/21 §2.5)。参加していない Activity は出ない。
        assertEquals(listOf(plan.id), manager.plansOfPlanner(backend).map { it.id })
        assertTrue(manager.plansOfPlanner(security).isEmpty())

        // 招待待ち: PENDING のみ (承諾済みは出さない)。
        val invitation = assertIs<PlanInvitationResult.Created>(
            manager.invite(plan.id, security, EntityRef.Activity(creator)),
        ).invitation
        assertEquals(listOf(invitation.id), manager.invitationsFor(security).map { it.id })
        manager.acceptInvitation(invitation.id)
        assertTrue(manager.invitationsFor(security).isEmpty())
        assertEquals(listOf(invitation.id), manager.invitationsFor(security, pendingOnly = false).map { it.id })
    }

    @Test
    fun `a replan with a stale base cannot be finalized`() {
        // 初回の計画で Project を作り、Revision 1 を確定する。
        val first = createPlan()
        val firstPlanner = inviteAndJoin(first.id, backend)
        val firstRevision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(first.id, firstPlanner.id, definition(), "初版"),
        ).revision
        manager.openReview(first.id)
        assertEquals(Decision.Allowed, manager.finalize(first.id, firstRevision.id))
        val created = assertIs<PlanApplyResult.Applied>(manager.apply(first.id))

        // 基準が Revision 1 で有効なうちに 2 つの REPLAN を作る。
        fun replanPlan(name: String) = assertIs<PlanCreationResult.Created>(
            manager.createPlan(
                creator, PlanType.REPLAN, name, "",
                targetProjectId = created.project.id,
                baseProjectRevisionId = created.revision.id,
            ),
        ).plan
        val winner = replanPlan("winner")
        val loser = replanPlan("loser")
        val loserPlanner = inviteAndJoin(loser.id, security)
        val loserRevision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(loser.id, loserPlanner.id, definition(), "loser"),
        ).revision
        manager.openReview(loser.id)

        // winner が先に適用して Project の Revision が進む。
        val winnerPlanner = inviteAndJoin(winner.id, backend)
        val winnerRevision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(winner.id, winnerPlanner.id, definition(), "winner"),
        ).revision
        manager.openReview(winner.id)
        assertEquals(Decision.Allowed, manager.finalize(winner.id, winnerRevision.id))
        assertEquals(2L, assertIs<PlanApplyResult.Applied>(manager.apply(winner.id)).revision.revision)

        // loser の基準は古い (§19 Revision の競合)。評価の段階 (確定) で拒否する。
        assertEquals(Decision.Refused(Refusal.REVISION_MISMATCH), manager.finalize(loser.id, loserRevision.id))
        assertEquals(PlanStatus.REVIEWING, manager.get(loser.id)?.status)
    }

    @Test
    fun `suspended and cancelled plans do not accept revisions`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        assertEquals(Decision.Allowed, manager.changeStatus(plan.id, PlanStatus.SUSPENDED))
        assertEquals(
            PlanRevisionResult.Refused(Refusal.WRONG_STATUS),
            manager.addRevision(plan.id, planner.id, definition(), "停止中"),
        )
        assertEquals(Decision.Allowed, manager.changeStatus(plan.id, PlanStatus.CANCELLED))
        assertEquals(Decision.Refused(Refusal.WRONG_STATUS), manager.changeStatus(plan.id, PlanStatus.PLANNING))
    }
}
