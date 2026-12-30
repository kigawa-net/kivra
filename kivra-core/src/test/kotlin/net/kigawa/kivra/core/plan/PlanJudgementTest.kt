package net.kigawa.kivra.core.plan

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Refusal

class PlanJudgementTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC)
    private val plans = InMemoryPlanStore()
    private val planners = InMemoryPlannerStore()
    private val invitations = InMemoryPlanInvitationStore()
    private val revisions = InMemoryPlanRevisionStore()
    private val projects = InMemoryProjectStore()
    private val judgements = InMemoryPlanJudgementStore()
    private var seq = 0
    private val manager = PlanManager(
        plans, planners, invitations, revisions, projects, clock,
        newPlanId = { "plan-${++seq}" },
        newPlannerId = { "planner-${++seq}" },
        newInvitationId = { "inv-${++seq}" },
        newRevisionId = { "rev-${++seq}" },
        newProjectRevisionId = { "prev-${++seq}" },
        newProjectId = { newUlid(clock.instant()) },
        judgements = judgements,
        // 固定クロックでは createdAt が同値になるため、ID で順序を確定させる。
        newJudgementId = { "judge-%03d".format(++seq) },
    )

    private val creator = ActivityId("act-creator")
    private val backend = ActivityId("act-backend")
    private val security = ActivityId("act-security")

    private fun createPlan(name: String = "SSO Platform"): Plan =
        assertIs<PlanCreationResult.Created>(manager.createPlan(creator, PlanType.CREATE, name, "")).plan

    private fun inviteAndJoin(planId: PlanId, actor: ActivityId): Planner {
        val invitation = assertIs<PlanInvitationResult.Created>(
            manager.invite(planId, actor, EntityRef.Activity(creator)),
        ).invitation
        assertEquals(Decision.Allowed, manager.acceptInvitation(invitation.id))
        return manager.plannersOf(planId).first { it.activityId == actor }
    }

    private fun definition(name: String = "SSO Platform") = ProjectDefinition(
        name = name,
        requirements = listOf(Requirement("OIDC")),
    )

    @Test
    fun `judgements are recorded per planner and the summary counts the latest judgement`() {
        val plan = createPlan()
        val backendPlanner = inviteAndJoin(plan.id, backend)
        val securityPlanner = inviteAndJoin(plan.id, security)
        val third = inviteAndJoin(plan.id, ActivityId("act-mobile"))
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, backendPlanner.id, definition(), "初版"),
        ).revision

        // 誰も判断していなければ全員未判断。
        val empty = manager.judgementSummary(plan.id, revision.id)
        assertEquals(emptyList(), empty.approved)
        assertEquals(emptyList(), empty.rejected)
        assertEquals(setOf(backendPlanner.id, securityPlanner.id, third.id), empty.pending.toSet())

        val approve = assertIs<PlanJudgementResult.Created>(
            manager.judge(plan.id, revision.id, backendPlanner.id, JudgementVerdict.APPROVE, "範囲は妥当"),
        ).judgement
        val reject = assertIs<PlanJudgementResult.Created>(
            manager.judge(plan.id, revision.id, securityPlanner.id, JudgementVerdict.REJECT, "コストが未試算"),
        ).judgement
        assertEquals("範囲は妥当", approve.comment)
        assertEquals(JudgementVerdict.REJECT, reject.verdict)

        val once = manager.judgementSummary(plan.id, revision.id)
        assertEquals(listOf(backendPlanner.id), once.approved)
        assertEquals(listOf(securityPlanner.id), once.rejected)
        assertEquals(listOf(third.id), once.pending)

        // 判断を変えると履歴は残り、集計は最新で数える (反対 → 賛同)。
        assertIs<PlanJudgementResult.Created>(manager.judge(plan.id, revision.id, securityPlanner.id, JudgementVerdict.APPROVE))
        val changed = manager.judgementSummary(plan.id, revision.id)
        assertEquals(setOf(backendPlanner.id, securityPlanner.id), changed.approved.toSet())
        assertEquals(emptyList(), changed.rejected)
        assertEquals(3, manager.judgementsOf(plan.id, revision.id).size)
        assertEquals(listOf(approve.id, reject.id), manager.judgementsOf(plan.id, revision.id).take(2).map { it.id })

        // 離脱した Planner の判断は履歴に残るが、集計からは外れる。
        assertEquals(Decision.Allowed, manager.leave(securityPlanner.id))
        val left = manager.judgementSummary(plan.id, revision.id)
        assertEquals(listOf(backendPlanner.id), left.approved)
        assertEquals(listOf(third.id), left.pending)
        assertEquals(3, manager.judgementsOf(plan.id, revision.id).size)

        // 確定は判断の集計を見ない (合意形成の方式は未確定。現状は Review 済み + ACTIVE Planner 1 人以上)。
        assertEquals(Decision.Allowed, manager.openReview(plan.id))
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id))
    }

    @Test
    fun `judging is refused outside the proposing states and for ineligible planners`() {
        val plan = createPlan()
        val other = createPlan("other")
        val backendPlanner = inviteAndJoin(plan.id, backend)
        val securityPlanner = inviteAndJoin(plan.id, security)
        val otherPlanner = inviteAndJoin(other.id, ActivityId("act-mobile"))
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, backendPlanner.id, definition(), "初版"),
        ).revision
        val otherRevision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(other.id, otherPlanner.id, definition("other"), "初版"),
        ).revision

        // 未知の Plan / Revision、別 Plan の Revision。
        assertEquals(
            PlanJudgementResult.Refused(Refusal.NOT_FOUND),
            manager.judge(PlanId("no-such"), revision.id, backendPlanner.id, JudgementVerdict.APPROVE),
        )
        assertEquals(
            PlanJudgementResult.Refused(Refusal.NOT_FOUND),
            manager.judge(plan.id, PlanRevisionId("no-such"), backendPlanner.id, JudgementVerdict.APPROVE),
        )
        assertEquals(
            PlanJudgementResult.Refused(Refusal.INVALID_TARGET),
            manager.judge(plan.id, otherRevision.id, backendPlanner.id, JudgementVerdict.APPROVE),
        )
        // 別 Plan の Planner・未知の Planner は NOT_PLANNER。
        assertEquals(
            PlanJudgementResult.Refused(Refusal.NOT_PLANNER),
            manager.judge(plan.id, revision.id, otherPlanner.id, JudgementVerdict.APPROVE),
        )
        assertEquals(
            PlanJudgementResult.Refused(Refusal.NOT_PLANNER),
            manager.judge(plan.id, revision.id, PlannerId("no-such"), JudgementVerdict.APPROVE),
        )
        // コメントが長すぎる。
        assertEquals(
            PlanJudgementResult.Refused(Refusal.INVALID_MODIFICATION),
            manager.judge(plan.id, revision.id, backendPlanner.id, JudgementVerdict.APPROVE, "x".repeat(MAX_JUDGEMENT_COMMENT_LENGTH + 1)),
        )
        // SUSPENDED の Planner は判断できない (提案と同じ)。
        assertEquals(Decision.Allowed, manager.changePlannerStatus(securityPlanner.id, PlannerStatus.SUSPENDED))
        assertEquals(
            PlanJudgementResult.Refused(Refusal.NOT_PLANNER),
            manager.judge(plan.id, revision.id, securityPlanner.id, JudgementVerdict.APPROVE),
        )
        assertEquals(Decision.Allowed, manager.changePlannerStatus(securityPlanner.id, PlannerStatus.ACTIVE))
        // 離脱後も不可。
        assertEquals(Decision.Allowed, manager.leave(securityPlanner.id))
        assertEquals(
            PlanJudgementResult.Refused(Refusal.NOT_PLANNER),
            manager.judge(plan.id, revision.id, securityPlanner.id, JudgementVerdict.APPROVE),
        )
        assertTrue(judgements.ofPlan(plan.id).isEmpty())

        // 一時停止中・確定後の Plan は判断を受け付けない (読み取りだけ)。
        assertEquals(Decision.Allowed, manager.changeStatus(plan.id, PlanStatus.SUSPENDED))
        assertEquals(
            PlanJudgementResult.Refused(Refusal.WRONG_STATUS),
            manager.judge(plan.id, revision.id, backendPlanner.id, JudgementVerdict.APPROVE),
        )
        assertEquals(Decision.Allowed, manager.changeStatus(plan.id, PlanStatus.REVIEWING))
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id))
        assertEquals(
            PlanJudgementResult.Refused(Refusal.WRONG_STATUS),
            manager.judge(plan.id, revision.id, backendPlanner.id, JudgementVerdict.APPROVE),
        )
    }
}
