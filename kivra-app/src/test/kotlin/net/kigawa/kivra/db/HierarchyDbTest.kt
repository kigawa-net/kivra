package net.kigawa.kivra.db

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.BindAssignment
import net.kigawa.kivra.core.hierarchy.ConversationId
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.ExecPerm
import net.kigawa.kivra.core.hierarchy.Message
import net.kigawa.kivra.core.hierarchy.MessageId
import net.kigawa.kivra.core.hierarchy.MessageService
import net.kigawa.kivra.core.hierarchy.MessageRelation
import net.kigawa.kivra.core.hierarchy.MessageType
import net.kigawa.kivra.core.hierarchy.Modification
import net.kigawa.kivra.core.hierarchy.ModificationKind
import net.kigawa.kivra.core.hierarchy.ModificationManager
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.Order
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.OrderStatus
import net.kigawa.kivra.core.hierarchy.ResourceRef
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.hierarchy.Task
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.core.hierarchy.TaskStatus
import net.kigawa.kivra.core.hierarchy.allowed
import net.kigawa.kivra.core.hierarchy.refused

class HierarchyDbTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))

    private fun activity(id: String, parent: String? = null, projectId: String? = null) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "desc $id",
        operation = OperationDefinition(kind = "noop", config = mapOf("k" to "v")),
        domainBindPerms = setOf(DomainBindPerm(setOf(read, write))),
        scopedBindPerms = setOf(ScopedBindPerm(setOf(read))),
        revision = 0,
        status = ActivityStatus.ACTIVE,
        projectId = projectId,
    )

    @Test
    fun `activity round trip preserves json fields`() = TestDb().use { db ->
        val store = DbActivityStore(db.database, db.clock)
        assertNull(store.get(ActivityId("a")))
        store.put(activity("a"))
        val loaded = store.get(ActivityId("a"))
        assertEquals(activity("a"), loaded?.copy())
        assertEquals(activity("a"), store.findRoot())
        assertEquals(emptyList(), store.childrenOf(ActivityId("a")))
        store.put(activity("c", parent = "a"))
        assertEquals(listOf(activity("c", parent = "a")), store.childrenOf(ActivityId("a")))
        assertTrue(store.remove(ActivityId("c")))
        assertNull(store.get(ActivityId("c")))
    }

    @Test
    fun `activity project id round trips and filters`() = TestDb().use { db ->
        val project = "A".repeat(26)
        val store = DbActivityStore(db.database, db.clock)
        store.put(activity("root"))
        store.put(activity("proj", parent = "root", projectId = project))
        store.put(activity("child", parent = "proj", projectId = project))
        assertEquals(project, store.get(ActivityId("proj"))?.projectId)
        assertEquals(listOf("child", "proj"), store.ofProject(project).map { it.id.value }.sorted())
        assertTrue(store.ofProject("B".repeat(26)).isEmpty())
    }

    @Test
    fun `creates record bindings in the durable store`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        val orders = DbOrderStore(db.database, db.clock)
        val tasks = DbTaskStore(db.database, db.clock)
        val bindings = DbBindingStore(db.database, db.clock)
        val actMgr = ActivityManager(activities, bindings)
        val orderMgr = OrderManager(activities, orders, bindings)
        val taskMgr = TaskManager(orders, tasks, bindings)

        assertEquals(allowed(), actMgr.create(activity("root")))
        val order = Order(
            id = OrderId("o1"), activityId = ActivityId("root"), parentId = null,
            title = "o1", description = "", acceptanceCriteria = emptyList(),
            domainBindPerms = setOf(DomainBindPerm(setOf(read, write))),
            scopedBindPerms = setOf(ScopedBindPerm(setOf(read))),
            revision = 0, status = OrderStatus.OPEN,
        )
        assertEquals(allowed(), orderMgr.createTopLevel(activities.get(ActivityId("root"))!!, order))
        val task = Task(
            id = TaskId("t1"), orderId = OrderId("o1"), parentId = null,
            title = "t1", description = "", execPerms = setOf(read), revision = 0, status = TaskStatus.PENDING,
        )
        assertEquals(allowed(), taskMgr.create(order, task))

        val orderBinds = bindings.byTarget(EntityRef.Order(OrderId("o1")))
        assertEquals(2, orderBinds.size, "domain and scoped assignments are recorded")
        assertEquals(
            setOf(BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN, BindAssignment.ACTIVITY_TO_OWN_ORDER_SCOPED),
            orderBinds.map { it.assignment }.toSet(),
        )
        val taskBinds = bindings.byTarget(EntityRef.Task(TaskId("t1")))
        assertEquals(1, taskBinds.size)
        assertEquals(BindAssignment.ORDER_TO_OWN_TASK_EXEC, taskBinds[0].assignment)
        assertEquals(setOf(read), taskBinds[0].perms)
    }

    @Test
    fun `manager flow works on durable stores with revision cas`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        val orders = DbOrderStore(db.database, db.clock)
        val tasks = DbTaskStore(db.database, db.clock)
        val actMgr = ActivityManager(activities)
        val orderMgr = OrderManager(activities, orders)
        val taskMgr = TaskManager(orders, tasks)

        assertEquals(allowed(), actMgr.create(activity("root")))
        assertEquals(allowed(), actMgr.create(activity("child", parent = "root")))
        val order = Order(
            id = OrderId("o1"), activityId = ActivityId("root"), parentId = null,
            title = "o1", description = "", acceptanceCriteria = listOf("done"),
            domainBindPerms = setOf(DomainBindPerm(setOf(read, write))),
            scopedBindPerms = setOf(ScopedBindPerm(setOf(read))),
            revision = 0, status = OrderStatus.OPEN,
        )
        assertEquals(allowed(), orderMgr.createTopLevel(activity("root"), order))
        val task = Task(
            id = TaskId("t1"), orderId = OrderId("o1"), parentId = null,
            title = "t1", description = "", execPerms = setOf(read), revision = 0, status = TaskStatus.PENDING,
        )
        assertEquals(allowed(), taskMgr.create(order, task))
        assertEquals(listOf(task), tasks.ofOrder(OrderId("o1")))

        assertEquals(
            allowed(),
            actMgr.updateChild(ActivityId("root"), activity("child", parent = "root").copy(name = "renamed"), expectedRevision = 0),
        )
        assertEquals(1, activities.get(ActivityId("child"))?.revision)
        assertEquals("renamed", activities.get(ActivityId("child"))?.name)
    }

    @Test
    fun `message and modification round trip`() = TestDb().use { db ->
        val messages = MessageService(DbMessageStore(db.database, db.clock))
        val msg = Message(
            id = MessageId("m1"),
            sender = EntityRef.Activity(ActivityId("a1")),
            recipient = EntityRef.Order(OrderId("o1")),
            type = MessageType.REPORT,
            content = "done",
            conversationId = ConversationId("c1"),
            replyToId = null,
            createdAt = Instant.parse("2026-12-08T00:00:00Z"),
        )
        assertEquals(allowed(), messages.send(msg, MessageRelation(senderIsOwnerActivity = true)))
        assertEquals(listOf(msg), messages.forRecipient(EntityRef.Order(OrderId("o1"))))

        val mods = ModificationManager(DbModificationStore(db.database, db.clock))
        val req = mods.request(
            target = EntityRef.Order(OrderId("o1")),
            requester = EntityRef.Order(OrderId("o1")),
            approver = EntityRef.Activity(ActivityId("a1")),
            expectedRevision = 0,
            modification = Modification(ModificationKind.UPDATE, "title", "new"),
            reason = "fix",
        )
        assertEquals(allowed(), mods.decide(req.id, EntityRef.Activity(ActivityId("a1")), approved = true))
        assertEquals(allowed(), mods.markApplied(req.id, currentRevision = 0))
        assertEquals(
            refused(net.kigawa.kivra.core.hierarchy.Refusal.WRONG_STATUS),
            mods.markApplied(req.id, currentRevision = 0),
        )
    }

    @Test
    fun `durable message reads follow creation order`() = TestDb().use { db ->
        val store = DbMessageStore(db.database, db.clock)
        val t0 = Instant.parse("2026-12-10T00:00:00Z")
        fun message(id: String, at: Instant) = Message(
            id = MessageId(id),
            sender = EntityRef.Activity(ActivityId("a1")),
            recipient = EntityRef.Order(OrderId("o1")),
            type = MessageType.REPORT,
            content = id,
            conversationId = ConversationId("c1"),
            replyToId = null,
            createdAt = at,
        )
        // 投入順を崩しても (createdAt, id) 順で返る (InMemory と同じ契約)
        store.put(message("m2", t0.plusSeconds(1)))
        store.put(message("m0b", t0))
        store.put(message("m1", t0))
        store.put(message("m0a", t0))

        val toOrder = EntityRef.Order(OrderId("o1"))
        assertEquals(
            listOf("m0a", "m0b", "m1", "m2"),
            store.forRecipient(toOrder).map { it.id.value },
        )
        assertEquals(
            listOf("m0a", "m0b", "m1", "m2"),
            store.conversation(ConversationId("c1")).map { it.id.value },
        )
        assertEquals(message("m1", t0), store.get(MessageId("m1")))
    }

    @Test
    fun `durable duplicate send is refused and pending redelivers`() = TestDb().use { db ->
        val messages = MessageService(
            DbMessageStore(db.database, db.clock),
            DbMessageDeliveryStore(db.database, db.clock),
        )
        val toOrder = EntityRef.Order(OrderId("o1"))
        fun message(id: String) = Message(
            id = MessageId(id),
            sender = EntityRef.Activity(ActivityId("a1")),
            recipient = toOrder,
            type = MessageType.REPORT,
            content = id,
            conversationId = ConversationId("c1"),
            replyToId = null,
            createdAt = Instant.parse("2026-12-10T00:00:00Z"),
        )
        assertEquals(allowed(), messages.send(message("m1"), MessageRelation(senderIsOwnerActivity = true)))
        assertEquals(
            refused(net.kigawa.kivra.core.hierarchy.Refusal.ALREADY_EXISTS),
            messages.send(message("m1"), MessageRelation(senderIsOwnerActivity = true)),
        )
        assertEquals(listOf("m1"), messages.forRecipient(toOrder).map { it.id.value })
        assertEquals(listOf("m1"), messages.pendingFor(toOrder).map { it.id.value })
        assertEquals(allowed(), messages.redeliver(MessageId("m1")))
        assertEquals(allowed(), messages.acknowledge(MessageId("m1")))
        assertEquals(emptyList(), messages.pendingFor(toOrder).map { it.id.value })
        assertEquals(
            refused(net.kigawa.kivra.core.hierarchy.Refusal.WRONG_STATUS),
            messages.redeliver(MessageId("m1")),
        )
    }

    @Test
    fun `binding record and revoke cascade on durable store`() = TestDb().use { db ->
        val bindings = DbBindingStore(db.database, db.clock)
        val mgr = net.kigawa.kivra.core.hierarchy.PermissionManager(bindings)
        val a = EntityRef.Activity(ActivityId("a"))
        val b = EntityRef.Activity(ActivityId("b"))
        val c = EntityRef.Activity(ActivityId("c"))
        val granter = object : net.kigawa.kivra.core.hierarchy.BindPermHolder {
            override val domainBindPerms = setOf(DomainBindPerm(setOf(read, write)))
            override val scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write)))
        }

        assertEquals(
            allowed(),
            mgr.grant(granter, a, b, net.kigawa.kivra.core.hierarchy.BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read, write)),
        )
        assertEquals(
            allowed(),
            mgr.grant(granter, b, c, net.kigawa.kivra.core.hierarchy.BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read)),
        )
        assertEquals(2, mgr.revoke(a, b))
        assertEquals(emptyList(), mgr.bindingsFor(b))
        assertEquals(emptyList(), mgr.bindingsFor(c))
    }

    @Test
    fun `revocation service strips perms on the durable store`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        val orders = DbOrderStore(db.database, db.clock)
        val tasks = DbTaskStore(db.database, db.clock)
        val permissions = net.kigawa.kivra.core.hierarchy.PermissionManager(DbBindingStore(db.database, db.clock))
        val service = net.kigawa.kivra.core.hierarchy.RevocationService(permissions, activities, orders, tasks)
        val activityManager = net.kigawa.kivra.core.hierarchy.ActivityManager(activities)
        val a = EntityRef.Activity(ActivityId("a"))
        val b = EntityRef.Activity(ActivityId("b"))
        val granter = object : net.kigawa.kivra.core.hierarchy.BindPermHolder {
            override val domainBindPerms = setOf(DomainBindPerm(setOf(read, write)))
            override val scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write)))
        }
        assertEquals(allowed(), activityManager.create(activity("a")))
        assertEquals(allowed(), activityManager.create(activity("b", parent = "a")))
        assertEquals(
            allowed(),
            permissions.grant(granter, a, b, net.kigawa.kivra.core.hierarchy.BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read, write)),
        )

        val result = service.revoke(a, b)
        assertEquals(1, result.revoked.size)
        assertEquals(listOf(b), result.stripped)
        val stripped = activities.get(ActivityId("b"))!!
        assertEquals(emptySet(), stripped.domainBindPerms, "revoked perms are removed")
        assertEquals(emptySet(), stripped.scopedBindPerms, "emptied bind entries are pruned")
        assertEquals(1, stripped.revision)
    }

    @Test
    fun `task runs and artifacts round trip through the manager`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        val orders = DbOrderStore(db.database, db.clock)
        val tasks = DbTaskStore(db.database, db.clock)
        val taskMgr = net.kigawa.kivra.core.hierarchy.TaskManager(orders, tasks)
        val mgr = net.kigawa.kivra.core.hierarchy.TaskRunManager(
            tasks,
            DbTaskRunStore(db.database, db.clock),
            DbArtifactStore(db.database),
        )
        assertEquals(
            allowed(),
            net.kigawa.kivra.core.hierarchy.ActivityManager(activities).create(
                Activity(
                    id = ActivityId("a"), parentId = null, type = ActivityType.AI, name = "a", description = "",
                    operation = OperationDefinition(kind = "noop"),
                    domainBindPerms = setOf(DomainBindPerm(setOf(read, write))),
                    scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write))),
                    revision = 0, status = ActivityStatus.ACTIVE,
                ),
            ),
        )
        val order = Order(
            id = OrderId("o1"), activityId = ActivityId("a"), parentId = null,
            title = "o1", description = "", acceptanceCriteria = emptyList(),
            domainBindPerms = setOf(DomainBindPerm(setOf(read, write))),
            scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write))),
            revision = 0, status = OrderStatus.OPEN,
        )
        assertEquals(
            allowed(),
            net.kigawa.kivra.core.hierarchy.OrderManager(activities, orders).createTopLevel(
                activities.get(ActivityId("a"))!!, order,
            ),
        )
        val task = Task(
            id = TaskId("t1"), orderId = OrderId("o1"), parentId = null,
            title = "t1", description = "", execPerms = setOf(read), revision = 0, status = TaskStatus.PENDING,
        )
        assertEquals(allowed(), taskMgr.create(order, task))
        val run = mgr.start(TaskId("t1"))!!
        assertEquals(net.kigawa.kivra.core.hierarchy.TaskRunStatus.RUNNING, mgr.get(run.id)?.status)
        val artifact = mgr.attachArtifact(run.id, "out.log")!!
        val stored = mgr.artifactsOf(run.id).single()
        assertEquals(artifact.id, stored.id)
        assertEquals(artifact.taskRunId, stored.taskRunId)
        assertEquals("out.log", stored.name)
        val driftNanos = kotlin.math.abs(
            java.time.Duration.between(artifact.createdAt, stored.createdAt).toNanos(),
        )
        assertTrue(driftNanos <= 1_000, "DATETIME(6) keeps micro precision (H2 rounds, the app truncates)")
        assertEquals(allowed(), mgr.finish(run.id, net.kigawa.kivra.core.hierarchy.TaskRunStatus.SUCCEEDED))
        assertEquals(
            net.kigawa.kivra.core.hierarchy.TaskRunStatus.SUCCEEDED,
            mgr.get(run.id)?.status,
            "finish persists",
        )
        assertEquals(
            refused(net.kigawa.kivra.core.hierarchy.Refusal.WRONG_STATUS),
            mgr.finish(run.id, net.kigawa.kivra.core.hierarchy.TaskRunStatus.FAILED),
        )
    }

    @Test
    fun `dependencies persist and message deliveries track`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        val orders = DbOrderStore(db.database, db.clock)
        val tasks = DbTaskStore(db.database, db.clock)
        val orderSvc = net.kigawa.kivra.core.hierarchy.DependencyService(
            orders, tasks,
            DbOrderDependencyStore(db.database, db.clock),
            DbTaskDependencyStore(db.database, db.clock),
        )
        assertEquals(allowed(), net.kigawa.kivra.core.hierarchy.ActivityManager(activities).create(activity("a")))
        val order = Order(
            id = OrderId("o1"), activityId = ActivityId("a"), parentId = null,
            title = "o1", description = "", acceptanceCriteria = emptyList(),
            domainBindPerms = setOf(DomainBindPerm(setOf(read, write))),
            scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write))),
            revision = 0, status = OrderStatus.OPEN,
        )
        assertEquals(
            allowed(),
            net.kigawa.kivra.core.hierarchy.OrderManager(activities, orders).createTopLevel(
                activities.get(ActivityId("a"))!!, order,
            ),
        )
        val order2 = order.copy(id = OrderId("o2"), title = "o2")
        assertEquals(
            allowed(),
            net.kigawa.kivra.core.hierarchy.OrderManager(activities, orders).createTopLevel(
                activities.get(ActivityId("a"))!!, order2,
            ),
        )
        assertEquals(allowed(), orderSvc.addOrderDependency(OrderId("o1"), OrderId("o2")))
        assertEquals(listOf(OrderId("o2")), orderSvc.orderDependenciesOf(OrderId("o1")))
        assertEquals(listOf(OrderId("o1")), orderSvc.orderDependentsOf(OrderId("o2")))
        assertEquals(
            refused(net.kigawa.kivra.core.hierarchy.Refusal.ALREADY_EXISTS),
            orderSvc.addOrderDependency(OrderId("o1"), OrderId("o2")),
            "duplicate edges conflict at the store too",
        )

        val messages = net.kigawa.kivra.core.hierarchy.MessageService(
            DbMessageStore(db.database, db.clock),
            DbMessageDeliveryStore(db.database, db.clock),
        )
        val msg = Message(
            id = MessageId("m1"),
            sender = EntityRef.Activity(ActivityId("a")),
            recipient = EntityRef.Activity(ActivityId("b")),
            type = MessageType.NOTIFY,
            content = "self",
            conversationId = ConversationId("c1"),
            replyToId = null,
            createdAt = java.time.Instant.parse("2026-12-08T00:00:00Z"),
        )
        assertEquals(allowed(), messages.send(msg, net.kigawa.kivra.core.hierarchy.MessageRelation()))
        assertEquals(
            net.kigawa.kivra.core.hierarchy.DeliveryStatus.QUEUED,
            messages.deliveryOf(MessageId("m1"))?.status,
        )
        assertEquals(allowed(), messages.acknowledge(MessageId("m1")))
        assertEquals(
            net.kigawa.kivra.core.hierarchy.DeliveryStatus.DELIVERED,
            messages.deliveryOf(MessageId("m1"))?.status,
        )

        val mods = net.kigawa.kivra.core.hierarchy.ModificationManager(
            DbModificationStore(db.database, db.clock),
            DbModificationRevisionStore(db.database, db.clock),
        )
        val req = mods.request(
            target = EntityRef.Activity(ActivityId("a")),
            requester = EntityRef.Activity(ActivityId("a")),
            approver = EntityRef.Activity(ActivityId("a")),
            expectedRevision = 0,
            modification = Modification(
                net.kigawa.kivra.core.hierarchy.ModificationKind.UPDATE, "description", "x",
            ),
            reason = "fix",
        )
        assertEquals(allowed(), mods.decide(req.id, EntityRef.Activity(ActivityId("a")), approved = true))
        assertEquals(allowed(), mods.markApplied(req.id, 0))
        val history = mods.historyOf(req.id)
        assertEquals(2, history.size)
        assertEquals(listOf(0L, 1L), history.map { it.seq })
    }
}
