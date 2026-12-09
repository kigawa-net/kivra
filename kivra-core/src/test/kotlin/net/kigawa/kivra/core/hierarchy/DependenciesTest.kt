package net.kigawa.kivra.core.hierarchy

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DependenciesTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))

    private fun activity(id: String) = Activity(
        id = ActivityId(id),
        parentId = null,
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(setOf(read))),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )

    private fun order(id: String, activityId: String = "a") = Order(
        id = OrderId(id),
        activityId = ActivityId(activityId),
        parentId = null,
        title = id,
        description = "",
        acceptanceCriteria = emptyList(),
        domainBindPerms = setOf(DomainBindPerm(setOf(read))),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = OrderStatus.OPEN,
    )

    private fun task(id: String, orderId: String = "o") = Task(
        id = TaskId(id),
        orderId = OrderId(orderId),
        parentId = null,
        title = id,
        description = "",
        execPerms = setOf(read),
        revision = 0,
        status = TaskStatus.PENDING,
    )

    private fun stores(): DependencyService {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        activities.put(activity("a"))
        val orderMgr = OrderManager(activities, orders)
        assertEquals(allowed(), orderMgr.createTopLevel(activity("a"), order("o1")))
        assertEquals(allowed(), orderMgr.createTopLevel(activity("a"), order("o2")))
        assertEquals(allowed(), orderMgr.createTopLevel(activity("a"), order("o3")))
        val taskMgr = TaskManager(orders, tasks)
        val o1 = orders.get(OrderId("o1"))!!
        assertEquals(allowed(), taskMgr.create(o1, task("t1", "o1")))
        assertEquals(allowed(), taskMgr.create(o1, task("t2", "o1")))
        return DependencyService(orders, tasks, InMemoryOrderDependencyStore(), InMemoryTaskDependencyStore())
    }

    @Test
    fun `dependencies need existing endpoints and reject self loops`() {
        val service = stores()
        assertEquals(refused(Refusal.NOT_FOUND), service.addOrderDependency(OrderId("o1"), OrderId("missing")))
        assertEquals(refused(Refusal.NOT_FOUND), service.addTaskDependency(TaskId("t1"), TaskId("missing")))
        assertEquals(refused(Refusal.CYCLIC_DEPENDENCY), service.addOrderDependency(OrderId("o1"), OrderId("o1")))
        assertEquals(refused(Refusal.CYCLIC_DEPENDENCY), service.addTaskDependency(TaskId("t1"), TaskId("t1")))
    }

    @Test
    fun `cycles are refused and duplicates conflict`() {
        val service = stores()
        assertEquals(allowed(), service.addOrderDependency(OrderId("o1"), OrderId("o2")))
        assertEquals(allowed(), service.addOrderDependency(OrderId("o2"), OrderId("o3")))
        assertEquals(refused(Refusal.CYCLIC_DEPENDENCY), service.addOrderDependency(OrderId("o3"), OrderId("o1")))
        assertEquals(refused(Refusal.ALREADY_EXISTS), service.addOrderDependency(OrderId("o1"), OrderId("o2")))
        assertEquals(listOf(OrderId("o2")), service.orderDependenciesOf(OrderId("o1")))
        assertEquals(listOf(OrderId("o1")), service.orderDependentsOf(OrderId("o2")))
        assertTrue(service.removeOrderDependency(OrderId("o1"), OrderId("o2")))
        assertEquals(allowed(), service.addOrderDependency(OrderId("o3"), OrderId("o1")), "the cycle is gone after removal")
    }

    @Test
    fun `task dependencies are independent of order dependencies`() {
        val service = stores()
        assertEquals(allowed(), service.addTaskDependency(TaskId("t1"), TaskId("t2")))
        assertEquals(refused(Refusal.CYCLIC_DEPENDENCY), service.addTaskDependency(TaskId("t2"), TaskId("t1")))
        assertEquals(listOf(TaskId("t2")), service.taskDependenciesOf(TaskId("t1")))
        assertTrue(service.orderDependenciesOf(OrderId("o1")).isEmpty())
    }

    @Test
    fun `delivery is queued on send and idempotent on re-acknowledge`() {
        val activities = InMemoryActivityStore()
        activities.put(activity("a"))
        activities.put(activity("b"))
        val service = MessageService(InMemoryMessageStore(), InMemoryMessageDeliveryStore())
        val message = Message(
            id = MessageId("m1"),
            sender = EntityRef.Activity(ActivityId("a")),
            recipient = EntityRef.Activity(ActivityId("b")),
            type = MessageType.NOTIFY,
            content = "hi",
            conversationId = ConversationId("c"),
            replyToId = null,
            createdAt = Instant.parse("2026-12-08T00:00:00Z"),
        )
        assertEquals(refused(Refusal.NOT_FOUND), service.acknowledge(MessageId("m1")), "nothing recorded yet")
        assertEquals(allowed(), service.send(message, MessageRelation()))
        assertEquals(DeliveryStatus.QUEUED, service.deliveryOf(MessageId("m1"))?.status)
        assertEquals(allowed(), service.acknowledge(MessageId("m1")))
        assertEquals(allowed(), service.acknowledge(MessageId("m1")), "re-acknowledge is idempotent")
        assertEquals(DeliveryStatus.DELIVERED, service.deliveryOf(MessageId("m1"))?.status)
    }

    @Test
    fun `decide and apply leave a revision history`() {
        val activities = InMemoryActivityStore()
        activities.put(activity("root"))
        activities.put(activity("child"))
        val mods = ModificationManager(InMemoryModificationStore(), InMemoryModificationRevisionStore())
        val req = mods.request(
            target = EntityRef.Activity(ActivityId("child")),
            requester = EntityRef.Activity(ActivityId("child")),
            approver = EntityRef.Activity(ActivityId("root")),
            expectedRevision = 0,
            modification = Modification(ModificationKind.UPDATE, "description", "x"),
            reason = "fix",
        )
        assertTrue(mods.historyOf(req.id).isEmpty())
        assertEquals(allowed(), mods.decide(req.id, EntityRef.Activity(ActivityId("root")), approved = true))
        assertEquals(allowed(), mods.markApplied(req.id, 0))
        val history = mods.historyOf(req.id)
        assertEquals(2, history.size)
        assertEquals(ModificationStatus.REQUESTED to ModificationStatus.APPROVED, history[0].fromStatus to history[0].toStatus)
        assertEquals(ModificationStatus.APPROVED to ModificationStatus.APPLIED, history[1].fromStatus to history[1].toStatus)
        assertEquals(listOf(0L, 1L), history.map { it.seq })
    }
}
