package net.kigawa.kivra.core.plan

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Refusal

/** Plan 内の議論 (Discussion) の送信規則 (docs/design/22、仕様 §11)。 */
class PlanMessageTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC)
    private val plans = InMemoryPlanStore()
    private val planners = InMemoryPlannerStore()
    private val invitations = InMemoryPlanInvitationStore()
    private val revisions = InMemoryPlanRevisionStore()
    private val projects = InMemoryProjectStore()
    private val messages = InMemoryPlanMessageStore()
    private var seq = 0
    private val manager = PlanManager(
        plans, planners, invitations, revisions, projects, clock,
        newPlanId = { "plan-${++seq}" },
        newPlannerId = { "planner-${++seq}" },
        newProjectId = { newUlid(clock.instant()) },
        messages = messages,
    )

    private fun planWithPlanners(): Pair<Plan, List<Planner>> {
        val plan = assertIs<PlanCreationResult.Created>(
            manager.createPlan(ActivityId("act-creator"), PlanType.CREATE, "SSO Platform", ""),
        ).plan
        for (activity in listOf("act-backend", "act-security")) {
            val invitation = assertIs<PlanInvitationResult.Created>(
                manager.invite(plan.id, ActivityId(activity), EntityRef.Activity(ActivityId("act-creator"))),
            ).invitation
            assertEquals(
                net.kigawa.kivra.core.hierarchy.Decision.Allowed,
                manager.acceptInvitation(invitation.id),
            )
        }
        val joined = manager.plannersOf(plan.id)
        assertEquals(2, joined.size)
        return plan to joined
    }

    @Test
    fun `planners discuss inside the plan and everyone can read it`() {
        val (plan, plannersOfPlan) = planWithPlanners()
        val first = assertIs<PlanMessageResult.Created>(
            manager.sendMessage(plan.id, plannersOfPlan[0].id, "OIDC を中心にしたい"),
        ).message
        assertEquals(null, first.recipientPlannerId)
        assertEquals(listOf(first.id), manager.messagesOf(plan.id).map { it.id })
    }

    @Test
    fun `a direct message reaches only the addressed planner`() {
        val (plan, plannersOfPlan) = planWithPlanners()
        val message = assertIs<PlanMessageResult.Created>(
            manager.sendMessage(plan.id, plannersOfPlan[0].id, "親は Security が良い", plannersOfPlan[1].id),
        ).message
        assertEquals(plannersOfPlan[1].id, message.recipientPlannerId)
    }

    @Test
    fun `only planners of this plan can speak`() {
        val (plan, plannersOfPlan) = planWithPlanners()
        assertEquals(
            PlanMessageResult.Refused(Refusal.NOT_PLANNER),
            manager.sendMessage(plan.id, PlannerId("no-such"), "外部"),
        )
        // 他の計画の Planner は別物 (Plan ごとに独立、§6)。
        val other = assertIs<PlanCreationResult.Created>(
            manager.createPlan(ActivityId("act-creator"), PlanType.CREATE, "Other", ""),
        ).plan
        val otherInvitation = assertIs<PlanInvitationResult.Created>(
            manager.invite(other.id, ActivityId("act-security"), EntityRef.Activity(ActivityId("act-creator"))),
        ).invitation
        assertEquals(
            net.kigawa.kivra.core.hierarchy.Decision.Allowed,
            manager.acceptInvitation(otherInvitation.id),
        )
        val outsider = manager.plannersOf(other.id).single()
        assertEquals(
            PlanMessageResult.Refused(Refusal.NOT_PLANNER),
            manager.sendMessage(plan.id, outsider.id, "別の計画から"),
        )
        // 離脱した Planner は履歴のみ (docs/design/21 §2.3)。
        assertEquals(net.kigawa.kivra.core.hierarchy.Decision.Allowed, manager.leave(plannersOfPlan[0].id))
        assertEquals(
            PlanMessageResult.Refused(Refusal.NOT_PLANNER),
            manager.sendMessage(plan.id, plannersOfPlan[0].id, "離脱後"),
        )
    }

    @Test
    fun `suspended planners can still speak but not propose`() {
        val (plan, plannersOfPlan) = planWithPlanners()
        assertEquals(net.kigawa.kivra.core.hierarchy.Decision.Allowed, manager.changePlannerStatus(plannersOfPlan[0].id, PlannerStatus.SUSPENDED))
        assertIs<PlanMessageResult.Created>(manager.sendMessage(plan.id, plannersOfPlan[0].id, "待機中だが発言はできる"))
        assertEquals(
            PlanRevisionResult.Refused(Refusal.NOT_PLANNER),
            manager.addRevision(plan.id, plannersOfPlan[0].id, definition(), "待機中は提案できない"),
        )
    }

    @Test
    fun `terminal recipients and blank content are refused`() {
        val (plan, plannersOfPlan) = planWithPlanners()
        assertEquals(net.kigawa.kivra.core.hierarchy.Decision.Allowed, manager.leave(plannersOfPlan[1].id))
        assertEquals(
            PlanMessageResult.Refused(Refusal.NOT_PLANNER),
            manager.sendMessage(plan.id, plannersOfPlan[0].id, "宛先", plannersOfPlan[1].id),
        )
        assertEquals(
            PlanMessageResult.Refused(Refusal.INVALID_MODIFICATION),
            manager.sendMessage(plan.id, plannersOfPlan[0].id, "  "),
        )
        assertEquals(
            PlanMessageResult.Refused(Refusal.INVALID_MODIFICATION),
            manager.sendMessage(plan.id, plannersOfPlan[0].id, "a".repeat(MAX_PLAN_MESSAGE_LENGTH + 1)),
        )
    }

    @Test
    fun `a finalized plan is read only`() {
        val (plan, plannersOfPlan) = planWithPlanners()
        assertIs<PlanMessageResult.Created>(manager.sendMessage(plan.id, plannersOfPlan[0].id, "初版でいく"))
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(
                plan.id,
                plannersOfPlan[0].id,
                ProjectDefinition(name = "SSO Platform", completionCriteria = listOf("done")),
                "合意",
            ),
        ).revision
        manager.openReview(plan.id)
        manager.finalize(plan.id, revision.id)
        assertEquals(
            PlanMessageResult.Refused(Refusal.WRONG_STATUS),
            manager.sendMessage(plan.id, plannersOfPlan[1].id, "確定後"),
        )
        // 読み取りは確定後もできる (履歴)。
        assertTrue(manager.messagesOf(plan.id).isNotEmpty())
    }

    private fun definition() = ProjectDefinition(
        name = "SSO Platform",
        completionCriteria = listOf("ログインできる"),
    )
}
