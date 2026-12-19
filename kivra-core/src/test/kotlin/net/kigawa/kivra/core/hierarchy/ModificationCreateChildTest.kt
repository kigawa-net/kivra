package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 基本設計仕様 §8: 承認済み CREATE_CHILD 改変の適用 (2026-12-19 確定)。
 *
 * 子定義は newValue の JSON。親 ID 系 (parentId / activityId / orderId) は要求に含めず、
 * 改変対象からサーバー側で導出す。親種別ごとの固定スキーマ、未知キーは拒否。
 * 子の生成と検証は通常の作成処理と共通化する (子 Task の Exec 付与は Order)。
 */
class ModificationCreateChildTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))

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

    private fun Env.createChildRequest(
        target: EntityRef,
        payload: String,
        expectedRevision: Long = 0,
        targetPath: String = "",
    ) = mods.request(
        target = target,
        requester = target,
        approver = target,
        expectedRevision = expectedRevision,
        modification = Modification(ModificationKind.CREATE_CHILD, targetPath, payload),
        reason = "grow",
    )

    private fun Env.approve(id: ModificationRequestId, approver: EntityRef) {
        assertEquals(allowed(), mods.decide(id, approver, approved = true))
    }

    @Test
    fun `activity child is created from a json payload with a derived parent id`() {
        val e = Env()
        e.activities.put(activity("root"))

        val req = e.createChildRequest(
            EntityRef.Activity(ActivityId("root")),
            """{"name":"sub","type":"AI","description":"child","operationKind":"noop"}""",
        )
        e.approve(req.id, EntityRef.Activity(ActivityId("root")))
        assertEquals(allowed(), e.applier.apply(req.id))

        val children = e.activities.childrenOf(ActivityId("root"))
        assertEquals(1, children.size)
        val child = children[0]
        assertEquals("sub", child.name)
        assertEquals("child", child.description)
        assertEquals(ActivityType.AI, child.type)
        assertEquals("noop", child.operation.kind)
        // parentId / projectId は改変対象から導出する (要求には含めない)
        assertEquals(ActivityId("root"), child.parentId)
        assertEquals(null, child.projectId)
        assertEquals(0, child.revision)
        // 適用後は改変対象 (親) の revision を進める
        assertEquals(1, e.activities.get(ActivityId("root"))?.revision)
        assertEquals(ModificationStatus.APPLIED, e.mods.get(req.id)?.status)
        assertEquals(refused(Refusal.WRONG_STATUS), e.applier.apply(req.id), "no double apply")
    }

    @Test
    fun `unknown keys, missing fields and malformed payloads are refused`() {
        val e = Env()
        e.activities.put(activity("root"))
        val target = EntityRef.Activity(ActivityId("root"))

        fun refusedApply(payload: String, targetPath: String = "") {
            val req = e.createChildRequest(target, payload, targetPath = targetPath)
            e.approve(req.id, target)
            assertEquals(refused(Refusal.INVALID_MODIFICATION), e.applier.apply(req.id), payload)
            assertEquals(ModificationStatus.APPROVED, e.mods.get(req.id)?.status, "a refused apply changes nothing")
        }

        // 未知キー・必須の欠落・不正な値・非 JSON はいずれも拒否する
        refusedApply("""{"name":"sub","type":"AI","bogus":1}""")
        refusedApply("""{"name":"sub"}""")
        refusedApply("""{"name":"sub","type":"NOPE"}""")
        refusedApply("""{"name":" ","type":"AI"}""")
        refusedApply("""not json""")
        refusedApply("""{"name":"sub","type":"AI","operationKind":5}""")
        // targetPath は CREATE_CHILD では使わない (親種別の固定スキーマ)
        refusedApply("""{"name":"sub","type":"AI"}""", targetPath = "name")

        assertEquals(0, e.activities.childrenOf(ActivityId("root")).size, "no child was created")
        assertEquals(0, e.activities.get(ActivityId("root"))?.revision, "the parent is untouched")
    }

    @Test
    fun `order child inherits the activity from the parent order`() {
        val e = Env()
        e.activities.put(activity("root"))
        e.orders.put(order("o", "root"))

        val req = e.createChildRequest(EntityRef.Order(OrderId("o")), """{"title":"sub"}""")
        e.approve(req.id, EntityRef.Order(OrderId("o")))
        assertEquals(allowed(), e.applier.apply(req.id))

        val children = e.orders.childrenOf(OrderId("o"))
        assertEquals(1, children.size)
        assertEquals("sub", children[0].title)
        // activityId / parentId は親 Order から導出する
        assertEquals(ActivityId("root"), children[0].activityId)
        assertEquals(OrderId("o"), children[0].parentId)
        assertEquals(OrderStatus.OPEN, children[0].status)
        assertEquals(1, e.orders.get(OrderId("o"))?.revision)
        assertEquals(ModificationStatus.APPLIED, e.mods.get(req.id)?.status)
    }

    @Test
    fun `task child exec is granted by the order and stays within its domain`() {
        val e = Env()
        e.activities.put(activity("root"))
        e.orders.put(order("o", "root", domain = setOf(DomainBindPerm(setOf(read, write)))))
        e.taskMgr.create(e.orders.get(OrderId("o"))!!, task("t", "o"))

        val target = EntityRef.Task(TaskId("t"))
        val ok = e.createChildRequest(
            target,
            """{"title":"sub","execPerms":[{"resource":"repo","actions":["write"]}]}""",
        )
        e.approve(ok.id, target)
        assertEquals(allowed(), e.applier.apply(ok.id))

        val children = e.tasks.childrenOf(TaskId("t"))
        assertEquals(1, children.size)
        assertEquals("sub", children[0].title)
        assertEquals(setOf(write), children[0].execPerms)
        // orderId / parentId は親 Task から導出する
        assertEquals(OrderId("o"), children[0].orderId)
        assertEquals(TaskId("t"), children[0].parentId)
        // Exec の付与者は Order (2026-12-19: TASK_TO_CHILD_EXEC 廃止)
        val recorded = e.bindings.byTarget(EntityRef.Task(children[0].id))
        assertEquals(1, recorded.size)
        assertEquals(BindAssignment.ORDER_TO_OWN_TASK_EXEC, recorded[0].assignment)
        assertEquals(EntityRef.Order(OrderId("o")), recorded[0].granter)
        assertEquals(setOf(write), recorded[0].perms)
        assertEquals(1, e.tasks.get(TaskId("t"))?.revision, "the parent task revision advances")

        // Order の Domain 範囲外の Exec は通常の作成と同じく拒否され、何も書かない。
        val over = e.createChildRequest(
            target,
            """{"title":"over","execPerms":[{"resource":"repo","actions":["delete"]}]}""",
            expectedRevision = 1,
        )
        e.approve(over.id, target)
        assertEquals(refused(Refusal.EXCEEDS_HELD_PERMS), e.applier.apply(over.id))
        assertEquals(1, e.tasks.childrenOf(TaskId("t")).size, "no second child")
        assertEquals(ModificationStatus.APPROVED, e.mods.get(over.id)?.status)
    }

    @Test
    fun `stale revisions and unapproved requests are refused`() {
        val e = Env()
        e.activities.put(activity("root"))
        val target = EntityRef.Activity(ActivityId("root"))

        val pending = e.createChildRequest(target, """{"name":"sub","type":"AI"}""")
        assertEquals(refused(Refusal.WRONG_STATUS), e.applier.apply(pending.id))

        val stale = e.createChildRequest(target, """{"name":"sub","type":"AI"}""", expectedRevision = 9)
        e.approve(stale.id, target)
        assertEquals(refused(Refusal.REVISION_MISMATCH), e.applier.apply(stale.id))

        assertEquals(0, e.activities.childrenOf(ActivityId("root")).size)
        assertEquals(ModificationStatus.APPROVED, e.mods.get(stale.id)?.status)
        assertEquals(0, e.activities.get(ActivityId("root"))?.revision)
    }
}
