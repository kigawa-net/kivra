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
        revision = 0,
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
    fun `children stay in the parent project`() {
        val mgr = ActivityManager(InMemoryActivityStore())
        val project = "A".repeat(26)
        val other = "B".repeat(26)
        assertEquals(allowed(), mgr.create(activity("root")))
        assertEquals(allowed(), mgr.create(activity("proj", parent = "root", projectId = project)))
        // 親と異なる projectId の子は拒否 (木はプロジェクトを跨がない)。
        assertEquals(
            refused(Refusal.PROJECT_MISMATCH),
            mgr.create(activity("cross", parent = "proj", projectId = other)),
        )
        assertEquals(refused(Refusal.PROJECT_MISMATCH), mgr.create(activity("unscoped", parent = "proj")))
        // 同じ projectId は可。無所属の親の子は無所属のみ可。
        assertEquals(allowed(), mgr.create(activity("child", parent = "proj", projectId = project)))
        assertEquals(allowed(), mgr.create(activity("plain", parent = "root")))
        // ofProject はそのプロジェクトの Activity だけ返す。
        assertEquals(listOf("child", "proj"), mgr.ofProject(project).map { it.id.value }.sorted())
        assertTrue(mgr.ofProject(other).isEmpty())
    }

    private fun activity(id: String, parent: String? = null, revision: Long = 0, projectId: String? = null) = Activity(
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
        projectId = projectId,
    )

    @Test
    fun `order managing subject follows its activity`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val actMgr = ActivityManager(activities)
        val orderMgr = OrderManager(activities, orders)
        assertEquals(allowed(), actMgr.create(activity("root").copy(type = ActivityType.USER)))
        assertEquals(allowed(), actMgr.create(activity("sys", parent = "root").copy(type = ActivityType.SYSTEM)))
        val root = activities.get(ActivityId("root"))!!
        val sys = activities.get(ActivityId("sys"))!!
        assertEquals(allowed(), orderMgr.createTopLevel(root, order("o1", "root")))
        assertEquals(allowed(), orderMgr.createTopLevel(sys, order("o2", "sys")))

        assertEquals(ActivityType.USER, managingType(orders.get(OrderId("o1"))!!, activities))
        assertEquals(ActivityType.SYSTEM, managingType(orders.get(OrderId("o2"))!!, activities))
        assertEquals(
            null,
            managingType(order("ghost", "missing"), activities),
            "an order without its activity has no managing subject",
        )
    }

    @Test
    fun `domain and scoped binds stay independent on create and update`() {
        val other = ExecPerm(ResourceRef("other"), setOf("read"))
        val mgr = ActivityManager(InMemoryActivityStore())
        assertEquals(allowed(), mgr.create(activity("root")))
        // Domain と Scoped は独立 (2026-12-19)。Scoped のみ・Domain 外の Scoped も作れる。
        val scopedOnlyChild = activity("scoped", parent = "root").copy(
            domainBindPerms = emptySet(),
            scopedBindPerms = setOf(ScopedBindPerm(setOf(other))),
        )
        assertEquals(allowed(), mgr.create(scopedOnlyChild))
        assertEquals(setOf(ScopedBindPerm(setOf(other))), mgr.get(ActivityId("scoped"))?.scopedBindPerms)

        val scopedOnlyChild2 = activity("child", parent = "root").copy(
            domainBindPerms = emptySet(),
            scopedBindPerms = setOf(ScopedBindPerm(setOf(other))),
        )
        assertEquals(allowed(), mgr.create(scopedOnlyChild2))

        // 改変で Scoped を Domain 外に広げることもできる (独立集合のため)
        assertEquals(allowed(), mgr.create(activity("ok", parent = "root")))
        val widened = mgr.get(ActivityId("ok"))!!.copy(scopedBindPerms = setOf(ScopedBindPerm(setOf(other))))
        assertEquals(
            allowed(),
            mgr.updateChild(ActivityId("root"), widened, expectedRevision = 0),
        )
        assertEquals(
            setOf(ScopedBindPerm(setOf(other))),
            mgr.get(ActivityId("ok"))?.scopedBindPerms,
        )

        // Order の作成・改変も同じ (独立)
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val amgr = ActivityManager(activities)
        val omgr = OrderManager(activities, orders)
        assertEquals(allowed(), amgr.create(activity("root")))
        val root = activities.get(ActivityId("root"))!!
        val scopedOrder = order("scoped-o", "root").copy(
            domainBindPerms = emptySet(),
            scopedBindPerms = setOf(ScopedBindPerm(setOf(other))),
        )
        assertEquals(allowed(), omgr.createTopLevel(root, scopedOrder))
        assertEquals(allowed(), omgr.createTopLevel(root, order("o", "root")))
        assertEquals(allowed(), omgr.createChild(orders.get(OrderId("o"))!!, order("c", "root", parent = "o")))
        val widenedChild = orders.get(OrderId("c"))!!.copy(scopedBindPerms = setOf(ScopedBindPerm(setOf(other))))
        assertEquals(
            allowed(),
            omgr.updateChild(OrderId("o"), widenedChild, expectedRevision = 0),
        )
    }

    @Test
    fun `polling activities need a sane interval`() {
        val mgr = ActivityManager(InMemoryActivityStore())
        assertEquals(allowed(), mgr.create(activity("root")))
        val bad = activity("bad", parent = "root").copy(
            operation = OperationDefinition(kind = "polling", config = mapOf("intervalSeconds" to "1")),
        )
        assertEquals(refused(Refusal.INVALID_MODIFICATION), mgr.create(bad))
        assertEquals(null, mgr.get(ActivityId("bad")))
        val good = activity("good", parent = "root").copy(
            operation = OperationDefinition(kind = "polling", config = mapOf("intervalSeconds" to "60")),
        )
        assertEquals(allowed(), mgr.create(good))
        // 更新で壊すことは不可。直した値への変更は可
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            mgr.updateOperation(ActivityId("good"), null, mapOf("intervalSeconds" to "abc"), expectedRevision = 0),
        )
        assertEquals(
            allowed(),
            mgr.updateOperation(ActivityId("good"), null, mapOf("intervalSeconds" to "120"), expectedRevision = 0),
        )
        assertEquals("120", mgr.get(ActivityId("good"))?.operation?.config?.get("intervalSeconds"))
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

    @Test
    fun `updateOperation advances revision with CAS`() {
        val activities = InMemoryActivityStore()
        val mgr = ActivityManager(activities)
        assertEquals(allowed(), mgr.create(activity("a")))
        assertEquals(refused(Refusal.NOT_FOUND), mgr.updateOperation(ActivityId("missing"), "polling", null, 0))
        assertEquals(refused(Refusal.REVISION_MISMATCH), mgr.updateOperation(ActivityId("a"), "polling", null, 9))
        assertEquals(
            allowed(),
            mgr.updateOperation(ActivityId("a"), "polling", mapOf("intervalSeconds" to "300"), 0),
        )
        val updated = mgr.get(ActivityId("a"))!!
        assertEquals("polling", updated.operation.kind)
        assertEquals("300", updated.operation.config["intervalSeconds"])
        assertEquals(1, updated.revision)
        assertEquals(
            allowed(),
            mgr.updateOperation(ActivityId("a"), null, mapOf("intervalSeconds" to "60"), 1),
            "omitted kind keeps the current kind",
        )
        assertEquals("polling", mgr.get(ActivityId("a"))!!.operation.kind)
        assertEquals(refused(Refusal.REVISION_MISMATCH), mgr.updateOperation(ActivityId("a"), null, null, 1), "stale revision is refused")
        assertEquals(refused(Refusal.INVALID_MODIFICATION), mgr.updateOperation(ActivityId("a"), "  ", null, 2))
    }

    @Test
    fun `parent deletes leaf child and purges bindings`() {
        val bindings = InMemoryBindingStore()
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val am = ActivityManager(activities, bindings)
        val om = OrderManager(activities, orders, bindings)
        val tm = TaskManager(orders, tasks, bindings)
        val pm = PermissionManager(bindings)

        assertEquals(allowed(), am.create(activity("root")))
        assertEquals(allowed(), am.create(activity("leaf", parent = "root")))
        assertTrue(pm.bindingsFor(EntityRef.Activity(ActivityId("leaf"))).isNotEmpty())
        assertEquals(allowed(), am.deleteChild(ActivityId("root"), ActivityId("leaf")))
        assertEquals(null, am.get(ActivityId("leaf")))
        assertTrue(
            pm.bindingsFor(EntityRef.Activity(ActivityId("leaf"))).isEmpty(),
            "deleting the child purges its assignment records",
        )

        assertEquals(allowed(), am.create(activity("mid", parent = "root")))
        assertEquals(allowed(), am.create(activity("grand", parent = "mid")))
        assertEquals(
            refused(Refusal.NOT_PARENT_CHILD),
            am.deleteChild(ActivityId("root"), ActivityId("mid")),
            "a child with children is not deletable",
        )
        assertEquals(refused(Refusal.NOT_FOUND), am.deleteChild(ActivityId("root"), ActivityId("missing")))
        assertEquals(
            refused(Refusal.NOT_PARENT_CHILD),
            am.deleteChild(ActivityId("mid"), ActivityId("root")),
            "the parent cannot be deleted through its child",
        )

        val root = am.get(ActivityId("root"))!!
        assertEquals(allowed(), om.createTopLevel(root, order("o1", "root")))
        assertEquals(allowed(), om.createChild(orders.get(OrderId("o1"))!!, order("o2", "root", parent = "o1")))
        assertEquals(allowed(), om.deleteChild(OrderId("o1"), OrderId("o2")))
        assertEquals(null, om.get(OrderId("o2")))
        assertEquals(refused(Refusal.NOT_FOUND), om.deleteChild(OrderId("o1"), OrderId("o2")))
        assertEquals(
            refused(Refusal.NOT_PARENT_CHILD),
            om.deleteChild(OrderId("o1"), OrderId("o1")),
            "a top-level order has no parent order",
        )

        val o1 = orders.get(OrderId("o1"))!!
        assertEquals(allowed(), tm.create(o1, task("t1", "o1")))
        assertEquals(allowed(), tm.createChild(tasks.get(TaskId("t1"))!!, task("t2", "o1", parent = "t1")))
        assertEquals(allowed(), tm.deleteChild(TaskId("t1"), TaskId("t2")))
        assertEquals(null, tm.get(TaskId("t2")))
        assertTrue(pm.bindingsFor(EntityRef.Task(TaskId("t2"))).isEmpty())
        assertEquals(
            refused(Refusal.NOT_PARENT_CHILD),
            tm.deleteChild(TaskId("t1"), TaskId("t1")),
            "a top-level task has no parent task",
        )
    }

    @Test
    fun `activity suspend resume archive and order progress`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val actMgr = ActivityManager(activities)
        val orderMgr = OrderManager(activities, orders)
        assertEquals(allowed(), actMgr.create(activity("root")))
        assertEquals(allowed(), actMgr.create(activity("child", parent = "root")))
        val child = ActivityId("child")

        fun setActivityStatus(status: ActivityStatus, revision: Long) =
            actMgr.updateChild(ActivityId("root"), actMgr.get(child)!!.copy(status = status), expectedRevision = revision)

        assertEquals(allowed(), setActivityStatus(ActivityStatus.SUSPENDED, 0))
        assertEquals(ActivityStatus.SUSPENDED, actMgr.get(child)?.status)
        assertEquals(allowed(), setActivityStatus(ActivityStatus.ACTIVE, 1))
        assertEquals(allowed(), setActivityStatus(ActivityStatus.ARCHIVED, 2))
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            setActivityStatus(ActivityStatus.ACTIVE, 3),
            "archived activities never resume",
        )
        assertEquals(ActivityStatus.ARCHIVED, actMgr.get(child)?.status)

        val root = activities.get(ActivityId("root"))!!
        assertEquals(allowed(), orderMgr.createTopLevel(root, order("o", "root")))
        assertEquals(allowed(), orderMgr.createChild(orders.get(OrderId("o"))!!, order("c", "root", parent = "o")))
        val c = OrderId("c")
        fun setOrderStatus(status: OrderStatus, revision: Long) =
            orderMgr.updateChild(OrderId("o"), orderMgr.get(c)!!.copy(status = status), expectedRevision = revision)

        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            setOrderStatus(OrderStatus.COMPLETED, 0),
            "OPEN skips nothing: IN_PROGRESS first",
        )
        assertEquals(allowed(), setOrderStatus(OrderStatus.IN_PROGRESS, 0))
        assertEquals(allowed(), setOrderStatus(OrderStatus.COMPLETED, 1))
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            setOrderStatus(OrderStatus.IN_PROGRESS, 2),
            "completed orders never reopen",
        )
        assertEquals(OrderStatus.COMPLETED, orderMgr.get(c)?.status)
    }
}
