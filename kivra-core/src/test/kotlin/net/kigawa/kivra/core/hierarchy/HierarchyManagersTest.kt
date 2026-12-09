package net.kigawa.kivra.core.hierarchy

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HierarchyManagersTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))
    private val delete = ExecPerm(ResourceRef("repo"), setOf("delete"))

    private fun activity(id: String, parent: String? = null, revision: Long = 0) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(setOf(read, write, delete))),
        scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write))),
        revision = revision,
        status = ActivityStatus.ACTIVE,
    )

    private fun order(id: String, activityId: String, parent: String? = null, revision: Long = 0) = Order(
        id = OrderId(id),
        activityId = ActivityId(activityId),
        parentId = parent?.let { OrderId(it) },
        title = id,
        description = "",
        acceptanceCriteria = emptyList(),
        domainBindPerms = setOf(DomainBindPerm(setOf(read, write, delete))),
        scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write))),
        revision = revision,
        status = OrderStatus.OPEN,
    )

    private fun task(id: String, orderId: String, parent: String? = null, perms: Set<ExecPerm> = setOf(read)) = Task(
        id = TaskId(id),
        orderId = OrderId(orderId),
        parentId = parent?.let { TaskId(it) },
        title = id,
        description = "",
        execPerms = perms,
        status = TaskStatus.PENDING,
    )

    private fun message(from: EntityRef, to: EntityRef) = Message(
        id = MessageId("m1"),
        sender = from,
        recipient = to,
        type = MessageType.REPORT,
        content = "done",
        conversationId = ConversationId("c1"),
        replyToId = null,
        createdAt = Instant.parse("2026-12-08T00:00:00Z"),
    )

    @Test
    fun `root is single and children need an existing parent`() {
        val mgr = ActivityManager(InMemoryActivityStore())
        assertEquals(allowed(), mgr.create(activity("root")))
        assertEquals(refused(Refusal.ALREADY_EXISTS), mgr.create(activity("root2")))
        assertEquals(refused(Refusal.NOT_FOUND), mgr.create(activity("orphan", parent = "missing")))
        assertEquals(refused(Refusal.ALREADY_EXISTS), mgr.create(activity("root")))
        assertEquals(allowed(), mgr.create(activity("child", parent = "root")))
    }

    @Test
    fun `parent updates child with revision cas`() {
        val mgr = ActivityManager(InMemoryActivityStore())
        mgr.create(activity("root"))
        mgr.create(activity("child", parent = "root"))
        assertEquals(
            refused(Refusal.REVISION_MISMATCH),
            mgr.updateChild(ActivityId("root"), activity("child", parent = "root"), expectedRevision = 9),
        )
        assertEquals(
            allowed(),
            mgr.updateChild(ActivityId("root"), activity("child", parent = "root", revision = 0).copy(name = "new"), expectedRevision = 0),
        )
        assertEquals(1, mgr.get(ActivityId("child"))?.revision)
    }

    @Test
    fun `self modification of child needs approved request`() {
        val activities = InMemoryActivityStore()
        val mgr = ActivityManager(activities)
        mgr.create(activity("root"))
        mgr.create(activity("child", parent = "root"))
        val mods = ModificationManager(InMemoryModificationStore())

        // 承認なしは拒否
        assertEquals(
            refused(Refusal.SELF_MODIFICATION_NEEDS_APPROVAL),
            mgr.updateSelf(activity("child", parent = "root").copy(description = "x"), expectedRevision = 0, approval = null),
        )
        // 申請 -> 承認 -> 自己改変 -> 適用記録のフルフロー
        val req = mods.request(
            target = EntityRef.Activity(ActivityId("child")),
            requester = EntityRef.Activity(ActivityId("child")),
            approver = EntityRef.Activity(ActivityId("root")),
            expectedRevision = 0,
            modification = Modification(ModificationKind.UPDATE, "description", "x"),
            reason = "update",
        )
        assertEquals(refused(Refusal.NOT_APPROVER), mods.decide(req.id, EntityRef.Activity(ActivityId("other")), approved = true))
        assertEquals(allowed(), mods.decide(req.id, EntityRef.Activity(ActivityId("root")), approved = true))
        assertEquals(refused(Refusal.WRONG_STATUS), mods.decide(req.id, EntityRef.Activity(ActivityId("root")), approved = true))
        val approved = mods.get(req.id)
        assertEquals(
            allowed(),
            mgr.updateSelf(activity("child", parent = "root").copy(description = "x"), expectedRevision = 0, approval = approved),
        )
        assertEquals(allowed(), mods.markApplied(req.id, currentRevision = 0))
        assertEquals(ModificationStatus.APPLIED, mods.get(req.id)?.status)
    }

    @Test
    fun `root self modification needs no approval`() {
        val mgr = ActivityManager(InMemoryActivityStore())
        mgr.create(activity("root"))
        assertEquals(
            allowed(),
            mgr.updateSelf(activity("root").copy(description = "r"), expectedRevision = 0, approval = null),
        )
    }

    @Test
    fun `order hierarchy keeps activity and revision`() {
        val activities = InMemoryActivityStore()
        val actMgr = ActivityManager(activities)
        actMgr.create(activity("a"))
        val mgr = OrderManager(activities, InMemoryOrderStore())
        assertEquals(allowed(), mgr.createTopLevel(activity("a"), order("top", "a")))
        assertEquals(refused(Refusal.NOT_FOUND), mgr.createTopLevel(activity("missing"), order("x", "missing")))
        assertEquals(refused(Refusal.NOT_SAME_ACTIVITY), mgr.createChild(order("top", "a"), order("sub", "b", parent = "top")))
        assertEquals(allowed(), mgr.createChild(order("top", "a"), order("sub", "a", parent = "top")))
        // Order の自己改変は承認必須
        assertEquals(
            refused(Refusal.SELF_MODIFICATION_NEEDS_APPROVAL),
            mgr.updateSelf(order("top", "a").copy(description = "x"), expectedRevision = 0, approval = null),
        )
    }

    @Test
    fun `task exec perms stay within order domain bind`() {
        val activities = InMemoryActivityStore()
        ActivityManager(activities).create(activity("a"))
        val orders = InMemoryOrderStore()
        val orderMgr = OrderManager(activities, orders)
        orderMgr.createTopLevel(activity("a"), order("top", "a"))
        val mgr = TaskManager(orders, InMemoryTaskStore())
        assertEquals(allowed(), mgr.create(order("top", "a"), task("t1", "top", perms = setOf(read, delete))))
        assertEquals(
            refused(Refusal.EXCEEDS_HELD_PERMS),
            mgr.create(order("top", "a"), task("t2", "top", perms = setOf(ExecPerm(ResourceRef("other"), setOf("read"))))),
        )
        assertEquals(allowed(), mgr.createChild(task("t1", "top", perms = setOf(read)), task("t1c", "top", parent = "t1")))
    }

    @Test
    fun `message service enforces send perms`() {
        val svc = MessageService(InMemoryMessageStore())
        val a1 = EntityRef.Activity(ActivityId("a1"))
        val o1 = EntityRef.Order(OrderId("o1"))
        assertEquals(
            refused(Refusal.MESSAGE_NOT_PERMITTED),
            svc.send(message(a1, o1)),
        )
        assertEquals(
            allowed(),
            svc.send(message(a1, o1), MessageRelation(senderIsOwnerActivity = true)),
        )
        assertEquals(1, svc.forRecipient(o1).size)
        assertEquals(1, svc.conversation(ConversationId("c1")).size)
    }

    @Test
    fun `modification rejects double apply and revision drift`() {
        val mods = ModificationManager(InMemoryModificationStore())
        val req = mods.request(
            target = EntityRef.Order(OrderId("o")),
            requester = EntityRef.Order(OrderId("o")),
            approver = EntityRef.Activity(ActivityId("a")),
            expectedRevision = 2,
            modification = Modification(ModificationKind.UPDATE, "title", "new"),
            reason = "fix",
        )
        assertNotNull(mods.get(req.id))
        mods.decide(req.id, EntityRef.Activity(ActivityId("a")), approved = true)
        assertEquals(refused(Refusal.REVISION_MISMATCH), mods.markApplied(req.id, currentRevision = 3))
        assertEquals(allowed(), mods.markApplied(req.id, currentRevision = 2))
        assertEquals(refused(Refusal.WRONG_STATUS), mods.markApplied(req.id, currentRevision = 2))
        assertTrue(mods.decide(ModificationRequestId("missing"), EntityRef.Activity(ActivityId("a")), approved = true) is Decision.Refused)
    }
}
