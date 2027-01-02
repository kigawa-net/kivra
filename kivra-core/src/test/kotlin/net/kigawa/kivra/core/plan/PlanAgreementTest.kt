package net.kigawa.kivra.core.plan

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Refusal

/** 合意形成ルール (docs/design/29-agreement-rule.md、仕様 §20 の未確定事項の暫定)。 */
class PlanAgreementTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC)
    private val plans = InMemoryPlanStore()
    private val planners = InMemoryPlannerStore()
    private val invitations = InMemoryPlanInvitationStore()
    private val revisions = InMemoryPlanRevisionStore()
    private val projects = InMemoryProjectStore()
    private var seq = 0
    private val judgments = InMemoryPlanJudgementStore()
    private val manager = PlanManager(
        plans, planners, invitations, revisions, projects, clock,
        newPlanId = { "plan-${++seq}" },
        newPlannerId = { "planner-${++seq}" },
        newInvitationId = { "inv-${++seq}" },
        newRevisionId = { "rev-${++seq}" },
        newProjectRevisionId = { "prev-${++seq}" },
        newProjectId = { newUlid(clock.instant()) },
        judgements = judgments,
        newJudgementId = { "judge-%03d".format(++seq) },
    )

    private val creator = ActivityId("act-creator")
    private val backend = ActivityId("act-backend")
    private val security = ActivityId("act-security")
    private val mobile = ActivityId("act-mobile")

    private fun definition() = ProjectDefinition(name = "SSO Platform", requirements = listOf(Requirement("OIDC")))

    private fun inviteAndJoin(planId: PlanId, actor: ActivityId): Planner {
        val invitation = assertIs<PlanInvitationResult.Created>(
            manager.invite(planId, actor, EntityRef.Activity(creator)),
        ).invitation
        assertEquals(Decision.Allowed, manager.acceptInvitation(invitation.id))
        return manager.plannersOf(planId).first { it.activityId == actor }
    }

    /** ルールを指定して Plan を作り、Planner を招待して Revision を評価中 (REVIEWING) にする。 */
    private fun reviewingPlan(rule: PlanAgreementRule, actors: List<ActivityId>): Pair<Plan, List<Planner>> {
        val created = assertIs<PlanCreationResult.Created>(
            manager.createPlan(creator, PlanType.CREATE, "Plan", "", agreementRule = rule),
        ).plan
        val joined = actors.map { inviteAndJoin(created.id, it) }
        assertIs<PlanRevisionResult.Created>(
            manager.addRevision(created.id, joined.first().id, definition(), "初版"),
        )
        assertEquals(Decision.Allowed, manager.openReview(created.id))
        return manager.get(created.id)!! to joined
    }

    @Test
    fun `the default rule is record only and finalize ignores the judgements`() {
        val plan = assertIs<PlanCreationResult.Created>(
            manager.createPlan(creator, PlanType.CREATE, "Plan", ""),
        ).plan
        assertEquals(PlanAgreementRule.RECORD_ONLY, plan.agreementRule)
        val backendPlanner = inviteAndJoin(plan.id, backend)
        val securityPlanner = inviteAndJoin(plan.id, security)
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, backendPlanner.id, definition(), "初版"),
        ).revision
        assertIs<PlanJudgementResult.Created>(
            manager.judge(plan.id, revision.id, securityPlanner.id, JudgementVerdict.REJECT),
        )
        assertEquals(Decision.Allowed, manager.openReview(plan.id))
        // 反対 1・未判断 1 でも RECORD_ONLY は確定できる (従来の条件のまま)。
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id))
    }

    @Test
    fun `unanimous needs every eligible planner to approve the revision`() {
        val (plan, joined) = reviewingPlan(PlanAgreementRule.UNANIMOUS, listOf(backend, security))
        val revision = manager.get(plan.id)?.activeRevisionId!!
        // 未判断の間は確定できない。
        assertEquals(Decision.Refused(Refusal.AGREEMENT_NOT_MET), manager.finalize(plan.id, revision))
        assertIs<PlanJudgementResult.Created>(
            manager.judge(plan.id, revision, joined[0].id, JudgementVerdict.APPROVE),
        )
        // 残り 1 人が未判断のままではまだ未達。
        assertEquals(Decision.Refused(Refusal.AGREEMENT_NOT_MET), manager.finalize(plan.id, revision))
        assertIs<PlanJudgementResult.Created>(
            manager.judge(plan.id, revision, joined[1].id, JudgementVerdict.REJECT),
        )
        assertEquals(Decision.Refused(Refusal.AGREEMENT_NOT_MET), manager.finalize(plan.id, revision))
        // 反対を賛同に変えると (最新の判断で数える) 全会一致になる。
        assertIs<PlanJudgementResult.Created>(
            manager.judge(plan.id, revision, joined[1].id, JudgementVerdict.APPROVE),
        )
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision))
        assertEquals(PlanStatus.FINALIZED, manager.get(plan.id)?.status)
    }

    @Test
    fun `with unanimous a planner who left no longer blocks`() {
        val (plan, joined) = reviewingPlan(PlanAgreementRule.UNANIMOUS, listOf(backend, security))
        val revision = manager.get(plan.id)?.activeRevisionId!!
        assertIs<PlanJudgementResult.Created>(manager.judge(plan.id, revision, joined[0].id, JudgementVerdict.APPROVE))
        assertIs<PlanJudgementResult.Created>(manager.judge(plan.id, revision, joined[1].id, JudgementVerdict.REJECT))
        assertEquals(Decision.Refused(Refusal.AGREEMENT_NOT_MET), manager.finalize(plan.id, revision))
        // 反対した Planner が離脱すると集計から外れ、残りの賛同だけで全会一致になる。
        assertEquals(Decision.Allowed, manager.leave(joined[1].id))
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision))
    }

    @Test
    fun `majority needs more approvals than rejections`() {
        val (plan, joined) = reviewingPlan(PlanAgreementRule.MAJORITY, listOf(backend, security, mobile))
        val revision = manager.get(plan.id)?.activeRevisionId!!
        assertIs<PlanJudgementResult.Created>(manager.judge(plan.id, revision, joined[0].id, JudgementVerdict.APPROVE))
        assertIs<PlanJudgementResult.Created>(manager.judge(plan.id, revision, joined[1].id, JudgementVerdict.REJECT))
        // 賛同 1・反対 1 (同数) は未達。未判断は数えない。
        assertEquals(Decision.Refused(Refusal.AGREEMENT_NOT_MET), manager.finalize(plan.id, revision))
        assertIs<PlanJudgementResult.Created>(manager.judge(plan.id, revision, joined[2].id, JudgementVerdict.APPROVE))
        // 賛同 2・反対 1 で成立。
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision))
    }
}
