package net.kigawa.kivra.core.hierarchy

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BudgetManagerTest {
    private fun activity(id: String, parent: String? = null) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "desc",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = emptySet(),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = ActivityStatus.ACTIVE,
        projectId = null,
    )

    private fun budget(activity: String, limit: Long, period: BudgetPeriod = BudgetPeriod.MONTHLY) = Budget(
        id = BudgetId("b-$activity-${period.name}"),
        activityId = ActivityId(activity),
        limit = Money(limit),
        period = period,
        policy = setOf(BudgetPolicy.HARD_LIMIT),
        revision = 0,
    )

    private inner class Harness {
        val activities = InMemoryActivityStore()
        val budgets = InMemoryBudgetStore()
        val allocations = InMemoryBudgetAllocationStore()
        val reservations = InMemoryBudgetReservationStore()
        val costs = InMemoryCostEntryStore()
        val requests = InMemoryBudgetRequestStore()
        val revisions = InMemoryBudgetRevisionStore()
        val mgr = BudgetManager(activities, budgets, allocations, reservations, costs, requests, revisions)

        init {
            activities.put(activity("root"))
            activities.put(activity("child", parent = "root"))
            budgets.put(budget("root", 6000))
        }
    }

    @Test
    fun `allocate within the parent limit and reclaim`() {
        val h = Harness()
        assertEquals(allowed(), h.mgr.allocate(ActivityId("root"), ActivityId("child"), Money(2000), BudgetPeriod.MONTHLY))
        assertEquals(
            refused(Refusal.INSUFFICIENT_BUDGET),
            h.mgr.allocate(ActivityId("root"), ActivityId("child"), Money(4001), BudgetPeriod.MONTHLY),
        )
        assertEquals(allowed(), h.mgr.reclaim(ActivityId("root"), ActivityId("child"), BudgetPeriod.MONTHLY))
        assertEquals(allowed(), h.mgr.allocate(ActivityId("root"), ActivityId("child"), Money(6000), BudgetPeriod.MONTHLY))
    }

    @Test
    fun `allocate refuses non children and missing budgets`() {
        val h = Harness()
        h.activities.put(activity("other"))
        assertEquals(
            refused(Refusal.NOT_PARENT_CHILD),
            h.mgr.allocate(ActivityId("root"), ActivityId("other"), Money(100), BudgetPeriod.MONTHLY),
        )
        assertEquals(
            refused(Refusal.NOT_FOUND),
            h.mgr.allocate(ActivityId("root"), ActivityId("child"), Money(100), BudgetPeriod.DAILY),
        )
    }

    @Test
    fun `reserve respects allocations and settles to costs`() {
        val h = Harness()
        assertEquals(allowed(), h.mgr.allocate(ActivityId("root"), ActivityId("child"), Money(3200), BudgetPeriod.MONTHLY))
        // root: 6000 - 3200 = 2800 が上限。3000 の予約は拒否、2000 は可。
        val exec = EntityRef.Order(OrderId("o"))
        val future = Instant.parse("2027-01-01T00:00:00Z")
        assertEquals(refused(Refusal.INSUFFICIENT_BUDGET), h.mgr.reserve(ActivityId("root"), exec, Money(3000), future))
        assertEquals(allowed(), h.mgr.reserve(ActivityId("root"), exec, Money(2000), future))
        val reservation = h.reservations.byActivity(ActivityId("root")).single()
        // 精算: 予約が消え、実費が残る。
        assertEquals(allowed(), h.mgr.settle(reservation.id, Money(1900)))
        assertTrue(h.reservations.byActivity(ActivityId("root")).isEmpty())
        assertEquals(Money(1900), h.costs.byActivity(ActivityId("root")).single().amount)
        // 消費後は残額が減る: 6000 - 3200 - 1900 = 900。1000 の予約は拒否。
        assertEquals(refused(Refusal.INSUFFICIENT_BUDGET), h.mgr.reserve(ActivityId("root"), exec, Money(1000), future))
    }

    @Test
    fun `order and task consumption is aggregated per executor without a limit`() {
        val h = Harness()
        val order = EntityRef.Order(OrderId("o"))
        val task = EntityRef.Task(TaskId("t"))
        val future = Instant.parse("2027-01-01T00:00:00Z")

        fun spend(executor: EntityRef, estimate: Long, actual: Long) {
            assertEquals(allowed(), h.mgr.reserve(ActivityId("root"), executor, Money(estimate), future))
            val reservation = h.reservations.byActivity(ActivityId("root")).last()
            assertEquals(allowed(), h.mgr.settle(reservation.id, Money(actual)))
        }
        spend(order, 1000, 900)
        spend(order, 500, 700)
        spend(task, 300, 250)

        // 2026-12-19 確定: 上限は Activity のみ。Order / Task は消費額の集計だけを持つ。
        assertEquals(listOf(CostTotal("JPY", 1600, 2)), h.mgr.costTotalsOfExecutor(order))
        assertEquals(listOf(CostTotal("JPY", 250, 1)), h.mgr.costTotalsOfExecutor(task))
        assertEquals(2, h.mgr.costsOfExecutor(order).size)
        assertTrue(h.mgr.costTotalsOfExecutor(EntityRef.Order(OrderId("other"))).isEmpty())
        // Activity 側の消費は従来どおり (上限は Activity のみ)。
        assertEquals(Money(1850), h.mgr.summarizeAll().single().let { Money(it.consumedMinor, it.currency) })
    }

    @Test
    fun `cost totals are grouped by currency`() {
        val at = Instant.parse("2026-12-19T00:00:00Z")
        val order = EntityRef.Order(OrderId("o"))
        val entries = listOf(
            CostEntry(CostEntryId("c1"), ActivityId("root"), order, CostType.LLM, Money(100, "USD"), at),
            CostEntry(CostEntryId("c2"), ActivityId("root"), order, CostType.LLM, Money(300, "JPY"), at),
            CostEntry(CostEntryId("c3"), ActivityId("root"), order, CostType.TOOL, Money(50, "JPY"), at),
            CostEntry(CostEntryId("c4"), ActivityId("root"), EntityRef.Task(TaskId("t")), CostType.LLM, Money(700, "JPY"), at),
        )
        assertEquals(
            listOf(CostTotal("JPY", 350, 2), CostTotal("USD", 100, 1)),
            sumCostsByCurrency(entries.filter { it.executor == order }),
        )
        assertTrue(sumCostsByCurrency(emptyList()).isEmpty())
    }

    @Test
    fun `expired reservations are released`() {
        val h = Harness()
        val exec = EntityRef.Task(TaskId("t"))
        assertEquals(
            allowed(),
            h.mgr.reserve(ActivityId("root"), exec, Money(6000), Instant.parse("2020-01-01T00:00:00Z")),
        )
        assertEquals(1, h.mgr.releaseExpired(Instant.parse("2026-01-01T00:00:00Z")))
        assertTrue(h.reservations.byActivity(ActivityId("root")).isEmpty())
        // 予約が消えたので全額使える。
        assertEquals(
            allowed(),
            h.mgr.reserve(ActivityId("root"), exec, Money(6000), Instant.parse("2027-01-01T00:00:00Z")),
        )
    }

    @Test
    fun `increase needs the parent and bumps the limit`() {
        val h = Harness()
        val budget = h.budgets.byActivity(ActivityId("root")).single()
        assertEquals(allowed(), h.mgr.requestIncrease(ActivityId("root"), budget.id, Money(2000), "need more"))
        val request = h.requests.byActivity(ActivityId("root")).single()
        // 子は承認者になれない。
        assertEquals(
            refused(Refusal.NOT_APPROVER),
            h.mgr.decideIncrease(request.id, ActivityId("child"), true),
        )
        // 親も子もいない root は自己承認する。
        h.activities.put(activity("lonely"))
        h.budgets.put(budget("lonely", 1000))
        assertEquals(allowed(), h.mgr.requestIncrease(ActivityId("lonely"), BudgetId("b-lonely-MONTHLY"), Money(500), "seed"))
        val lonelyReq = h.requests.byActivity(ActivityId("lonely")).single()
        assertEquals(allowed(), h.mgr.decideIncrease(lonelyReq.id, ActivityId("lonely"), true))
        assertEquals(Money(1500), h.budgets.get(BudgetId("b-lonely-MONTHLY"))?.limit)
    }

    @Test
    fun `reject leaves the limit and records history`() {
        val h = Harness()
        h.activities.put(activity("p"))
        h.activities.put(activity("c", parent = "p"))
        h.budgets.put(budget("c", 1000))
        val budget = h.budgets.byActivity(ActivityId("c")).single()
        assertEquals(allowed(), h.mgr.requestIncrease(ActivityId("c"), budget.id, Money(500), "want"))
        val request = h.requests.byActivity(ActivityId("c")).single()
        assertEquals(allowed(), h.mgr.decideIncrease(request.id, ActivityId("p"), false))
        assertEquals(Money(1000), h.budgets.get(budget.id)?.limit)
        assertEquals(BudgetRequestStatus.REJECTED, h.requests.get(request.id)?.status)
    }
}

class BudgetOverviewTest {
    @Test
    fun `summarize aggregates usage per budget`() {
        val activities = InMemoryActivityStore()
        val budgets = InMemoryBudgetStore()
        val allocations = InMemoryBudgetAllocationStore()
        val reservations = InMemoryBudgetReservationStore()
        val costs = InMemoryCostEntryStore()
        val mgr = BudgetManager(
            activities, budgets, allocations, reservations, costs,
            InMemoryBudgetRequestStore(), InMemoryBudgetRevisionStore(),
        )
        val root = Activity(
            id = ActivityId("root"), parentId = null, type = ActivityType.SYSTEM, name = "root", description = "",
            operation = OperationDefinition(kind = "noop"),
            domainBindPerms = emptySet(), scopedBindPerms = emptySet(),
            revision = 0, status = ActivityStatus.ACTIVE, projectId = null,
        )
        val child = root.copy(id = ActivityId("child"), parentId = ActivityId("root"), type = ActivityType.AI)
        activities.put(root)
        activities.put(child)
        val budget = Budget(BudgetId("b1"), ActivityId("root"), Money(6000), BudgetPeriod.MONTHLY, setOf(BudgetPolicy.HARD_LIMIT), 0)
        budgets.put(budget)
        assertEquals(allowed(), mgr.allocate(ActivityId("root"), ActivityId("child"), Money(3200), BudgetPeriod.MONTHLY))
        assertEquals(allowed(), mgr.reserve(ActivityId("root"), EntityRef.Order(OrderId("o")), Money(120), Instant.parse("2027-01-01T00:00:00Z")))
        costs.put(
            CostEntry(
                newCostEntryId(), ActivityId("root"), EntityRef.Order(OrderId("o")),
                CostType.LLM, Money(480), Instant.parse("2026-12-10T00:00:00Z"),
            ),
        )
        val summaries = mgr.summarizeAll(Instant.parse("2026-12-11T00:00:00Z"))
        assertEquals(1, summaries.size)
        val s = summaries.single()
        assertEquals(6000L, s.limitMinor)
        assertEquals(3200L, s.allocatedMinor)
        assertEquals(120L, s.reservedMinor)
        assertEquals(480L, s.consumedMinor)
        assertEquals(2200L, s.availableMinor)
    }
}
