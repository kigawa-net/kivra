package net.kigawa.kivra.db

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.AllocationId
import net.kigawa.kivra.core.hierarchy.Budget
import net.kigawa.kivra.core.hierarchy.BudgetAllocation
import net.kigawa.kivra.core.hierarchy.BudgetId
import net.kigawa.kivra.core.hierarchy.BudgetPeriod
import net.kigawa.kivra.core.hierarchy.BudgetPolicy
import net.kigawa.kivra.core.hierarchy.BudgetRequest
import net.kigawa.kivra.core.hierarchy.BudgetRequestId
import net.kigawa.kivra.core.hierarchy.BudgetRequestStatus
import net.kigawa.kivra.core.hierarchy.BudgetReservation
import net.kigawa.kivra.core.hierarchy.BudgetRevision
import net.kigawa.kivra.core.hierarchy.CostEntry
import net.kigawa.kivra.core.hierarchy.CostEntryId
import net.kigawa.kivra.core.hierarchy.CostType
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Money
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.ReservationId
import net.kigawa.kivra.core.hierarchy.newAllocationId
import net.kigawa.kivra.core.hierarchy.newBudgetId
import net.kigawa.kivra.core.hierarchy.newBudgetRequestId
import net.kigawa.kivra.core.hierarchy.newCostEntryId
import net.kigawa.kivra.core.hierarchy.newReservationId

/** P3 S2: 予算7テーブルの往復と Activity.budgetIds の永続化。 */
class HierarchyBudgetDbTest {
    private fun activity(id: String, budgetIds: Set<BudgetId> = emptySet()) = Activity(
        id = ActivityId(id),
        parentId = null,
        type = ActivityType.AI,
        name = id,
        description = "desc",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = emptySet(),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = ActivityStatus.ACTIVE,
        projectId = null,
        budgetIds = budgetIds,
    )

    private fun budget(id: BudgetId, activity: String) = Budget(
        id = id,
        activityId = ActivityId(activity),
        limit = Money(4000),
        period = BudgetPeriod.MONTHLY,
        policy = setOf(BudgetPolicy.HARD_LIMIT, BudgetPolicy.NOTIFY),
        revision = 0,
    )

    @Test
    fun `budget round trip with activity reference`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        val budgets = DbHierarchyBudgetStore(db.database, db.clock)
        val id = newBudgetId()
        budgets.put(budget(id, "a"))
        activities.put(activity("a", setOf(id)))
        assertEquals(setOf(id), activities.get(ActivityId("a"))?.budgetIds)
        assertEquals(budget(id, "a"), budgets.get(id))
        assertEquals(listOf(budget(id, "a")), budgets.byActivity(ActivityId("a")))
        assertTrue(budgets.remove(id))
        assertNull(budgets.get(id))
    }

    @Test
    fun `allocations list by parent and child`() = TestDb().use { db ->
        val store = DbHierarchyBudgetAllocationStore(db.database, db.clock)
        val allocation = BudgetAllocation(newAllocationId(), ActivityId("p"), ActivityId("c"), Money(2000), BudgetPeriod.MONTHLY)
        store.put(allocation)
        assertEquals(listOf(allocation), store.byParent(ActivityId("p")))
        assertEquals(listOf(allocation), store.byChild(ActivityId("c")))
        assertTrue(store.remove(allocation.id))
        assertEquals(emptyList(), store.byParent(ActivityId("p")))
    }

    @Test
    fun `reservations attach executors with expiry`() = TestDb().use { db ->
        val store = DbHierarchyBudgetReservationStore(db.database, db.clock)
        val reservation = BudgetReservation(
            newReservationId(), ActivityId("a"), EntityRef.Order(OrderId("o")),
            Money(120), Instant.parse("2026-12-31T00:00:00Z"),
        )
        store.put(reservation)
        assertEquals(reservation, store.get(reservation.id))
        assertEquals(listOf(reservation), store.byActivity(ActivityId("a")))
        assertTrue(store.remove(reservation.id))
        assertNull(store.get(reservation.id))
    }

    @Test
    fun `cost entries append and list`() = TestDb().use { db ->
        val store = DbHierarchyCostEntryStore(db.database, db.clock)
        val entry = CostEntry(
            newCostEntryId(), ActivityId("a"), EntityRef.Task(net.kigawa.kivra.core.hierarchy.TaskId("t")),
            CostType.LLM, Money(1690), Instant.parse("2026-12-10T00:00:00Z"),
        )
        store.put(entry)
        assertEquals(listOf(entry), store.byActivity(ActivityId("a")))
    }

    @Test
    fun `requests update status and revisions append`() = TestDb().use { db ->
        val requests = DbHierarchyBudgetRequestStore(db.database, db.clock)
        val revisions = DbHierarchyBudgetRevisionStore(db.database, db.clock)
        val id = newBudgetRequestId()
        val budgetId = newBudgetId()
        requests.put(BudgetRequest(id, ActivityId("a"), budgetId, Money(500), "need more", BudgetRequestStatus.REQUESTED))
        requests.put(BudgetRequest(id, ActivityId("a"), budgetId, Money(500), "need more", BudgetRequestStatus.APPROVED))
        assertEquals(BudgetRequestStatus.APPROVED, requests.get(id)?.status)
        assertEquals(listOf(BudgetRequestStatus.APPROVED), requests.byActivity(ActivityId("a")).map { it.status })
        val historyId = newBudgetId()
        val first = revisions.append(historyId, "limit 4000 -> 6000", Instant.parse("2026-12-10T00:00:00Z"))
        val second = revisions.append(historyId, "policy +NOTIFY", Instant.parse("2026-12-10T01:00:00Z"))
        assertEquals(0L, first.seq)
        assertEquals(1L, second.seq)
        assertEquals(listOf(first, second), revisions.of(historyId))
    }
}
