package net.kigawa.kivra.core.plan

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Refusal

class PlanMemoryTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC)
    private val plans = InMemoryPlanStore()
    private val planners = InMemoryPlannerStore()
    private val invitations = InMemoryPlanInvitationStore()
    private val revisions = InMemoryPlanRevisionStore()
    private val projects = InMemoryProjectStore()
    private val memories = InMemoryPlannerMemoryStore()
    private var seq = 0
    private val manager = PlanManager(
        plans, planners, invitations, revisions, projects, clock,
        newPlanId = { "plan-${++seq}" },
        newPlannerId = { "planner-${++seq}" },
        newInvitationId = { "inv-${++seq}" },
        newRevisionId = { "rev-${++seq}" },
        newProjectRevisionId = { "prev-${++seq}" },
        newProjectId = { newUlid(clock.instant()) },
        memories = memories,
        newMemoryId = { "memory-%03d".format(++seq) },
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
        description = "統合認証",
        requirements = listOf(Requirement("OIDC")),
    )

    @Test
    fun `context composes the plan state for a planner`() {
        val plan = createPlan()
        val backendPlanner = inviteAndJoin(plan.id, backend)
        val securityPlanner = inviteAndJoin(plan.id, security)
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, backendPlanner.id, definition(), "初版"),
        ).revision
        manager.openReview(plan.id)
        assertIs<PlanMessageResult.Created>(manager.sendMessage(plan.id, backendPlanner.id, "OIDC を中心にしたい"))
        val memory = assertIs<PlanMemoryResult.Created>(
            manager.addMemory(plan.id, backendPlanner.id, "論点: SSO の対象範囲"),
        ).memory
        assertIs<PlanMemoryResult.Created>(manager.addMemory(plan.id, backendPlanner.id, "次: コスト試算"))

        val ctx = assertNotNull(manager.contextOf(plan.id, backendPlanner.id))
        assertEquals(plan.id, ctx.plan.id)
        assertEquals(backendPlanner.id, ctx.planner.id)
        // 参加者は全 Planner (作業メモはこの Planner のものだけ)。
        assertEquals(setOf(backendPlanner.id, securityPlanner.id), ctx.planners.map { it.id }.toSet())
        assertEquals(revision.id, ctx.activeRevision?.id)
        assertEquals("初版", ctx.activeRevision?.rationale)
        assertNull(ctx.targetProject)
        assertEquals(listOf("OIDC を中心にしたい"), ctx.messages.map { it.content })
        assertEquals(listOf("論点: SSO の対象範囲", "次: コスト試算"), ctx.memories.map { it.content })
        assertEquals(memory.id, ctx.memories.first().id)

        // 別の Planner のコンテキストには、その Planner の作業メモだけが入る。
        val otherCtx = assertNotNull(manager.contextOf(plan.id, securityPlanner.id))
        assertEquals(2, otherCtx.planners.size)
        assertEquals(1, otherCtx.messages.size)
        assertEquals(emptyList(), otherCtx.memories)

        // 未知の Plan / この Plan に属さない Planner は null。
        assertNull(manager.contextOf(PlanId("no-such"), backendPlanner.id))
        val otherPlan = createPlan("other")
        val otherPlanner = inviteAndJoin(otherPlan.id, security)
        assertNull(manager.contextOf(plan.id, otherPlanner.id))
    }

    @Test
    fun `a replan context carries the target project`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(), "初版"),
        ).revision
        manager.openReview(plan.id)
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id))
        val applied = assertIs<PlanApplyResult.Applied>(manager.apply(plan.id))

        val replan = assertIs<PlanCreationResult.Created>(
            manager.createPlan(
                creator, PlanType.REPLAN, "改訂", "",
                targetProjectId = applied.project.id,
                baseProjectRevisionId = applied.revision.id,
            ),
        ).plan
        val replanPlanner = inviteAndJoin(replan.id, security)
        val ctx = assertNotNull(manager.contextOf(replan.id, replanPlanner.id))
        assertEquals(applied.project.id, ctx.targetProject?.id)
        assertEquals(applied.revision.id, ctx.targetProject?.currentRevisionId)
        assertNull(ctx.activeRevision)
    }

    @Test
    fun `memory write is refused after finalize and for left planners`() {
        val plan = createPlan()
        val backendPlanner = inviteAndJoin(plan.id, backend)
        val securityPlanner = inviteAndJoin(plan.id, security)

        // 空・長すぎる本文は拒否。
        assertEquals(
            PlanMemoryResult.Refused(Refusal.INVALID_MODIFICATION),
            manager.addMemory(plan.id, backendPlanner.id, "  "),
        )
        assertEquals(
            PlanMemoryResult.Refused(Refusal.INVALID_MODIFICATION),
            manager.addMemory(plan.id, backendPlanner.id, "x".repeat(MAX_PLANNER_MEMORY_LENGTH + 1)),
        )
        // 別の Plan の Planner・未知の ID は NOT_PLANNER、未知の Plan は NOT_FOUND。
        val otherPlan = createPlan("other")
        val otherPlanner = inviteAndJoin(otherPlan.id, security)
        assertEquals(
            PlanMemoryResult.Refused(Refusal.NOT_PLANNER),
            manager.addMemory(plan.id, otherPlanner.id, "x"),
        )
        assertEquals(
            PlanMemoryResult.Refused(Refusal.NOT_FOUND),
            manager.addMemory(PlanId("no-such"), backendPlanner.id, "x"),
        )

        // SUSPENDED は発言できるので作業メモも書ける (議論と同じ規則)。
        assertEquals(Decision.Allowed, manager.changePlannerStatus(backendPlanner.id, PlannerStatus.SUSPENDED))
        assertIs<PlanMemoryResult.Created>(manager.addMemory(plan.id, backendPlanner.id, "待機中のメモ"))
        assertEquals(Decision.Allowed, manager.changePlannerStatus(backendPlanner.id, PlannerStatus.ACTIVE))

        // LEFT の Planner は書けない (履歴のみ、§7.2)。
        assertEquals(Decision.Allowed, manager.leave(securityPlanner.id))
        assertEquals(
            PlanMemoryResult.Refused(Refusal.NOT_PLANNER),
            manager.addMemory(plan.id, securityPlanner.id, "x"),
        )

        // 確定後は読み取りだけ。
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, backendPlanner.id, definition(), "初版"),
        ).revision
        manager.openReview(plan.id)
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id))
        assertEquals(
            PlanMemoryResult.Refused(Refusal.WRONG_STATUS),
            manager.addMemory(plan.id, backendPlanner.id, "確定後"),
        )
        // 既存のメモは読める。
        assertEquals(1, manager.memoriesOf(plan.id, backendPlanner.id).size)
    }
}
