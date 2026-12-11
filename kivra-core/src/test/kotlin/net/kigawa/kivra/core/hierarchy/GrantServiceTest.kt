package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Standalone 付与 ([GrantService])。作成と切り離した後付けの付与であり、
 * 階層関係・範囲・改変の一貫性を検証する。
 */
class GrantServiceTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))
    private val delete = ExecPerm(ResourceRef("repo"), setOf("delete"))
    private val admin = ExecPerm(ResourceRef("repo"), setOf("admin"))

    private fun activity(id: String, parent: String? = null) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(setOf(read, write, delete))),
        scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write))),
        revision = 0,
        status = ActivityStatus.ACTIVE,
        projectId = null,
    )

    private fun order(id: String, activityId: String, parent: String? = null) = Order(
        id = OrderId(id),
        activityId = ActivityId(activityId),
        parentId = parent?.let { OrderId(it) },
        title = id,
        description = "",
        acceptanceCriteria = emptyList(),
        domainBindPerms = setOf(DomainBindPerm(setOf(read, write, delete))),
        scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write))),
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

    private inner class Fixture {
        val bindings = InMemoryBindingStore()
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val grants = GrantService(activities, orders, tasks, bindings)
        val pm = PermissionManager(bindings)

        init {
            // Direct puts: GrantService is tested in isolation from creation-time validation.
            activities.put(activity("root"))
            activities.put(activity("child", parent = "root"))
            orders.put(order("o1", "root"))
            orders.put(order("o2", "root", parent = "o1"))
            tasks.put(task("t1", "o1"))
            tasks.put(task("t2", "o1", parent = "t1"))
        }
    }

    @Test
    fun `grant to child activity writes back records and bumps revision`() {
        val f = Fixture()
        val before = f.activities.get(ActivityId("child"))!!
        val decision = f.grants.grant(
            EntityRef.Activity(ActivityId("root")),
            EntityRef.Activity(ActivityId("child")),
            BindAssignment.ACTIVITY_TO_CHILD_SCOPED,
            setOf(read),
            expectedRevision = 0,
        )
        assertTrue(decision is GrantDecision.Granted, "in-range grant is allowed, got $decision")
        val after = f.activities.get(ActivityId("child"))!!
        assertEquals(1, after.revision)
        assertTrue(after.scopedExecPerms().contains(read))
        assertTrue(
            f.pm.bindingsFor(EntityRef.Activity(ActivityId("child")))
                .any { it.granter == EntityRef.Activity(ActivityId("root")) },
        )
        assertEquals(before.revision + 1, after.revision)
    }

    @Test
    fun `grant to own order and own task follows the assignment table`() {
        val f = Fixture()
        val orderGrant = f.grants.grant(
            EntityRef.Activity(ActivityId("root")),
            EntityRef.Order(OrderId("o1")),
            BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN,
            setOf(write),
            expectedRevision = 0,
        )
        assertTrue(orderGrant is GrantDecision.Granted, "got $orderGrant")
        assertTrue(f.orders.get(OrderId("o1"))!!.domainExecPerms().contains(write))

        val childOrderGrant = f.grants.grant(
            EntityRef.Order(OrderId("o1")),
            EntityRef.Order(OrderId("o2")),
            BindAssignment.ORDER_TO_CHILD_SCOPED,
            setOf(read),
            expectedRevision = 0,
        )
        assertTrue(childOrderGrant is GrantDecision.Granted, "got $childOrderGrant")

        val taskGrant = f.grants.grant(
            EntityRef.Order(OrderId("o1")),
            EntityRef.Task(TaskId("t1")),
            BindAssignment.ORDER_TO_OWN_TASK_EXEC,
            setOf(read),
            expectedRevision = 0,
        )
        assertTrue(taskGrant is GrantDecision.Granted, "got $taskGrant")
        assertEquals(1, f.tasks.get(TaskId("t1"))!!.revision)
    }

    @Test
    fun `granted perms are stripped by revoke`() {
        val f = Fixture()
        val granted = f.grants.grant(
            EntityRef.Order(OrderId("o1")),
            EntityRef.Task(TaskId("t1")),
            BindAssignment.ORDER_TO_OWN_TASK_EXEC,
            setOf(write),
            expectedRevision = 0,
        )
        assertTrue(granted is GrantDecision.Granted, "got $granted")
        assertEquals(setOf(read, write), f.tasks.get(TaskId("t1"))!!.execPerms)
        val revocations = RevocationService(f.pm, f.activities, f.orders, f.tasks)
        val result = revocations.revoke(EntityRef.Order(OrderId("o1")), EntityRef.Task(TaskId("t1")))
        assertEquals(1, result.revoked.size)
        assertEquals(setOf(read), f.tasks.get(TaskId("t1"))!!.execPerms, "only the granted perms are stripped")
        assertEquals(2, f.tasks.get(TaskId("t1"))!!.revision, "grant and revoke each advance the revision")
        assertTrue(f.pm.bindingsFor(EntityRef.Task(TaskId("t1"))).isEmpty())
    }

    @Test
    fun `out of range unrelated and wrong kind grants are refused without writing`() {
        val f = Fixture()
        val over = f.grants.grant(
            EntityRef.Activity(ActivityId("root")),
            EntityRef.Activity(ActivityId("child")),
            BindAssignment.ACTIVITY_TO_CHILD_DOMAIN,
            setOf(admin),
            expectedRevision = 0,
        )
        assertEquals(GrantDecision.Refused(Refusal.EXCEEDS_HELD_PERMS), over)
        assertEquals(0, f.activities.get(ActivityId("child"))!!.revision, "refused grants write nothing")
        assertTrue(f.pm.bindingsFor(EntityRef.Activity(ActivityId("child"))).isEmpty())

        val unrelated = f.grants.grant(
            EntityRef.Activity(ActivityId("child")),
            EntityRef.Order(OrderId("o1")),
            BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN,
            setOf(read),
            expectedRevision = 0,
        )
        assertTrue(unrelated is GrantDecision.Refused, "a non-owning activity cannot grant, got $unrelated")

        val wrongKind = f.grants.grant(
            EntityRef.Activity(ActivityId("root")),
            EntityRef.Order(OrderId("o1")),
            BindAssignment.ACTIVITY_TO_CHILD_DOMAIN,
            setOf(read),
            expectedRevision = 0,
        )
        assertEquals(GrantDecision.Refused(Refusal.INVALID_MODIFICATION), wrongKind)

        val delegation = f.grants.grant(
            EntityRef.Task(TaskId("t1")),
            EntityRef.Task(TaskId("t2")),
            BindAssignment.TASK_TO_CHILD_EXEC,
            setOf(read),
            expectedRevision = 0,
        )
        assertEquals(GrantDecision.Refused(Refusal.INVALID_MODIFICATION), delegation, "task delegation stays creation-only")

        val bootstrap = f.grants.grant(
            EntityRef.Activity(ActivityId("root")),
            EntityRef.Activity(ActivityId("root")),
            BindAssignment.ROOT_BOOTSTRAP,
            setOf(read),
            expectedRevision = 0,
        )
        assertEquals(GrantDecision.Refused(Refusal.INVALID_MODIFICATION), bootstrap)

        val stale = f.grants.grant(
            EntityRef.Activity(ActivityId("root")),
            EntityRef.Activity(ActivityId("child")),
            BindAssignment.ACTIVITY_TO_CHILD_DOMAIN,
            setOf(read),
            expectedRevision = 9,
        )
        assertEquals(GrantDecision.Refused(Refusal.REVISION_MISMATCH), stale)

        val missing = f.grants.grant(
            EntityRef.Activity(ActivityId("no-such")),
            EntityRef.Activity(ActivityId("child")),
            BindAssignment.ACTIVITY_TO_CHILD_DOMAIN,
            setOf(read),
            expectedRevision = 0,
        )
        assertEquals(GrantDecision.Refused(Refusal.NOT_FOUND), missing)

        val empty = f.grants.grant(
            EntityRef.Activity(ActivityId("root")),
            EntityRef.Activity(ActivityId("child")),
            BindAssignment.ACTIVITY_TO_CHILD_DOMAIN,
            emptySet(),
            expectedRevision = 0,
        )
        assertEquals(GrantDecision.Refused(Refusal.INVALID_MODIFICATION), empty)
    }
}
