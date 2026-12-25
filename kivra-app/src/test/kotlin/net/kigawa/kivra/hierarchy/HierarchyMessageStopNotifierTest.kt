package net.kigawa.kivra.hierarchy

import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.InMemoryActivityStore
import net.kigawa.kivra.core.hierarchy.InMemoryMessageDeliveryStore
import net.kigawa.kivra.core.hierarchy.InMemoryMessageStore
import net.kigawa.kivra.core.hierarchy.InMemoryOrderStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskStore
import net.kigawa.kivra.core.hierarchy.MessageService
import net.kigawa.kivra.core.hierarchy.MessageType
import net.kigawa.kivra.core.hierarchy.Order
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.OrderStatus
import net.kigawa.kivra.core.hierarchy.RunStopNotifier
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.hierarchy.Task
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskRun
import net.kigawa.kivra.core.hierarchy.TaskRunId
import net.kigawa.kivra.core.hierarchy.TaskRunStatus
import net.kigawa.kivra.core.hierarchy.TaskStatus

/**
 * 停止失敗の通知の hierarchy Message 転送 (docs/design/18「exkes 停止連携 (port)」)。
 * 通知の sender はその Task、recipient は親 Task (子 Task) か所属 Order (直下 Task)。
 * 送れない関係のときは記録せず、既定のログ通知だけを行う。
 */
class HierarchyMessageStopNotifierTest {
    private val clock: Clock = Clock.systemUTC()
    private val activities = InMemoryActivityStore()
    private val orders = InMemoryOrderStore()
    private val tasks = InMemoryTaskStore()
    private val messages = MessageService(InMemoryMessageStore(), InMemoryMessageDeliveryStore(), clock)
    private val logged = mutableListOf<String>()
    private val notifier = HierarchyMessageStopNotifier(
        messages = messages,
        activities = activities,
        orders = orders,
        tasks = tasks,
        clock = clock,
        fallback = RunStopNotifier { run, detail -> logged += "${run.id.value} $detail" },
    )

    private fun order(id: String) {
        orders.put(
            Order(
                id = OrderId(id), activityId = ActivityId("a1"), parentId = null,
                title = id, description = "", acceptanceCriteria = emptyList(),
                domainBindPerms = setOf(DomainBindPerm(emptySet())),
                scopedBindPerms = setOf(ScopedBindPerm(emptySet())),
                revision = 0, status = OrderStatus.IN_PROGRESS,
            ),
        )
    }

    private fun task(id: String, orderId: String, parentId: TaskId? = null) {
        tasks.put(
            Task(
                id = TaskId(id), orderId = OrderId(orderId), parentId = parentId,
                title = id, description = "", execPerms = emptySet(),
                revision = 0, status = TaskStatus.RUNNING,
            ),
        )
    }

    private fun run(taskId: String) = TaskRun(
        id = TaskRunId(UUID.randomUUID().toString()),
        taskId = TaskId(taskId),
        status = TaskRunStatus.CANCELLING,
        createdAt = Instant.now(clock),
    )

    @Test
    fun `a stop failure of a direct task notifies its order`() {
        order("o1")
        task("t1", orderId = "o1")
        val r = run("t1")

        notifier.notifyStopFailed(r, "dispatch=REFUSED attempt=3")

        val rows = messages.forRecipient(EntityRef.Order(OrderId("o1")))
        assertEquals(1, rows.size)
        val message = rows.single()
        assertEquals(EntityRef.Task(TaskId("t1")), message.sender)
        assertEquals(EntityRef.Order(OrderId("o1")), message.recipient)
        assertEquals(MessageType.NOTIFY, message.type)
        assertTrue(message.content.contains(r.id.value))
        assertTrue(message.content.contains("REFUSED"))
        assertNotNull(messages.conversation(message.conversationId).firstOrNull { it.id == message.id })
        // 既定のログ通知も残す。
        assertEquals(1, logged.size)
    }

    @Test
    fun `a stop failure of a child task notifies its parent task`() {
        order("o1")
        task("parent", orderId = "o1")
        task("child", orderId = "o1", parentId = TaskId("parent"))
        val r = run("child")

        notifier.notifyStopFailed(r, "confirm=UNKNOWN")

        val rows = messages.forRecipient(EntityRef.Task(TaskId("parent")))
        assertEquals(1, rows.size)
        assertEquals(EntityRef.Task(TaskId("child")), rows.single().sender)
        assertEquals(EntityRef.Task(TaskId("parent")), rows.single().recipient)
    }

    @Test
    fun `an unsolvable recipient records nothing but still logs`() {
        // Order が存在しない (検証不能) のときは Message を残さない。
        task("t-missing-order", orderId = "no-such-order")
        val r = run("t-missing-order")

        notifier.notifyStopFailed(r, "dispatch=RETRY attempt=4")

        assertTrue(messages.forRecipient(EntityRef.Order(OrderId("no-such-order"))).isEmpty())
        assertTrue(messages.forRecipient(EntityRef.Task(TaskId("t-missing-order"))).isEmpty())
        assertEquals(1, logged.size)
    }
}
