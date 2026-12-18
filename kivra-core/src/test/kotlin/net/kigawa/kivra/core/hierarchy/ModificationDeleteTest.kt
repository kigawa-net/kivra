package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 基本設計仕様 §8: 承認済み DELETE 改変の適用 (自己削除)。
 * CREATE_CHILD は未確定 (payload 形式) のため適用しない。
 */
class ModificationDeleteTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))

    private fun activity(id: String, parent: String? = null, revision: Long = 0) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(setOf(read))),
        scopedBindPerms = emptySet(),
        revision = revision,
        status = ActivityStatus.ACTIVE,
    )

    private fun order(
        id: String,
        activity: String,
        parent: String? = null,
        revision: Long = 0,
        domain: Set<DomainBindPerm> = emptySet(),
    ) = Order(
        id = OrderId(id),
        activityId = ActivityId(activity),
        parentId = parent?.let { OrderId(it) },
        title = id,
        description = "",
        acceptanceCriteria = emptyList(),
        domainBindPerms = domain,
        scopedBindPerms = emptySet(),
        revision = revision,
        status = OrderStatus.OPEN,
    )

    private fun task(
        id: String,
        order: String,
        parent: String? = null,
        revision: Long = 0,
        exec: Set<ExecPerm> = emptySet(),
    ) = Task(
        id = TaskId(id),
        orderId = OrderId(order),
        parentId = parent?.let { TaskId(it) },
        title = id,
        description = "",
        execPerms = exec,
        revision = revision,
        status = TaskStatus.PENDING,
    )

    private class Env {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val mods = ModificationManager(InMemoryModificationStore())
        val bindings = InMemoryBindingStore()
        val runs = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        val deps = DependencyService(orders, tasks, InMemoryOrderDependencyStore(), InMemoryTaskDependencyStore())
        val applier = ModificationApplier(
            activities, orders, mods, tasks,
            bindings = bindings, runManager = runs, dependencies = deps,
        )
        val activityMgr = ActivityManager(activities, bindings)
        val orderMgr = OrderManager(activities, orders, bindings)
        val taskMgr = TaskManager(orders, tasks, bindings)
    }

    private fun Env.deleteRequest(target: EntityRef, approver: EntityRef, expectedRevision: Long = 0) =
        mods.request(
            target = target,
            requester = target,
            approver = approver,
            expectedRevision = expectedRevision,
            modification = Modification(ModificationKind.DELETE, "", ""),
            reason = "remove",
        )

    private fun Env.approve(id: ModificationRequestId, approver: EntityRef) {
        assertEquals(allowed(), mods.decide(id, approver, approved = true))
    }

    @Test
    fun `approved task delete removes the row, purges bindings and marks applied`() {
        val e = Env()
        e.activities.put(activity("root"))
        e.orders.put(order("o", "root", domain = setOf(DomainBindPerm(setOf(read)))))
        assertEquals(allowed(), e.taskMgr.create(e.orders.get(OrderId("o"))!!, task("t", "o", exec = setOf(read))))
        assertTrue(e.bindings.byTarget(EntityRef.Task(TaskId("t"))).isNotEmpty())

        val req = e.deleteRequest(EntityRef.Task(TaskId("t")), EntityRef.Order(OrderId("o")))
        e.approve(req.id, EntityRef.Order(OrderId("o")))

        assertEquals(allowed(), e.applier.apply(req.id))
        assertNull(e.tasks.get(TaskId("t")))
        assertTrue(e.bindings.byTarget(EntityRef.Task(TaskId("t"))).isEmpty(), "the bindings are purged")
        assertEquals(ModificationStatus.APPLIED, e.mods.get(req.id)?.status)
        assertEquals(refused(Refusal.WRONG_STATUS), e.applier.apply(req.id), "no double apply")
    }

    @Test
    fun `root activity delete is refused`() {
        val e = Env()
        e.activities.put(activity("root"))

        val req = e.deleteRequest(EntityRef.Activity(ActivityId("root")), EntityRef.Activity(ActivityId("root")))
        e.approve(req.id, EntityRef.Activity(ActivityId("root")))

        assertEquals(refused(Refusal.INVALID_MODIFICATION), e.applier.apply(req.id))
        assertEquals(ModificationStatus.APPROVED, e.mods.get(req.id)?.status, "refused applies change nothing")
    }

    @Test
    fun `delete with remaining references is refused`() {
        val e = Env()
        e.activities.put(activity("root"))
        e.activities.put(activity("child", parent = "root"))
        e.orders.put(order("o", "root"))
        e.tasks.put(task("t", "o"))

        val childReq = e.deleteRequest(EntityRef.Activity(ActivityId("root")), EntityRef.Activity(ActivityId("root")))
        assertEquals(refused(Refusal.INVALID_MODIFICATION), e.activityMgr.deleteSelf(ActivityId("root"), 0, childReq))

        val activityReq = e.deleteRequest(EntityRef.Activity(ActivityId("child")), EntityRef.Activity(ActivityId("root")))
        e.approve(activityReq.id, EntityRef.Activity(ActivityId("root")))
        assertEquals(allowed(), e.applier.apply(activityReq.id))

        val orderReq = e.deleteRequest(EntityRef.Order(OrderId("o")), EntityRef.Activity(ActivityId("root")))
        e.approve(orderReq.id, EntityRef.Activity(ActivityId("root")))
        assertEquals(refused(Refusal.INVALID_MODIFICATION), e.applier.apply(orderReq.id), "the order still has its task")

        e.runs.start(TaskId("t"))
        val taskReq = e.deleteRequest(EntityRef.Task(TaskId("t")), EntityRef.Order(OrderId("o")))
        e.approve(taskReq.id, EntityRef.Order(OrderId("o")))
        assertEquals(refused(Refusal.INVALID_MODIFICATION), e.applier.apply(taskReq.id), "the task still has its run")
    }

    @Test
    fun `delete with a same-kind child is refused`() {
        val e = Env()
        e.orders.put(order("parent", "root"))
        e.orders.put(order("child", "root", parent = "parent"))
        e.activities.put(activity("root"))
        e.orders.put(order("top", "root"))

        val req = e.deleteRequest(EntityRef.Order(OrderId("parent")), EntityRef.Activity(ActivityId("root")))
        e.approve(req.id, EntityRef.Activity(ActivityId("root")))
        assertEquals(refused(Refusal.NOT_PARENT_CHILD), e.applier.apply(req.id))
    }

    @Test
    fun `unapproved, stale and guard-less deletes are refused`() {
        val e = Env()
        e.orders.put(order("o", "root"))
        e.activities.put(activity("root"))

        val pending = e.deleteRequest(EntityRef.Order(OrderId("o")), EntityRef.Activity(ActivityId("root")))
        assertEquals(refused(Refusal.WRONG_STATUS), e.applier.apply(pending.id))

        val stale = e.deleteRequest(EntityRef.Order(OrderId("o")), EntityRef.Activity(ActivityId("root")), expectedRevision = 9)
        e.approve(stale.id, EntityRef.Activity(ActivityId("root")))
        assertEquals(refused(Refusal.REVISION_MISMATCH), e.applier.apply(stale.id))

        val bare = ModificationApplier(e.activities, e.orders, e.mods, e.tasks)
        val guarded = e.deleteRequest(EntityRef.Order(OrderId("o")), EntityRef.Activity(ActivityId("root")))
        e.approve(guarded.id, EntityRef.Activity(ActivityId("root")))
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            bare.apply(guarded.id),
            "without the run and dependency guards the delete is fail-closed",
        )
    }

    @Test
    fun `create-child is still refused`() {
        val e = Env()
        e.activities.put(activity("root"))
        e.activities.put(activity("child", parent = "root"))
        val req = e.mods.request(
            target = EntityRef.Activity(ActivityId("root")),
            requester = EntityRef.Activity(ActivityId("child")),
            approver = EntityRef.Activity(ActivityId("root")),
            expectedRevision = 0,
            modification = Modification(ModificationKind.CREATE_CHILD, "", ""),
            reason = "split",
        )
        e.approve(req.id, EntityRef.Activity(ActivityId("root")))
        assertEquals(refused(Refusal.INVALID_MODIFICATION), e.applier.apply(req.id))
    }
}
