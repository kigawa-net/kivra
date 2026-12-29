package net.kigawa.kivra.core.plan

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Refusal

class PlanAuditTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC)
    private val plans = InMemoryPlanStore()
    private val planners = InMemoryPlannerStore()
    private val invitations = InMemoryPlanInvitationStore()
    private val revisions = InMemoryPlanRevisionStore()
    private val projects = InMemoryProjectStore()
    private val audit = InMemoryPlanAuditStore()
    private var seq = 0
    private val manager = PlanManager(
        plans, planners, invitations, revisions, projects, clock,
        newPlanId = { "plan-${++seq}" },
        newPlannerId = { "planner-${++seq}" },
        newInvitationId = { "inv-${++seq}" },
        newRevisionId = { "rev-${++seq}" },
        newProjectRevisionId = { "prev-${++seq}" },
        newProjectId = { newUlid(clock.instant()) },
        audit = audit,
        // 固定クロックでは occurredAt が同値になるため、ID で順序を確定させる (docs/design/24)。
        newAuditId = { "audit-%03d".format(++seq) },
    )

    private val creator = ActivityId("act-creator")
    private val backend = ActivityId("act-backend")
    private val security = ActivityId("act-security")

    private fun createPlan(name: String = "SSO Platform"): Plan {
        val result = manager.createPlan(creator, PlanType.CREATE, name, "OIDC 基盤")
        return assertIs<PlanCreationResult.Created>(result).plan
    }

    private fun inviteAndJoin(planId: PlanId, activity: ActivityId): Planner {
        val invitation = assertIs<PlanInvitationResult.Created>(
            manager.invite(planId, activity, EntityRef.Activity(creator)),
        ).invitation
        assertEquals(Decision.Allowed, manager.acceptInvitation(invitation.id))
        return manager.plannersOf(planId).first { it.activityId == activity }
    }

    private fun definition(name: String = "SSO Platform") = ProjectDefinition(
        name = name,
        description = "統合認証",
        requirements = listOf(Requirement("OIDC")),
        completionCriteria = listOf("ログインできる"),
    )

    private fun appliedPlan(): PlanApplyResult.Applied {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(), "初版"),
        ).revision
        manager.openReview(plan.id)
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id))
        return assertIs<PlanApplyResult.Applied>(manager.apply(plan.id))
    }

    @Test
    fun `lifecycle events are recorded with reasons and actors`() {
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        val revision = assertIs<PlanRevisionResult.Created>(
            manager.addRevision(plan.id, planner.id, definition(), "初版"),
        ).revision
        assertEquals(Decision.Allowed, manager.openReview(plan.id, actorActivityId = "act-operator"))
        assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id, actorActivityId = "act-operator"))
        val applied = assertIs<PlanApplyResult.Applied>(manager.apply(plan.id, actorActivityId = "act-operator"))

        val events = manager.auditEventsOf(plan.id)
        assertEquals(
            listOf(
                PlanAuditAction.PLAN_CREATED,
                PlanAuditAction.REVISION_PROPOSED,
                PlanAuditAction.REVIEW_OPENED,
                PlanAuditAction.PLAN_FINALIZED,
                PlanAuditAction.PROJECT_CREATED,
            ),
            events.map { it.action },
        )
        // 作成: 説明と作成した Activity。
        assertEquals("OIDC 基盤", events[0].reason)
        assertEquals("CREATE", events[0].detail)
        assertEquals("act-creator", events[0].actorActivityId)
        // 提案: rationale と提案したプランナーの Activity。
        assertEquals("初版", events[1].reason)
        assertEquals("revision 1", events[1].detail)
        assertEquals("act-backend", events[1].actorActivityId)
        // 評価・確定・適用: 理由は確定 Revision の rationale、操作主体は渡した値。
        for (event in events.drop(2)) {
            assertEquals("初版", event.reason)
            assertEquals("act-operator", event.actorActivityId)
        }
        assertEquals("project revision 1", events[4].detail)
        assertEquals(applied.project.id, events[4].projectId)

        // 再適用は冪等で、監査イベントを増やさない。
        assertIs<PlanApplyResult.Applied>(manager.apply(plan.id))
        assertEquals(events.size, manager.auditEventsOf(plan.id).size)

        // Project の監査ログには生成だけが入る。
        val projectEvents = manager.projectAuditEvents(applied.project.id)
        assertEquals(listOf(PlanAuditAction.PROJECT_CREATED), projectEvents.map { it.action })
        assertEquals(plan.id, projectEvents.single().planId)
    }

    @Test
    fun `a replan records project revised and a stale apply failure`() {
        val created = appliedPlan()
        val baseRevisionId = created.revision.id

        fun replan(name: String): Plan {
            val result = manager.createPlan(
                creator, PlanType.REPLAN, name, "",
                targetProjectId = created.project.id,
                baseProjectRevisionId = baseRevisionId,
            )
            val plan = assertIs<PlanCreationResult.Created>(result).plan
            val planner = inviteAndJoin(plan.id, security)
            val revision = assertIs<PlanRevisionResult.Created>(
                manager.addRevision(plan.id, planner.id, definition(name), "改変 $name"),
            ).revision
            manager.openReview(plan.id)
            assertEquals(Decision.Allowed, manager.finalize(plan.id, revision.id))
            return plan
        }

        val winner = replan("winner")
        val loser = replan("loser")

        // winner が先に適用して Revision 2 になる。
        val revised = assertIs<PlanApplyResult.Applied>(manager.apply(winner.id))
        assertEquals(2L, revised.revision.revision)
        val revisedEvent = manager.auditEventsOf(winner.id).last()
        assertEquals(PlanAuditAction.PROJECT_REVISED, revisedEvent.action)
        assertEquals("改変 winner", revisedEvent.reason)
        assertEquals("project revision 2", revisedEvent.detail)
        assertEquals(created.project.id, revisedEvent.projectId)

        // loser は基準が古いので適用できない (REVISION_MISMATCH)。失敗も理由と共に残る。
        assertEquals(PlanApplyResult.Refused(Refusal.REVISION_MISMATCH), manager.apply(loser.id))
        val failed = manager.auditEventsOf(loser.id).last()
        assertEquals(PlanAuditAction.APPLY_FAILED, failed.action)
        assertEquals("改変 loser", failed.reason)
        assertEquals("REVISION_MISMATCH", failed.detail)
        assertEquals(created.project.id, failed.projectId)

        // Project の監査ログ: 生成・改変・失敗の順。
        assertEquals(
            listOf(PlanAuditAction.PROJECT_CREATED, PlanAuditAction.PROJECT_REVISED, PlanAuditAction.APPLY_FAILED),
            manager.projectAuditEvents(created.project.id).map { it.action },
        )
    }

    @Test
    fun `status changes record the reason and the actor or null`() {
        val applied = appliedPlan()
        // Plan の状態変更 (PLANNING → SUSPENDED)。理由は任意、操作主体が null なら null のまま
        // (特権・LEGACY は User Activity を偽装しない)。
        val plan = createPlan("状態変更")
        inviteAndJoin(plan.id, security)
        assertEquals(Decision.Allowed, manager.changeStatus(plan.id, PlanStatus.SUSPENDED, reason = "予算確認中"))
        val suspended = manager.auditEventsOf(plan.id).last()
        assertEquals(PlanAuditAction.PLAN_STATUS_CHANGED, suspended.action)
        assertEquals("予算確認中", suspended.reason)
        assertEquals("PLANNING→SUSPENDED", suspended.detail)
        assertNull(suspended.actorActivityId)

        // Project の状態変更は Plan を持たない。
        assertEquals(
            Decision.Allowed,
            manager.changeProjectStatus(applied.project.id, ProjectStatus.ACTIVE, reason = "開始", actorActivityId = "act-operator"),
        )
        val started = manager.projectAuditEvents(applied.project.id).last()
        assertEquals(PlanAuditAction.PROJECT_STATUS_CHANGED, started.action)
        assertNull(started.planId)
        assertEquals(applied.project.id, started.projectId)
        assertEquals("CREATED→ACTIVE", started.detail)
        assertEquals("開始", started.reason)
        assertEquals("act-operator", started.actorActivityId)

        // 遷移表に無い変更は拒否し、監査イベントを増やさない。
        val before = manager.projectAuditEvents(applied.project.id).size
        assertEquals(
            Decision.Refused(Refusal.WRONG_STATUS),
            manager.changeProjectStatus(applied.project.id, ProjectStatus.ARCHIVED),
        )
        assertEquals(before, manager.projectAuditEvents(applied.project.id).size)

        // 長すぎる理由は上限で丸める (監査を落とさない)。
        assertEquals(Decision.Allowed, manager.changeStatus(plan.id, PlanStatus.CANCELLED, reason = "x".repeat(5000)))
        assertEquals(MAX_AUDIT_REASON_LENGTH, manager.auditEventsOf(plan.id).last().reason.length)
        assertTrue(manager.auditEventsOf(plan.id).last().detail == "SUSPENDED→CANCELLED")
    }
}
