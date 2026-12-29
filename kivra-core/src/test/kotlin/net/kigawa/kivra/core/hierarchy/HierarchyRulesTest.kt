package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HierarchyRulesTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))
    private val delete = ExecPerm(ResourceRef("repo"), setOf("delete"))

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

    @Test
    fun `activity manages only its own children and orders`() {
        val parent = activity("a")
        assertEquals(allowed(), canManageChildActivity(parent, ActivityId("a")))
        assertEquals(refused(Refusal.NOT_PARENT_CHILD), canManageChildActivity(parent, ActivityId("other")))
        assertEquals(refused(Refusal.NOT_PARENT_CHILD), canManageChildActivity(parent, null))

        assertEquals(allowed(), canActivityModifyOwnOrder(parent, order("o1", "a")))
        assertEquals(
            refused(Refusal.CANNOT_MODIFY_OTHER_ACTIVITY),
            canActivityModifyOwnOrder(parent, order("o2", "other")),
        )
    }

    @Test
    fun `only root activity skips self-modification approval`() {
        assertFalse(needsApprovalForActivitySelfModification(activity("root")))
        assertTrue(needsApprovalForActivitySelfModification(activity("child", parent = "root")))
        assertTrue(needsApprovalForOrderSelfModification(), "order self-modification always needs approval")
    }

    @Test
    fun `self-modification approver follows parent relation`() {
        val root = activity("root")
        assertNull(resolveSelfModificationApprover(root, null), "root needs no approval")
        val child = activity("child", parent = "root")
        assertEquals(EntityRef.Activity(ActivityId("root")), resolveSelfModificationApprover(child, root))

        val top = order("top", "a")
        assertEquals(EntityRef.Activity(ActivityId("a")), resolveSelfModificationApprover(top, null))
        val sub = order("sub", "a", parent = "top")
        assertEquals(EntityRef.Order(OrderId("top")), resolveSelfModificationApprover(sub, top))
    }

    @Test
    fun `child order stays in the same activity`() {
        val parent = order("p", "a")
        assertEquals(allowed(), canManageChildOrder(parent, OrderId("p")))
        assertEquals(refused(Refusal.NOT_PARENT_CHILD), canManageChildOrder(parent, OrderId("other")))
        assertEquals(allowed(), checkChildOrderSameActivity(parent, ActivityId("a")))
        assertEquals(refused(Refusal.NOT_SAME_ACTIVITY), checkChildOrderSameActivity(parent, ActivityId("b")))
    }

    @Test
    fun `message send follows section 6-2`() {
        val a1 = EntityRef.Activity(ActivityId("a1"))
        val a2 = EntityRef.Activity(ActivityId("a2"))
        val o1 = EntityRef.Order(OrderId("o1"))
        val o2 = EntityRef.Order(OrderId("o2"))
        val t1 = EntityRef.Task(TaskId("t1"))
        val t2 = EntityRef.Task(TaskId("t2"))

        // Activity -> Activity 可 (他宛)、自身宛は不可
        assertEquals(allowed(), canSendMessage(a1, a2))
        assertEquals(refused(Refusal.MESSAGE_NOT_PERMITTED), canSendMessage(a1, a1))
        // Activity -> 自身の Order 可 / Task 不可
        assertEquals(allowed(), canSendMessage(a1, o1, MessageRelation(senderIsOwnerActivity = true)))
        assertEquals(refused(Refusal.MESSAGE_NOT_PERMITTED), canSendMessage(a1, o1))
        assertEquals(refused(Refusal.MESSAGE_NOT_PERMITTED), canSendMessage(a1, t1))

        // Order -> 所属 Activity / 同一 Activity の Order / 直接の子 Task
        assertEquals(allowed(), canSendMessage(o1, a1, MessageRelation(orderToOwnActivity = true)))
        assertEquals(refused(Refusal.MESSAGE_NOT_PERMITTED), canSendMessage(o1, a1))
        assertEquals(allowed(), canSendMessage(o1, o2, MessageRelation(sameActivity = true)))
        assertEquals(refused(Refusal.MESSAGE_NOT_PERMITTED), canSendMessage(o1, o2))
        assertEquals(allowed(), canSendMessage(o1, t1, MessageRelation(isDirectParentChild = true)))
        assertEquals(refused(Refusal.MESSAGE_NOT_PERMITTED), canSendMessage(o1, t1))

        // Task -> 直接の親 Order / 直接の親・子 Task のみ
        assertEquals(allowed(), canSendMessage(t1, o1, MessageRelation(isDirectParentChild = true)))
        assertEquals(refused(Refusal.MESSAGE_NOT_PERMITTED), canSendMessage(t1, o1))
        assertEquals(allowed(), canSendMessage(t1, t2, MessageRelation(isDirectParentChild = true)))
        assertEquals(refused(Refusal.MESSAGE_NOT_PERMITTED), canSendMessage(t1, t2))
        assertEquals(refused(Refusal.MESSAGE_NOT_PERMITTED), canSendMessage(t1, a1))
    }

    @Test
    fun `message relation resolution refuses missing sender and recipient on every direction`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val a1 = EntityRef.Activity(ActivityId("a1"))
        val a2 = EntityRef.Activity(ActivityId("a2"))
        val ghost = EntityRef.Activity(ActivityId("ghost"))
        val o1 = EntityRef.Order(OrderId("o1"))
        val t1 = EntityRef.Task(TaskId("t1"))

        // 存在しない entity は Activity -> Activity でも関係を組まない (fail-closed)。
        assertEquals(null, resolveMessageRelation(a1, a2, activities, orders, tasks))
        assertEquals(null, resolveMessageRelation(a1, ghost, activities, orders, tasks))

        activities.put(activity("a1"))
        activities.put(activity("a2"))
        orders.put(order("o1", "a1"))
        tasks.put(
            Task(
                id = TaskId("t1"), orderId = OrderId("o1"), parentId = null, title = "t1", description = "",
                execPerms = emptySet(), revision = 0, status = TaskStatus.PENDING,
            ),
        )

        // 両端が存在すれば関係が組める。
        assertEquals(MessageRelation(), resolveMessageRelation(a1, a2, activities, orders, tasks))
        assertEquals(
            MessageRelation(senderIsOwnerActivity = true),
            resolveMessageRelation(a1, o1, activities, orders, tasks),
        )
        assertEquals(
            MessageRelation(orderToOwnActivity = true),
            resolveMessageRelation(o1, a1, activities, orders, tasks),
        )
        assertEquals(
            MessageRelation(isDirectParentChild = true),
            resolveMessageRelation(o1, t1, activities, orders, tasks),
        )
        assertEquals(
            MessageRelation(isDirectParentChild = true),
            resolveMessageRelation(t1, o1, activities, orders, tasks),
        )

        // 送信側・受信側のどちらが欠けても null。
        assertEquals(null, resolveMessageRelation(ghost, a1, activities, orders, tasks))
        assertEquals(null, resolveMessageRelation(a1, ghost, activities, orders, tasks))
        assertEquals(null, resolveMessageRelation(ghost, o1, activities, orders, tasks))
        assertEquals(null, resolveMessageRelation(o1, ghost, activities, orders, tasks))
        assertEquals(null, resolveMessageRelation(t1, ghost, activities, orders, tasks))

        // sendResolved は未知の送信者を NOT_FOUND で拒否する (MCP / REST 共通)。
        val messages = MessageService(InMemoryMessageStore())
        val message = Message(
            id = MessageId("m1"), sender = ghost, recipient = a1, type = MessageType.REPORT,
            content = "hi", conversationId = ConversationId("c1"), replyToId = null,
            createdAt = java.time.Instant.now(),
        )
        assertEquals(refused(Refusal.NOT_FOUND), messages.sendResolved(message, activities, orders, tasks))
        assertEquals(emptyList(), messages.forRecipient(a1))
    }

    @Test
    fun `domain and scoped binds are independent sets`() {
        // Domain と Scoped は独立した権限集合 (2026-12-19 確定)。Scoped ⊆ Domain の制約は無い。
        // Scoped のみを持つ Activity は作成できる。自身の Domain と Scoped の相互変換は
        // 型で分離されており、経路自体が無い (Domain -> Scoped / Scoped -> Domain とも不可)。
        val activities = InMemoryActivityStore()
        val mgr = ActivityManager(activities, InMemoryBindingStore())
        assertEquals(allowed(), mgr.create(activity("root")))

        val scopedOnly = activity("scoped-only", parent = "root").copy(
            domainBindPerms = emptySet(),
            scopedBindPerms = setOf(ScopedBindPerm(setOf(read))),
        )
        assertEquals(allowed(), mgr.create(scopedOnly), "scoped without domain is a valid independent set")
        assertEquals(setOf(read), activities.get(ActivityId("scoped-only"))?.scopedExecPerms())

        // Domain のみ・Scoped のみ・両方、いずれも独立して保持できる。
        val domainOnly = activity("domain-only", parent = "root").copy(
            domainBindPerms = setOf(DomainBindPerm(setOf(write))),
            scopedBindPerms = emptySet(),
        )
        assertEquals(allowed(), mgr.create(domainOnly))
        assertEquals(setOf(write), activities.get(ActivityId("domain-only"))?.domainExecPerms())
        assertEquals(emptySet(), activities.get(ActivityId("domain-only"))?.scopedExecPerms())
    }

    @Test
    fun `activity and order status tables refuse off-table jumps`() {
        assertEquals(allowed(), checkActivityStatusTransition(ActivityStatus.ACTIVE, ActivityStatus.ACTIVE))
        assertEquals(allowed(), checkActivityStatusTransition(ActivityStatus.ACTIVE, ActivityStatus.SUSPENDED))
        assertEquals(allowed(), checkActivityStatusTransition(ActivityStatus.SUSPENDED, ActivityStatus.ACTIVE))
        assertEquals(allowed(), checkActivityStatusTransition(ActivityStatus.ACTIVE, ActivityStatus.ARCHIVED))
        assertEquals(allowed(), checkActivityStatusTransition(ActivityStatus.SUSPENDED, ActivityStatus.ARCHIVED))
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            checkActivityStatusTransition(ActivityStatus.ARCHIVED, ActivityStatus.ACTIVE),
            "archived is terminal",
        )
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            checkActivityStatusTransition(ActivityStatus.ARCHIVED, ActivityStatus.SUSPENDED),
        )

        assertEquals(allowed(), checkOrderStatusTransition(OrderStatus.OPEN, OrderStatus.OPEN))
        assertEquals(allowed(), checkOrderStatusTransition(OrderStatus.OPEN, OrderStatus.IN_PROGRESS))
        assertEquals(allowed(), checkOrderStatusTransition(OrderStatus.IN_PROGRESS, OrderStatus.COMPLETED))
        assertEquals(allowed(), checkOrderStatusTransition(OrderStatus.IN_PROGRESS, OrderStatus.CANCELLED))
        assertEquals(allowed(), checkOrderStatusTransition(OrderStatus.OPEN, OrderStatus.CANCELLED))
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            checkOrderStatusTransition(OrderStatus.OPEN, OrderStatus.COMPLETED),
            "skipping IN_PROGRESS is refused",
        )
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            checkOrderStatusTransition(OrderStatus.COMPLETED, OrderStatus.IN_PROGRESS),
            "completed is terminal",
        )
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            checkOrderStatusTransition(OrderStatus.CANCELLED, OrderStatus.OPEN),
            "cancelled is terminal",
        )
    }

    @Test
    fun `bind assignment stays within held perms`() {
        val granter = activity("a")
        // Scoped (read, write) で子 Activity の Domain に read は可、delete は不可 (§7.4 の例)
        assertEquals(
            allowed(),
            checkBindAssignment(granter, BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read)),
        )
        assertEquals(
            refused(Refusal.EXCEEDS_HELD_PERMS),
            checkBindAssignment(granter, BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(delete)),
        )
        // Domain (read, write, delete) で自身の Order の Domain に delete は可
        assertEquals(
            allowed(),
            checkBindAssignment(granter, BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN, setOf(delete)),
        )
        // Order -> 自身の Task の Exec は Domain を使用
        val parentOrder = order("p", "a")
        assertEquals(
            allowed(),
            checkBindAssignment(parentOrder, BindAssignment.ORDER_TO_OWN_TASK_EXEC, setOf(read, write, delete)),
        )
        // Root 創世は grant 経路では扱えない (専用経路のみ)。TASK_TO_CHILD_EXEC は 2026-12-19 に廃止。
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            checkBindAssignment(granter, BindAssignment.ROOT_BOOTSTRAP, setOf(read)),
        )
    }

    @Test
    fun `covers requires same resource and subset actions`() {
        assertTrue(covers(setOf(read, write), setOf(read)))
        assertFalse(covers(setOf(read), setOf(write)))
        assertFalse(covers(setOf(read), setOf(ExecPerm(ResourceRef("other"), setOf("read")))))
        // 要求側の制約が付与側以下 (厳しい) の場合のみ可
        val loose = ExecPerm(ResourceRef("repo"), setOf("read"), setOf("office-hours"))
        val strict = ExecPerm(ResourceRef("repo"), setOf("read"), setOf("office-hours", "mfa"))
        assertTrue(covers(setOf(loose), setOf(strict)))
        assertFalse(covers(setOf(strict), setOf(loose)))
    }

    @Test
    fun `modification revision must match`() {
        assertEquals(allowed(), checkModificationRevision(3, 3))
        assertEquals(refused(Refusal.REVISION_MISMATCH), checkModificationRevision(3, 4))
    }

    @Test
    fun `ids and models reject blank input`() {
        assertFailsWith<IllegalArgumentException> { ActivityId(" ") }
        assertFailsWith<IllegalArgumentException> { OrderId("") }
        assertFailsWith<IllegalArgumentException> { TaskId("") }
        assertFailsWith<IllegalArgumentException> {
            order("o", "a").copy(title = " ")
        }
    }
}
