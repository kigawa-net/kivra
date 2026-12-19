package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 作成成功時の割り当て記録 (§7.6)。検証は行わない (record-only):
 * Task の Exec 範囲検証は従来通り、Order / Activity の Bind は operator 指定を
 * verbatim 保存する。store 未配線・空集合のときは何も残さない。
 */
class BindingRecordTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))

    private fun activity(id: String, parent: String? = null, binds: Boolean = true) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = if (binds) setOf(DomainBindPerm(setOf(read, write))) else emptySet(),
        scopedBindPerms = if (binds) setOf(ScopedBindPerm(setOf(read))) else emptySet(),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )

    private fun order(id: String, activityId: String, parent: String? = null, binds: Boolean = true) = Order(
        id = OrderId(id),
        activityId = ActivityId(activityId),
        parentId = parent?.let { OrderId(it) },
        title = id,
        description = "",
        acceptanceCriteria = emptyList(),
        domainBindPerms = if (binds) setOf(DomainBindPerm(setOf(read))) else emptySet(),
        scopedBindPerms = if (binds) setOf(ScopedBindPerm(setOf(read))) else emptySet(),
        revision = 0,
        status = OrderStatus.OPEN,
    )

    private fun task(id: String, orderId: String, parent: String? = null, perms: Set<ExecPerm> = setOf(read)) = Task(
        id = TaskId(id),
        orderId = OrderId(orderId),
        parentId = parent?.let { TaskId(it) },
        title = id,
        description = "",
        execPerms = perms,
        revision = 0,
        status = TaskStatus.PENDING,
    )

    @Test
    fun `creates record bindings when a store is wired`() {
        val bindings = InMemoryBindingStore()
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val actMgr = ActivityManager(activities, bindings)
        val orderMgr = OrderManager(activities, orders, bindings)
        val taskMgr = TaskManager(orders, tasks, bindings)

        assertEquals(allowed(), actMgr.create(activity("root")))
        val rootBinds = bindings.byTarget(EntityRef.Activity(ActivityId("root")))
        assertEquals(1, rootBinds.size, "the root bootstrap is recorded as a self-edge for provenance")
        assertEquals(BindAssignment.ROOT_BOOTSTRAP, rootBinds[0].assignment)
        assertEquals(EntityRef.Activity(ActivityId("root")), rootBinds[0].granter)
        assertEquals(setOf(read, write), rootBinds[0].perms)

        assertEquals(allowed(), actMgr.create(activity("child", parent = "root")))
        val childBinds = bindings.byTarget(EntityRef.Activity(ActivityId("child")))
        assertEquals(2, childBinds.size)
        assertTrue(childBinds.all { it.granter == EntityRef.Activity(ActivityId("root")) })
        assertEquals(
            setOf(BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, BindAssignment.ACTIVITY_TO_CHILD_SCOPED),
            childBinds.map { it.assignment }.toSet(),
        )
        assertEquals(
            setOf(read, write),
            childBinds.first { it.assignment == BindAssignment.ACTIVITY_TO_CHILD_DOMAIN }.perms,
        )

        val root = activities.get(ActivityId("root"))!!
        assertEquals(allowed(), orderMgr.createTopLevel(root, order("o1", "root")))
        val orderBinds = bindings.byTarget(EntityRef.Order(OrderId("o1")))
        assertEquals(
            setOf(BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN, BindAssignment.ACTIVITY_TO_OWN_ORDER_SCOPED),
            orderBinds.map { it.assignment }.toSet(),
        )
        assertTrue(orderBinds.all { it.granter == EntityRef.Activity(ActivityId("root")) })

        assertEquals(allowed(), orderMgr.createChild(orders.get(OrderId("o1"))!!, order("o2", "root", parent = "o1")))
        val childOrderBinds = bindings.byTarget(EntityRef.Order(OrderId("o2")))
        assertEquals(
            setOf(BindAssignment.ORDER_TO_CHILD_DOMAIN, BindAssignment.ORDER_TO_CHILD_SCOPED),
            childOrderBinds.map { it.assignment }.toSet(),
        )

        assertEquals(allowed(), taskMgr.create(orders.get(OrderId("o1"))!!, task("t1", "o1")))
        val taskBinds = bindings.byTarget(EntityRef.Task(TaskId("t1")))
        assertEquals(1, taskBinds.size)
        assertEquals(BindAssignment.ORDER_TO_OWN_TASK_EXEC, taskBinds[0].assignment)
        assertEquals(setOf(read), taskBinds[0].perms)
        assertEquals(EntityRef.Order(OrderId("o1")), taskBinds[0].granter)

        // 子 Task の付与も Order が行う (2026-12-19: TASK_TO_CHILD_EXEC 廃止)。
        assertEquals(allowed(), taskMgr.createChild(tasks.get(TaskId("t1"))!!, task("t2", "o1", parent = "t1")))
        val childTaskBinds = bindings.byTarget(EntityRef.Task(TaskId("t2")))
        assertEquals(1, childTaskBinds.size)
        assertEquals(BindAssignment.ORDER_TO_OWN_TASK_EXEC, childTaskBinds[0].assignment)
        assertEquals(setOf(read), childTaskBinds[0].perms)
        assertEquals(EntityRef.Order(OrderId("o1")), childTaskBinds[0].granter)
    }

    @Test
    fun `empty perms leave no record`() {
        val bindings = InMemoryBindingStore()
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val actMgr = ActivityManager(activities, bindings)
        val orderMgr = OrderManager(activities, orders, bindings)
        val taskMgr = TaskManager(orders, tasks, bindings)

        assertEquals(allowed(), actMgr.create(activity("root", binds = false)))
        assertEquals(allowed(), actMgr.create(activity("child", parent = "root", binds = false)))
        assertTrue(bindings.byTarget(EntityRef.Activity(ActivityId("child"))).isEmpty())

        val root = activities.get(ActivityId("root"))!!
        assertEquals(allowed(), orderMgr.createTopLevel(root, order("o1", "root", binds = false)))
        assertTrue(bindings.byTarget(EntityRef.Order(OrderId("o1"))).isEmpty())

        assertEquals(allowed(), taskMgr.create(orders.get(OrderId("o1"))!!, task("t1", "o1", perms = emptySet())))
        assertTrue(bindings.byTarget(EntityRef.Task(TaskId("t1"))).isEmpty())
    }

    @Test
    fun `unwired managers keep working without recording`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        assertEquals(allowed(), ActivityManager(activities).create(activity("root")))
        assertEquals(allowed(), ActivityManager(activities).create(activity("child", parent = "root")))
        val root = activities.get(ActivityId("root"))!!
        assertEquals(allowed(), OrderManager(activities, orders).createTopLevel(root, order("o1", "root")))
        assertEquals(allowed(), TaskManager(orders, tasks).create(orders.get(OrderId("o1"))!!, task("t1", "o1")))
    }
}
