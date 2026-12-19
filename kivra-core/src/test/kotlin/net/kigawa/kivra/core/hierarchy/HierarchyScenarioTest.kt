package net.kigawa.kivra.core.hierarchy

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 基本設計仕様 §10 の動作例をなぞる受入テスト (exkes 実行は除く):
 * AI Activity が問題を発見し、調査 Order → 調査 Task → 報告 → 修正 Order →
 * 設計・実装 Task → 権限内での実装 → 完了、の全工程を Manager 層で通す。
 */
class HierarchyScenarioTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))

    private fun activity(id: String, parent: String? = null) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "reactive"),
        domainBindPerms = setOf(DomainBindPerm(setOf(read, write))),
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
        acceptanceCriteria = listOf("done"),
        domainBindPerms = setOf(DomainBindPerm(setOf(read, write))),
        scopedBindPerms = setOf(ScopedBindPerm(setOf(read, write))),
        revision = 0,
        status = OrderStatus.OPEN,
    )

    private fun message(from: EntityRef, to: EntityRef, content: String) = Message(
        id = MessageId("${(from.hashCode() xor to.hashCode())}"),
        sender = from,
        recipient = to,
        type = MessageType.REPORT,
        content = content,
        conversationId = ConversationId("scenario"),
        replyToId = null,
        createdAt = Instant.parse("2026-12-08T00:00:00Z"),
    )

    @Test
    fun `section 10 flow from investigation to fix`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val actMgr = ActivityManager(activities)
        val orderMgr = OrderManager(activities, orders)
        val taskMgr = TaskManager(orders, tasks)
        val messages = MessageService(InMemoryMessageStore())
        val mods = ModificationManager(InMemoryModificationStore())

        // 1-2. Activity が調査 Order を作成し Bind を割り当てる
        assertEquals(allowed(), actMgr.create(activity("root")))
        assertEquals(allowed(), actMgr.create(activity("kivra-dev", parent = "root")))
        val dev = activity("kivra-dev", parent = "root")
        assertEquals(allowed(), orderMgr.createTopLevel(dev, order("investigate", "kivra-dev")))
        val investigation = order("investigate", "kivra-dev")

        // 3-4. Order が調査 Task を作成し Exec を割り当てる
        val survey = Task(
            id = TaskId("survey"), orderId = OrderId("investigate"), parentId = null,
            title = "survey", description = "", execPerms = setOf(read), revision = 0, status = TaskStatus.PENDING,
        )
        assertEquals(allowed(), taskMgr.create(investigation, survey))

        // 5-6. Task が親 Order へ、Order が Activity へ報告する
        val surveyRef = EntityRef.Task(TaskId("survey"))
        val invRef = EntityRef.Order(OrderId("investigate"))
        val devRef = EntityRef.Activity(ActivityId("kivra-dev"))
        val surveyTask = taskMgr.get(TaskId("survey"))!!
        val surveyRelation = resolveMessageRelation(surveyRef, invRef, activities, orders, tasks)
        assertNotNull(surveyRelation)
        assertEquals(
            allowed(),
            messages.send(message(surveyRef, invRef, "issue found"), surveyRelation),
        )
        val invRelation = resolveMessageRelation(invRef, devRef, activities, orders, tasks)
        assertNotNull(invRelation)
        assertEquals(
            allowed(),
            messages.send(
                message(invRef, devRef, "analysis complete"),
                invRelation,
            ),
        )

        // 7-8. Activity が修正 Order を作成し、Order が実装 Task を作成する
        assertEquals(allowed(), orderMgr.createTopLevel(dev, order("fix", "kivra-dev")))
        val fix = order("fix", "kivra-dev")
        val impl = Task(
            id = TaskId("impl"), orderId = OrderId("fix"), parentId = null,
            title = "impl", description = "", execPerms = setOf(read, write), revision = 0, status = TaskStatus.PENDING,
        )
        assertEquals(allowed(), taskMgr.create(fix, impl))

        // 範囲外の Exec は割り当てられない
        val evil = impl.copy(id = TaskId("evil"), execPerms = setOf(ExecPerm(ResourceRef("other"), setOf("read"))))
        assertEquals(
            refused(Refusal.EXCEEDS_HELD_PERMS),
            taskMgr.create(fix, evil),
            "a task cannot touch what the order was not granted",
        )

        // 9-10. Task が実行・完了し、成果物を残す
        val runs = TaskRunManager(tasks, InMemoryTaskRunStore(), InMemoryArtifactStore())
        val run = assertNotNull(runs.start(TaskId("impl")))
        assertEquals(allowed(), runs.finish(run.id, TaskRunStatus.SUCCEEDED))
        assertNotNull(runs.attachArtifact(run.id, "fix.patch"))

        // 自己改変: Activity の説明更新は親の承認と適用を経る
        val req = mods.request(
            target = devRef,
            requester = devRef,
            approver = EntityRef.Activity(ActivityId("root")),
            expectedRevision = 0,
            modification = Modification(ModificationKind.UPDATE, "description", "manages kivra dev"),
            reason = "clarify",
        )
        assertEquals(allowed(), mods.decide(req.id, EntityRef.Activity(ActivityId("root")), approved = true))
        val applier = ModificationApplier(activities, orders, mods, tasks)
        assertEquals(allowed(), applier.apply(req.id))
        assertEquals("manages kivra dev", activities.get(ActivityId("kivra-dev"))?.description)

        // 分割提案: 子 Order を CREATE_CHILD で作る (2026-12-19 確定。親の承認を経る)。
        // activityId / parentId は要求に含めず、対象の Order から導出す。
        val splitReq = mods.request(
            target = invRef,
            requester = invRef,
            approver = devRef,
            expectedRevision = 0,
            modification = Modification(ModificationKind.CREATE_CHILD, "", """{"title":"survey-part-2"}"""),
            reason = "split the investigation",
        )
        assertEquals(allowed(), mods.decide(splitReq.id, devRef, approved = true))
        assertEquals(allowed(), applier.apply(splitReq.id))
        val splitChildren = orders.childrenOf(OrderId("investigate"))
        assertEquals(1, splitChildren.size)
        assertEquals("survey-part-2", splitChildren[0].title)
        assertEquals(ActivityId("kivra-dev"), splitChildren[0].activityId, "the activity comes from the parent order")
        assertEquals(OrderId("investigate"), splitChildren[0].parentId)
        assertEquals(1, orders.get(OrderId("investigate"))?.revision, "the parent order revision advances")

        assertTrue(messages.forRecipient(invRef).isNotEmpty())
        assertTrue(messages.forRecipient(devRef).isNotEmpty())
    }
}
