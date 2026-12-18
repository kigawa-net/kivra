package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ModificationApplierTest {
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

    private fun ModificationManager.newRequest(
        target: EntityRef = EntityRef.Activity(ActivityId("child")),
        approver: EntityRef = EntityRef.Activity(ActivityId("root")),
        expectedRevision: Long = 0,
        kind: ModificationKind = ModificationKind.UPDATE,
        path: String = "description",
        value: String = "new",
    ) = request(
        target = target,
        requester = target,
        approver = approver,
        expectedRevision = expectedRevision,
        modification = Modification(kind, path, value),
        reason = "fix",
    )

    private fun approve(mods: ModificationManager, id: ModificationRequestId, approver: EntityRef) {
        assertEquals(allowed(), mods.decide(id, approver, approved = true))
    }

    @Test
    fun `approved update applies, bumps revision and marks applied`() {
        val activities = InMemoryActivityStore()
        activities.put(activity("root"))
        activities.put(activity("child", parent = "root"))
        val mods = ModificationManager(InMemoryModificationStore())
        val applier = ModificationApplier(activities, InMemoryOrderStore(), mods, InMemoryTaskStore())
        val req = mods.newRequest()
        approve(mods, req.id, EntityRef.Activity(ActivityId("root")))

        assertEquals(allowed(), applier.apply(req.id))
        assertEquals("new", activities.get(ActivityId("child"))?.description)
        assertEquals(1, activities.get(ActivityId("child"))?.revision)
        assertEquals(ModificationStatus.APPLIED, mods.get(req.id)?.status)
    }

    @Test
    fun `approved task update applies and bumps revision`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        tasks.put(
            Task(
                id = TaskId("t"), orderId = OrderId("o"), parentId = null,
                title = "old", description = "", execPerms = emptySet(),
                revision = 0, status = TaskStatus.PENDING,
            ),
        )
        val mods = ModificationManager(InMemoryModificationStore())
        val applier = ModificationApplier(activities, orders, mods, tasks)
        val req = mods.newRequest(
            target = EntityRef.Task(TaskId("t")),
            approver = EntityRef.Order(OrderId("o")),
            path = "title",
            value = "new",
        )
        approve(mods, req.id, EntityRef.Order(OrderId("o")))

        assertEquals(allowed(), applier.apply(req.id))
        assertEquals("new", tasks.get(TaskId("t"))?.title)
        assertEquals(1, tasks.get(TaskId("t"))?.revision)
        assertEquals(ModificationStatus.APPLIED, mods.get(req.id)?.status)
    }

    @Test
    fun `unapproved, stale and unknown path targets are refused`() {
        val activities = InMemoryActivityStore()
        activities.put(activity("root"))
        activities.put(activity("child", parent = "root"))
        val mods = ModificationManager(InMemoryModificationStore())
        val applier = ModificationApplier(activities, InMemoryOrderStore(), mods, InMemoryTaskStore())
        val root = EntityRef.Activity(ActivityId("root"))

        val pending = mods.newRequest()
        assertEquals(refused(Refusal.WRONG_STATUS), applier.apply(pending.id))

        val stale = mods.newRequest(expectedRevision = 9)
        approve(mods, stale.id, root)
        assertEquals(refused(Refusal.REVISION_MISMATCH), applier.apply(stale.id))

        val badPath = mods.newRequest(path = "owner")
        approve(mods, badPath.id, root)
        assertEquals(refused(Refusal.INVALID_MODIFICATION), applier.apply(badPath.id))

        val missingTask = mods.newRequest(target = EntityRef.Task(TaskId("t")))
        approve(mods, missingTask.id, root)
        assertEquals(refused(Refusal.NOT_FOUND), applier.apply(missingTask.id))

        assertEquals(refused(Refusal.NOT_FOUND), applier.apply(ModificationRequestId("missing")))
        assertTrue(
            activities.get(ActivityId("child"))?.description.isNullOrEmpty(),
            "nothing was written by the refusals",
        )
    }

    @Test
    fun `approved status jumps off the table are refused`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        activities.put(activity("root"))
        orders.put(
            Order(
                id = OrderId("o"), activityId = ActivityId("root"), parentId = null, title = "o", description = "",
                acceptanceCriteria = emptyList(), domainBindPerms = emptySet(), scopedBindPerms = emptySet(),
                revision = 0, status = OrderStatus.OPEN,
            ),
        )
        val mods = ModificationManager(InMemoryModificationStore())
        val applier = ModificationApplier(activities, orders, mods, InMemoryTaskStore())
        val req = mods.newRequest(
            target = EntityRef.Order(OrderId("o")),
            path = "status",
            value = "COMPLETED",
        )
        approve(mods, req.id, EntityRef.Activity(ActivityId("root")))

        assertEquals(refused(Refusal.INVALID_MODIFICATION), applier.apply(req.id))
        assertEquals(OrderStatus.OPEN, orders.get(OrderId("o"))?.status)
        assertEquals(ModificationStatus.APPROVED, mods.get(req.id)?.status, "refused applies change nothing")
    }

    @Test
    fun `relation resolution is null for missing entities`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val orderRef = EntityRef.Order(OrderId("o"))
        assertEquals(
            null,
            resolveMessageRelation(EntityRef.Activity(ActivityId("a")), orderRef, activities, orders, tasks),
        )
        val mgr = ActivityManager(activities)
        mgr.create(activity("a"))
        val orderMgr = OrderManager(activities, orders)
        val order = Order(
            id = OrderId("o"), activityId = ActivityId("a"), parentId = null, title = "o", description = "",
            acceptanceCriteria = emptyList(), domainBindPerms = emptySet(), scopedBindPerms = emptySet(),
            revision = 0, status = OrderStatus.OPEN,
        )
        orderMgr.createTopLevel(activity("a"), order)
        assertEquals(
            MessageRelation(senderIsOwnerActivity = true),
            resolveMessageRelation(EntityRef.Activity(ActivityId("a")), orderRef, activities, orders, tasks),
        )
    }
}
