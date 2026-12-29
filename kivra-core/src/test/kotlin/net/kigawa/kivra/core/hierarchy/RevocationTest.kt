package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RevocationTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))
    private val delete = ExecPerm(ResourceRef("repo"), setOf("delete"))

    private fun holder(domain: Set<ExecPerm>, scoped: Set<ExecPerm>) = object : BindPermHolder {
        override val domainBindPerms = setOf(DomainBindPerm(domain))
        override val scopedBindPerms = setOf(ScopedBindPerm(scoped))
    }

    private fun activity(id: String, parent: String? = null, scoped: Set<ExecPerm> = setOf(read, write)) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(setOf(read, write, delete))),
        scopedBindPerms = setOf(ScopedBindPerm(scoped)),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )

    @Test
    fun `revoke strips cascaded perms from entities and bumps revision`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        activities.put(activity("a"))
        activities.put(activity("b", parent = "a"))
        val permissions = PermissionManager(InMemoryBindingStore())
        val service = RevocationService(permissions, activities, orders, tasks)
        val granter = holder(setOf(read, write, delete), setOf(read, write))

        assertEquals(allowed(), permissions.grant(granter, EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b")), BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read, write)))
        assertEquals(allowed(), permissions.grant(holder(setOf(read, write), setOf(read, write)), EntityRef.Activity(ActivityId("b")), EntityRef.Activity(ActivityId("missing-task-target")), BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read)))

        val result = service.revoke(EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b")))
        assertEquals(2, result.revoked.size, "a->b and the derived b->missing are both removed")
        assertEquals(listOf(EntityRef.Activity(ActivityId("b"))), result.stripped, "the missing target has nothing to strip")
        val stripped = activities.get(ActivityId("b"))!!
        assertEquals(setOf(DomainBindPerm(setOf(delete))), stripped.domainBindPerms)
        assertTrue(stripped.scopedBindPerms.isEmpty(), "emptied bind entries are pruned")
        assertEquals(1, stripped.revision)
    }

    @Test
    fun `revoking the root bootstrap cascades through the whole subtree`() {
        val activities = InMemoryActivityStore()
        val bindings = InMemoryBindingStore()
        val permissions = PermissionManager(bindings)
        val actMgr = ActivityManager(activities, bindings)
        val service = RevocationService(permissions, activities, InMemoryOrderStore(), InMemoryTaskStore())
        assertEquals(allowed(), actMgr.create(activity("a")))
        assertEquals(allowed(), actMgr.create(activity("b", parent = "a")))

        val result = service.revoke(EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("a")))
        assertEquals(3, result.revoked.size, "genesis plus the two parent-to-child edges")
        assertEquals(
            setOf(EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b"))),
            result.stripped.toSet(),
        )
        val strippedRoot = activities.get(ActivityId("a"))!!
        assertTrue(strippedRoot.domainBindPerms.isEmpty())
        assertTrue(strippedRoot.scopedBindPerms.isEmpty())
        val strippedChild = activities.get(ActivityId("b"))!!
        assertTrue(strippedChild.domainBindPerms.isEmpty())
        assertTrue(strippedChild.scopedBindPerms.isEmpty())
        assertTrue(bindings.byTarget(EntityRef.Activity(ActivityId("b"))).isEmpty())
    }

    @Test
    fun `revoke with nothing recorded changes nothing`() {
        val service = RevocationService(
            PermissionManager(InMemoryBindingStore()),
            InMemoryActivityStore(), InMemoryOrderStore(), InMemoryTaskStore(),
        )
        val result = service.revoke(EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b")))
        assertTrue(result.revoked.isEmpty())
        assertTrue(result.stripped.isEmpty())
        assertTrue(service.preview(EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b"))).revoked.isEmpty())
    }

    @Test
    fun `preview reports cascade and running runs without mutating anything`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        activities.put(activity("a"))
        activities.put(activity("b", parent = "a"))
        val task = Task(
            id = TaskId("t1"),
            orderId = OrderId("o1"),
            parentId = null,
            title = "T",
            description = "",
            execPerms = setOf(read),
            revision = 0,
            status = TaskStatus.PENDING,
        )
        tasks.put(task)
        val permissions = PermissionManager(InMemoryBindingStore())
        val runMgr = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        val service = RevocationService(permissions, activities, orders, tasks, runMgr)
        val granter = holder(setOf(read, write, delete), setOf(read, write))
        assertEquals(allowed(), permissions.grant(granter, EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b")), BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read, write)))
        assertEquals(allowed(), permissions.grant(holder(setOf(read), setOf(read)), EntityRef.Activity(ActivityId("b")), EntityRef.Activity(ActivityId("missing")), BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read)))
        assertEquals(allowed(), permissions.grant(holder(setOf(read), setOf(read)), EntityRef.Order(OrderId("o1")), EntityRef.Task(TaskId("t1")), BindAssignment.ORDER_TO_OWN_TASK_EXEC, setOf(read)))
        val run = runMgr.start(TaskId("t1"))!!

        val preview = service.preview(EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b")))
        assertEquals(2, preview.revoked.size, "a->b and the derived b->missing")
        assertEquals(listOf(EntityRef.Activity(ActivityId("b"))), preview.stripped)
        assertTrue(preview.stoppedRuns.isEmpty())
        assertEquals(setOf(DomainBindPerm(setOf(read, write, delete))), activities.get(ActivityId("b"))!!.domainBindPerms, "preview leaves the entity untouched")

        val taskPreview = service.preview(EntityRef.Order(OrderId("o1")), EntityRef.Task(TaskId("t1")))
        assertEquals(1, taskPreview.revoked.size)
        assertEquals(listOf(EntityRef.Task(TaskId("t1"))), taskPreview.stripped)
        assertEquals(listOf(run.id), taskPreview.stoppedRuns)
        assertEquals(setOf(read), tasks.get(TaskId("t1"))!!.execPerms, "preview does not strip")
        assertEquals(TaskRunStatus.RUNNING, runMgr.get(run.id)!!.status, "preview does not move the run")

        val actual = service.revoke(EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b")))
        assertEquals(preview.revoked.size, actual.revoked.size)
        assertEquals(preview.stripped, actual.stripped)
    }
}
