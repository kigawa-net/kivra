package net.kigawa.kivra.core.plan

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.Budget
import net.kigawa.kivra.core.hierarchy.BudgetId
import net.kigawa.kivra.core.hierarchy.BudgetManager
import net.kigawa.kivra.core.hierarchy.BudgetPeriod
import net.kigawa.kivra.core.hierarchy.BudgetPolicy
import net.kigawa.kivra.core.hierarchy.CostType
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.InMemoryActivityStore
import net.kigawa.kivra.core.hierarchy.InMemoryBudgetAllocationStore
import net.kigawa.kivra.core.hierarchy.InMemoryBudgetRequestStore
import net.kigawa.kivra.core.hierarchy.InMemoryBudgetReservationStore
import net.kigawa.kivra.core.hierarchy.InMemoryBudgetRevisionStore
import net.kigawa.kivra.core.hierarchy.InMemoryBudgetStore
import net.kigawa.kivra.core.hierarchy.InMemoryCostEntryStore
import net.kigawa.kivra.core.hierarchy.Money
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm

class PlanCostTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC)
    private val plans = InMemoryPlanStore()
    private val planners = InMemoryPlannerStore()
    private val invitations = InMemoryPlanInvitationStore()
    private val revisions = InMemoryPlanRevisionStore()
    private val projects = InMemoryProjectStore()
    private val costs = InMemoryPlanCostStore()
    private val activities = InMemoryActivityStore()
    private val hierarchyBudgets = InMemoryBudgetStore()
    private val hierarchyCosts = InMemoryCostEntryStore()
    private val budgetManager = BudgetManager(
        activities,
        hierarchyBudgets,
        InMemoryBudgetAllocationStore(),
        InMemoryBudgetReservationStore(),
        hierarchyCosts,
        InMemoryBudgetRequestStore(),
        InMemoryBudgetRevisionStore(),
    )
    private var seq = 0
    private val manager = PlanManager(
        plans, planners, invitations, revisions, projects, clock,
        newPlanId = { "plan-${++seq}" },
        newPlannerId = { "planner-${++seq}" },
        newInvitationId = { "inv-${++seq}" },
        newRevisionId = { "rev-${++seq}" },
        newProjectRevisionId = { "prev-${++seq}" },
        newProjectId = { newUlid(clock.instant()) },
        activities = activities,
        costs = costs,
        budgets = budgetManager,
        newCostId = { "cost-%03d".format(++seq) },
    )

    private val creator = ActivityId("act-creator")
    private val backend = ActivityId("act-backend")
    private val security = ActivityId("act-security")

    private fun activity(id: ActivityId) = Activity(
        id = id,
        parentId = null,
        type = ActivityType.AI,
        name = id.value,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(emptySet())),
        scopedBindPerms = setOf(ScopedBindPerm(emptySet())),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )

    private fun createPlan(name: String = "SSO Platform"): Plan =
        assertIs<PlanCreationResult.Created>(manager.createPlan(creator, PlanType.CREATE, name, "")).plan

    private fun inviteAndJoin(planId: PlanId, actor: ActivityId): Planner {
        val invitation = assertIs<PlanInvitationResult.Created>(
            manager.invite(planId, actor, EntityRef.Activity(creator)),
        ).invitation
        assertEquals(Decision.Allowed, manager.acceptInvitation(invitation.id))
        return manager.plannersOf(planId).first { it.activityId == actor }
    }

    @Test
    fun `costs are recorded per planner and summed by currency`() {
        activities.put(activity(creator))
        activities.put(activity(backend))
        activities.put(activity(security))
        val plan = createPlan()
        val pl1 = inviteAndJoin(plan.id, backend)
        val pl2 = inviteAndJoin(plan.id, security)

        val first = assertIs<PlanCostResult.Created>(
            manager.recordPlannerCost(plan.id, pl1.id, Money(600, "JPY"), note = "設計の LLM 呼び出し"),
        ).cost
        val second = assertIs<PlanCostResult.Created>(
            manager.recordPlannerCost(plan.id, pl1.id, Money(400, "JPY")),
        ).cost
        assertIs<PlanCostResult.Created>(
            manager.recordPlannerCost(plan.id, pl2.id, Money(100, "USD"), CostType.EXTERNAL_API, "調査 API"),
        )

        assertEquals(listOf(first.id, second.id), manager.costsOf(plan.id).take(2).map { it.id })
        assertEquals("設計の LLM 呼び出し", first.note)
        assertEquals(backend, first.activityId)
        assertEquals(pl1.id, first.plannerId)

        // Planner ごとの合計 (記録のある Planner だけ、参加順)。
        assertEquals(
            mapOf(
                pl1.id to listOf(net.kigawa.kivra.core.hierarchy.CostTotal("JPY", 1000, 2)),
                pl2.id to listOf(net.kigawa.kivra.core.hierarchy.CostTotal("USD", 100, 1)),
            ),
            manager.costTotalsByPlanner(plan.id),
        )
        // 全体の合計は通貨別・通貨コードの昇順。
        assertEquals(
            listOf(
                net.kigawa.kivra.core.hierarchy.CostTotal("JPY", 1000, 2),
                net.kigawa.kivra.core.hierarchy.CostTotal("USD", 100, 1),
            ),
            manager.costTotals(plan.id),
        )

        // 費用は対応 Activity の予算から消費される (hierarchy の CostEntry、executor は同じ Activity)。
        val consumed = hierarchyCosts.byActivity(backend)
        assertEquals(2, consumed.size)
        assertTrue(consumed.all { it.executor == EntityRef.Activity(backend) && it.costType == CostType.LLM })
        assertEquals(1000, consumed.sumOf { it.amount.amountMinor })
        assertEquals(1, hierarchyCosts.byActivity(security).size)
        assertEquals(CostType.EXTERNAL_API, hierarchyCosts.byActivity(security).single().costType)
    }

    @Test
    fun `recording cost is refused for bad input and wrong planner`() {
        activities.put(activity(creator))
        activities.put(activity(backend))
        activities.put(activity(security))
        val plan = createPlan()
        val other = createPlan("other")
        inviteAndJoin(plan.id, backend)
        val backendPlanner = manager.plannersOf(plan.id).single()
        val otherPlanner = inviteAndJoin(other.id, security)

        assertEquals(PlanCostResult.Refused(Refusal.NOT_FOUND), manager.recordPlannerCost(PlanId("no-such"), backendPlanner.id, Money(10)))
        assertEquals(PlanCostResult.Refused(Refusal.NOT_PLANNER), manager.recordPlannerCost(plan.id, PlannerId("no-such"), Money(10)))
        // 別の Plan の Planner は対象にできない。
        assertEquals(PlanCostResult.Refused(Refusal.NOT_PLANNER), manager.recordPlannerCost(plan.id, otherPlanner.id, Money(10)))
        // 金額は正の整数のみ (0 は拒否)。
        assertEquals(
            PlanCostResult.Refused(Refusal.INVALID_MODIFICATION),
            manager.recordPlannerCost(plan.id, backendPlanner.id, Money(0)),
        )
        // 備考は上限まで。
        assertEquals(
            PlanCostResult.Refused(Refusal.INVALID_MODIFICATION),
            manager.recordPlannerCost(plan.id, backendPlanner.id, Money(10), note = "x".repeat(MAX_PLANNER_COST_NOTE_LENGTH + 1)),
        )
        assertTrue(manager.costsOf(plan.id).isEmpty())
        assertTrue(hierarchyCosts.byActivity(backend).isEmpty())
    }

    @Test
    fun `cost is consumed from the activity budget and refused when insufficient`() {
        activities.put(activity(creator))
        activities.put(activity(backend))
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        // activity に 1000 JPY の予算 (既存の CostEntry なし)。
        budgetManager.createBudget(backend, Money(1000, "JPY"), BudgetPeriod.MONTHLY, setOf(BudgetPolicy.HARD_LIMIT))

        // 600 は通る。
        assertIs<PlanCostResult.Created>(manager.recordPlannerCost(plan.id, planner.id, Money(600, "JPY")))
        // 残り 400 に対して 500 は予算不足で拒否し、費用も予算の消費も増えない。
        assertEquals(
            PlanCostResult.Refused(Refusal.INSUFFICIENT_BUDGET),
            manager.recordPlannerCost(plan.id, planner.id, Money(500, "JPY")),
        )
        assertEquals(1, manager.costsOf(plan.id).size)
        assertEquals(600, hierarchyCosts.byActivity(backend).single().amount.amountMinor)

        // 別通貨は JPY の予算に縛られない (同じ通貨の Budget だけを見る)。
        assertIs<PlanCostResult.Created>(manager.recordPlannerCost(plan.id, planner.id, Money(500, "USD")))
        // 残り 400 ちょうどは通る。
        assertIs<PlanCostResult.Created>(manager.recordPlannerCost(plan.id, planner.id, Money(400, "JPY")))
    }

    @Test
    fun `a left planner can still have its cost recorded and budgets are optional`() {
        activities.put(activity(creator))
        activities.put(activity(backend))
        val plan = createPlan()
        val planner = inviteAndJoin(plan.id, backend)
        assertEquals(Decision.Allowed, manager.leave(planner.id))
        // 離脱後も実際に使った費用は記録できる。予算が無い Activity は制限なしで記録できる。
        assertIs<PlanCostResult.Created>(manager.recordPlannerCost(plan.id, planner.id, Money(1200, "JPY")))
        assertEquals(1, manager.costsOf(plan.id).size)
    }
}
