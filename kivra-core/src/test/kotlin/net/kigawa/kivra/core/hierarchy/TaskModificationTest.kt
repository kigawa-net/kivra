package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Task の改変権限 (2026-12-09 に確定。Activity/Order と同型)。
 *
 * - 子 Task の改変は親 Task が直接の子に対して可 (CAS 付き)。
 * - Task の自己改変は例外なく親の承認が必要。
 *   承認者は親 Task、トップレベル Task は所属 Order。
 */
class TaskModificationTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))

    private fun activity(id: String, parent: String? = null) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(setOf(read))),
        scopedBindPerms = setOf(ScopedBindPerm(setOf(read))),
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
        domainBindPerms = setOf(DomainBindPerm(setOf(read))),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = OrderStatus.OPEN,
    )

    private fun task(id: String, orderId: String, parent: String? = null, revision: Long = 0) = Task(
        id = TaskId(id),
        orderId = OrderId(orderId),
        parentId = parent?.let { TaskId(it) },
        title = id,
        description = "",
        execPerms = setOf(read),
        revision = revision,
        status = TaskStatus.PENDING,
    )

    private fun stores(): Triple<OrderStore, TaskStore, TaskManager> {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        activities.put(activity("root"))
        activities.put(activity("a", parent = "root"))
        orders.put(order("o", "a"))
        val mgr = TaskManager(orders, tasks)
        assertEquals(allowed(), mgr.create(orders.get(OrderId("o"))!!, task("t", "o")))
        assertEquals(allowed(), mgr.createChild(tasks.get(TaskId("t"))!!, task("c", "o", parent = "t")))
        return Triple(orders, tasks, mgr)
    }

    @Test
    fun `parent task modifies its direct child with cas`() {
        val (_, tasks, mgr) = stores()
        val child = tasks.get(TaskId("c"))!!
        assertEquals(allowed(), mgr.updateChild(TaskId("t"), child.copy(title = "fixed"), expectedRevision = 0))
        assertEquals("fixed", tasks.get(TaskId("c"))?.title)
        assertEquals(1, tasks.get(TaskId("c"))?.revision)

        val stale = tasks.get(TaskId("c"))!!
        assertEquals(
            refused(Refusal.REVISION_MISMATCH),
            mgr.updateChild(TaskId("t"), stale.copy(title = "stale"), expectedRevision = 0),
        )
    }

    @Test
    fun `non parent cannot modify and reparenting is refused`() {
        val (_, tasks, mgr) = stores()
        val child = tasks.get(TaskId("c"))!!
        // 存在しない親・兄弟 Task からの改変は不可
        assertEquals(
            refused(Refusal.NOT_PARENT_CHILD),
            mgr.updateChild(TaskId("c"), child.copy(title = "x"), expectedRevision = 0),
            "a task cannot modify itself as a child",
        )
        assertEquals(
            refused(Refusal.NOT_FOUND),
            mgr.updateChild(TaskId("missing"), child.copy(title = "x"), expectedRevision = 0),
        )
        // 親子の付け替えは不可
        assertEquals(
            refused(Refusal.NOT_PARENT_CHILD),
            mgr.updateChild(TaskId("t"), child.copy(parentId = null), expectedRevision = 0),
        )
        // 所属 Order の変更は不可
        assertEquals(
            refused(Refusal.NOT_PARENT_CHILD),
            mgr.updateChild(TaskId("t"), child.copy(orderId = OrderId("other")), expectedRevision = 0),
        )
    }

    @Test
    fun `task self modification needs parent approval`() {
        val (_, tasks, mgr) = stores()
        val mods = ModificationManager(InMemoryModificationStore())
        val child = tasks.get(TaskId("c"))!!

        // 承認なしの自己改変は不可
        assertEquals(
            refused(Refusal.SELF_MODIFICATION_NEEDS_APPROVAL),
            mgr.updateSelf(child.copy(title = "self"), expectedRevision = 0, approval = null),
        )

        // 親 Task の承認で適用される
        val req = mods.request(
            target = EntityRef.Task(TaskId("c")),
            requester = EntityRef.Task(TaskId("c")),
            approver = EntityRef.Task(TaskId("t")),
            expectedRevision = 0,
            modification = Modification(ModificationKind.UPDATE, "title", "self"),
            reason = "fix",
        )
        assertEquals(allowed(), mods.decide(req.id, EntityRef.Task(TaskId("t")), approved = true))
        assertEquals(
            allowed(),
            mgr.updateSelf(child.copy(title = "self"), expectedRevision = 0, approval = mods.get(req.id)),
        )
        assertEquals("self", tasks.get(TaskId("c"))?.title)
        assertEquals(1, tasks.get(TaskId("c"))?.revision)

        // 承認者以外は決定できない
        val other = mods.request(
            target = EntityRef.Task(TaskId("t")),
            requester = EntityRef.Task(TaskId("t")),
            approver = EntityRef.Order(OrderId("o")),
            expectedRevision = 0,
            modification = Modification(ModificationKind.UPDATE, "title", "hijack"),
            reason = "fix",
        )
        assertEquals(
            refused(Refusal.NOT_APPROVER),
            mods.decide(other.id, EntityRef.Task(TaskId("t")), approved = true),
            "only the resolved approver may decide",
        )
    }

    @Test
    fun `task approver is the parent task or the owning order`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        activities.put(activity("root"))
        activities.put(activity("a", parent = "root"))
        orders.put(order("o", "a"))
        tasks.put(task("t", "o"))
        tasks.put(task("c", "o", parent = "t"))

        assertEquals(
            EntityRef.Order(OrderId("o")),
            resolveRequestApprover(EntityRef.Task(TaskId("t")), activities, orders, tasks),
            "top-level task is approved by its order",
        )
        assertEquals(
            EntityRef.Task(TaskId("t")),
            resolveRequestApprover(EntityRef.Task(TaskId("c")), activities, orders, tasks),
            "child task is approved by its parent task",
        )
        assertNull(resolveRequestApprover(EntityRef.Task(TaskId("missing")), activities, orders, tasks))
    }

    @Test
    fun `child exec stays within the order domain and is granted by the order`() {
        val write = ExecPerm(ResourceRef("repo"), setOf("write"))
        val other = ExecPerm(ResourceRef("other"), setOf("read"))
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val bindings = InMemoryBindingStore()
        activities.put(activity("root"))
        activities.put(activity("a", parent = "root"))
        orders.put(
            order("o", "a").copy(
                domainBindPerms = setOf(DomainBindPerm(setOf(read, write))),
                revision = 0,
            ),
        )
        val mgr = TaskManager(orders, tasks, bindings)
        assertEquals(allowed(), mgr.create(orders.get(OrderId("o"))!!, task("t", "o")))

        // 親 Task の Exec (read のみ) を超えても、Order の Domain 範囲内なら可
        // (2026-12-19: TASK_TO_CHILD_EXEC 廃止。付与者は Order)。
        val beyond = task("beyond", "o", parent = "t").copy(execPerms = setOf(read, write))
        assertEquals(allowed(), mgr.createChild(tasks.get(TaskId("t"))!!, beyond))
        val recorded = bindings.byTarget(EntityRef.Task(TaskId("beyond")))
        assertEquals(1, recorded.size)
        assertEquals(BindAssignment.ORDER_TO_OWN_TASK_EXEC, recorded[0].assignment)
        assertEquals(EntityRef.Order(OrderId("o")), recorded[0].granter)
        assertEquals(setOf(read, write), recorded[0].perms)

        // Order の Domain 範囲外は拒否される
        val over = task("over", "o", parent = "t").copy(execPerms = setOf(read, other))
        assertEquals(
            refused(Refusal.EXCEEDS_HELD_PERMS),
            mgr.createChild(tasks.get(TaskId("t"))!!, over),
        )
        assertNull(tasks.get(TaskId("over")))
        assertTrue(bindings.byTarget(EntityRef.Task(TaskId("over"))).isEmpty())
    }

    @Test
    fun `revocation of the order grant strips only that task`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val bindings = InMemoryBindingStore()
        val permissions = PermissionManager(bindings)
        val mgr = TaskManager(orders, tasks, bindings)
        activities.put(activity("root"))
        activities.put(activity("a", parent = "root"))
        orders.put(order("o", "a"))
        assertEquals(allowed(), mgr.create(orders.get(OrderId("o"))!!, task("t", "o")))
        assertEquals(allowed(), mgr.createChild(tasks.get(TaskId("t"))!!, task("c", "o", parent = "t")))
        val service = RevocationService(permissions, activities, orders, tasks)

        // 子 Task の付与は Order が直接行う (2026-12-19: TASK_TO_CHILD_EXEC 廃止)。
        // 親 Task を経る連鎖は無く、Order->t の失効は t だけに留まる。
        val result = service.revoke(EntityRef.Order(OrderId("o")), EntityRef.Task(TaskId("t")))
        assertEquals(1, result.revoked.size, "only the order->t edge goes")
        assertEquals(listOf(EntityRef.Task(TaskId("t"))), result.stripped)
        assertEquals(emptySet(), tasks.get(TaskId("t"))?.execPerms)
        assertEquals(setOf(read), tasks.get(TaskId("c"))?.execPerms, "the child keeps its own order grant")
        assertEquals(1, tasks.get(TaskId("t"))?.revision)
        assertEquals(0, tasks.get(TaskId("c"))?.revision)
        assertTrue(bindings.byTarget(EntityRef.Task(TaskId("t"))).isEmpty())
        assertEquals(1, bindings.byTarget(EntityRef.Task(TaskId("c"))).size)

        // 子も Order から失効させれば、そちらも消える。
        val second = service.revoke(EntityRef.Order(OrderId("o")), EntityRef.Task(TaskId("c")))
        assertEquals(1, second.revoked.size)
        assertEquals(emptySet(), tasks.get(TaskId("c"))?.execPerms)
    }

    @Test
    fun `revocation requests a stop of running runs of stripped tasks`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val bindings = InMemoryBindingStore()
        val permissions = PermissionManager(bindings)
        val mgr = TaskManager(orders, tasks, bindings)
        val runMgr = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        val service = RevocationService(permissions, activities, orders, tasks, runMgr)
        activities.put(activity("root"))
        activities.put(activity("a", parent = "root"))
        orders.put(order("o", "a"))
        assertEquals(allowed(), mgr.create(orders.get(OrderId("o"))!!, task("t", "o")))
        assertEquals(allowed(), mgr.createChild(tasks.get(TaskId("t"))!!, task("c", "o", parent = "t")))

        val runningParent = assertNotNull(runMgr.start(TaskId("t")))
        val runningChild = assertNotNull(runMgr.start(TaskId("c")))
        val doneChild = assertNotNull(runMgr.start(TaskId("c")))
        assertEquals(allowed(), runMgr.finish(doneChild.id, TaskRunStatus.SUCCEEDED))

        // Order->t の失効は t だけを剥がす (子は Order からの直接付与)。
        val result = service.revoke(EntityRef.Order(OrderId("o")), EntityRef.Task(TaskId("t")))
        assertEquals(1, result.revoked.size)
        assertEquals(setOf(runningParent.id), result.stoppedRuns.toSet())
        // 停止要求のみ。停止完了 (CANCELLED) は exkes の停止確認後 (2026-12-19)。
        assertEquals(TaskRunStatus.CANCELLING, runMgr.get(runningParent.id)?.status)
        assertEquals(TaskRunStatus.RUNNING, runMgr.get(runningChild.id)?.status, "the child keeps its grant")
        assertEquals(TaskRunStatus.SUCCEEDED, runMgr.get(doneChild.id)?.status, "finished runs are untouched")

        // exkes の停止確認が来れば CANCELLED に確定する。
        assertEquals(allowed(), runMgr.finish(runningParent.id, TaskRunStatus.CANCELLED))
        assertEquals(TaskRunStatus.CANCELLED, runMgr.get(runningParent.id)?.status)

        // 子の付与も失効すれば、子の実行中 Run も停止要求される。
        val second = service.revoke(EntityRef.Order(OrderId("o")), EntityRef.Task(TaskId("c")))
        assertEquals(setOf(runningChild.id), second.stoppedRuns.toSet())
        assertEquals(TaskRunStatus.CANCELLING, runMgr.get(runningChild.id)?.status)
    }

    @Test
    fun `no strip means no cancel`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val runMgr = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        val service = RevocationService(PermissionManager(InMemoryBindingStore()), activities, orders, tasks, runMgr)
        activities.put(activity("root"))
        activities.put(activity("a", parent = "root"))
        orders.put(order("o", "a"))
        tasks.put(task("t", "o"))

        val result = service.revoke(EntityRef.Order(OrderId("o")), EntityRef.Task(TaskId("t")))
        assertTrue(result.revoked.isEmpty(), "nothing was recorded, nothing is revoked")
        assertTrue(result.stoppedRuns.isEmpty())
        assertTrue(runMgr.runsOf(TaskId("t")).isEmpty())
    }

    @Test
    fun `a task is never a granter so a task-to-task revoke changes nothing`() {
        // 2026-12-19: TASK_TO_CHILD_EXEC 廃止。Task は付与者にならないため、
        // Task -> Task の辺は存在せず、失効も何も消えない (fail-closed: 何も書かない)。
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val bindings = InMemoryBindingStore()
        val permissions = PermissionManager(bindings)
        val mgr = TaskManager(orders, tasks, bindings)
        activities.put(activity("root"))
        activities.put(activity("a", parent = "root"))
        orders.put(order("o", "a"))
        assertEquals(allowed(), mgr.create(orders.get(OrderId("o"))!!, task("t", "o")))
        assertEquals(allowed(), mgr.createChild(tasks.get(TaskId("t"))!!, task("c", "o", parent = "t")))
        val service = RevocationService(permissions, activities, orders, tasks)

        val result = service.revoke(EntityRef.Task(TaskId("t")), EntityRef.Task(TaskId("c")))
        assertTrue(result.revoked.isEmpty(), "no edge has a task as its granter")
        assertTrue(result.stripped.isEmpty())
        assertEquals(setOf(read), tasks.get(TaskId("t"))?.execPerms, "the parent keeps its own grant")
        assertEquals(0, tasks.get(TaskId("t"))?.revision)
        assertEquals(setOf(read), tasks.get(TaskId("c"))?.execPerms, "the child keeps its order grant")
    }

    @Test
    fun `revocation strips task perms and advances revision`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val permissions = PermissionManager(InMemoryBindingStore())
        activities.put(activity("root"))
        activities.put(activity("a", parent = "root"))
        orders.put(order("o", "a"))
        tasks.put(task("t", "o"))
        val service = RevocationService(permissions, activities, orders, tasks)

        assertEquals(
            allowed(),
            permissions.grant(
                order("o", "a"), EntityRef.Order(OrderId("o")), EntityRef.Task(TaskId("t")),
                BindAssignment.ORDER_TO_OWN_TASK_EXEC, setOf(read),
            ),
        )
        val result = service.revoke(EntityRef.Order(OrderId("o")), EntityRef.Task(TaskId("t")))
        assertEquals(1, result.revoked.size)
        assertEquals(emptySet(), tasks.get(TaskId("t"))?.execPerms)
        assertEquals(1, tasks.get(TaskId("t"))?.revision)
    }
}
