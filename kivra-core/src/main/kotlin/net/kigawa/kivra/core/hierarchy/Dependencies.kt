package net.kigawa.kivra.core.hierarchy

import java.time.Instant

/**
 * 基本設計仕様 §11 の残り: Order / Task 間の依存関係、Message 配送状態、改変履歴。
 *
 * 依存関係は親子関係と分離する (§5.1)。自己依存と循環は拒否する (fail-closed)。
 * 依存先の activity / order 一致は問わない (仕様に制限なし)。
 */
data class OrderDependency(val orderId: OrderId, val dependsOnId: OrderId)

data class TaskDependency(val taskId: TaskId, val dependsOnId: TaskId)

interface OrderDependencyStore {
    fun add(dependency: OrderDependency): Boolean
    fun remove(orderId: OrderId, dependsOnId: OrderId): Boolean
    fun dependenciesOf(orderId: OrderId): List<OrderId>
    fun dependentsOf(orderId: OrderId): List<OrderId>
}

interface TaskDependencyStore {
    fun add(dependency: TaskDependency): Boolean
    fun remove(taskId: TaskId, dependsOnId: TaskId): Boolean
    fun dependenciesOf(taskId: TaskId): List<TaskId>
    fun dependentsOf(taskId: TaskId): List<TaskId>
}

class InMemoryOrderDependencyStore : OrderDependencyStore {
    private val rows = mutableSetOf<OrderDependency>()
    @Synchronized override fun add(dependency: OrderDependency): Boolean = rows.add(dependency)
    @Synchronized override fun remove(orderId: OrderId, dependsOnId: OrderId): Boolean =
        rows.remove(OrderDependency(orderId, dependsOnId))
    @Synchronized override fun dependenciesOf(orderId: OrderId): List<OrderId> =
        rows.filter { it.orderId == orderId }.map { it.dependsOnId }
    @Synchronized override fun dependentsOf(orderId: OrderId): List<OrderId> =
        rows.filter { it.dependsOnId == orderId }.map { it.orderId }
}

class InMemoryTaskDependencyStore : TaskDependencyStore {
    private val rows = mutableSetOf<TaskDependency>()
    @Synchronized override fun add(dependency: TaskDependency): Boolean = rows.add(dependency)
    @Synchronized override fun remove(taskId: TaskId, dependsOnId: TaskId): Boolean =
        rows.remove(TaskDependency(taskId, dependsOnId))
    @Synchronized override fun dependenciesOf(taskId: TaskId): List<TaskId> =
        rows.filter { it.taskId == taskId }.map { it.dependsOnId }
    @Synchronized override fun dependentsOf(taskId: TaskId): List<TaskId> =
        rows.filter { it.dependsOnId == taskId }.map { it.taskId }
}

/**
 * 依存関係の管理。両端の存在確認、自己依存の拒否、循環の拒否を行う。
 * 循環検出は追加する辺の依存先から辿り、起点に戻れば循環とする。
 */
class DependencyService(
    private val orders: OrderStore,
    private val tasks: TaskStore,
    private val orderDeps: OrderDependencyStore,
    private val taskDeps: TaskDependencyStore,
) {
    fun orderDependenciesOf(orderId: OrderId): List<OrderId> = orderDeps.dependenciesOf(orderId)

    fun orderDependentsOf(orderId: OrderId): List<OrderId> = orderDeps.dependentsOf(orderId)

    fun taskDependenciesOf(taskId: TaskId): List<TaskId> = taskDeps.dependenciesOf(taskId)

    fun taskDependentsOf(taskId: TaskId): List<TaskId> = taskDeps.dependentsOf(taskId)

    fun addOrderDependency(orderId: OrderId, dependsOnId: OrderId): Decision {
        if (orders.get(orderId) == null || orders.get(dependsOnId) == null) return refused(Refusal.NOT_FOUND)
        if (orderId == dependsOnId) return refused(Refusal.CYCLIC_DEPENDENCY)
        if (dependsOnId in orderDeps.dependenciesOf(orderId)) return refused(Refusal.ALREADY_EXISTS)
        if (reaches(orderDeps::dependenciesOf, dependsOnId, orderId)) return refused(Refusal.CYCLIC_DEPENDENCY)
        orderDeps.add(OrderDependency(orderId, dependsOnId))
        return allowed()
    }

    fun removeOrderDependency(orderId: OrderId, dependsOnId: OrderId): Boolean =
        orderDeps.remove(orderId, dependsOnId)

    fun addTaskDependency(taskId: TaskId, dependsOnId: TaskId): Decision {
        if (tasks.get(taskId) == null || tasks.get(dependsOnId) == null) return refused(Refusal.NOT_FOUND)
        if (taskId == dependsOnId) return refused(Refusal.CYCLIC_DEPENDENCY)
        if (dependsOnId in taskDeps.dependenciesOf(taskId)) return refused(Refusal.ALREADY_EXISTS)
        if (reaches(taskDeps::dependenciesOf, dependsOnId, taskId)) return refused(Refusal.CYCLIC_DEPENDENCY)
        taskDeps.add(TaskDependency(taskId, dependsOnId))
        return allowed()
    }

    fun removeTaskDependency(taskId: TaskId, dependsOnId: TaskId): Boolean =
        taskDeps.remove(taskId, dependsOnId)

    private fun <T> reaches(edges: (T) -> List<T>, from: T, target: T): Boolean {
        val seen = mutableSetOf<T>()
        val queue = ArrayDeque<T>()
        queue.add(from)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current == target) return true
            if (!seen.add(current)) continue
            queue.addAll(edges(current))
        }
        return false
    }
}

enum class DeliveryStatus { QUEUED, DELIVERED }

/**
 * Message の配送状態 (§6.3: 非同期配送し、受信側停止時も保持する)。
 * 送信時に QUEUED で記録し、受信側の受領で DELIVERED になる。
 */
data class MessageDelivery(
    val messageId: MessageId,
    val recipient: EntityRef,
    val status: DeliveryStatus,
    val updatedAt: Instant,
)

interface MessageDeliveryStore {
    fun get(messageId: MessageId): MessageDelivery?
    fun byRecipient(recipient: EntityRef): List<MessageDelivery>
    fun put(delivery: MessageDelivery)
}

class InMemoryMessageDeliveryStore : MessageDeliveryStore {
    private val rows = mutableMapOf<MessageId, MessageDelivery>()
    @Synchronized override fun get(messageId: MessageId): MessageDelivery? = rows[messageId]
    @Synchronized override fun byRecipient(recipient: EntityRef): List<MessageDelivery> =
        rows.values.filter { it.recipient == recipient }
    @Synchronized override fun put(delivery: MessageDelivery) { rows[delivery.messageId] = delivery }
}

data class ModificationRevision(
    val requestId: ModificationRequestId,
    val seq: Long,
    val fromStatus: ModificationStatus,
    val toStatus: ModificationStatus,
    val at: Instant,
)

interface ModificationRevisionStore {
    fun of(requestId: ModificationRequestId): List<ModificationRevision>
    fun append(requestId: ModificationRequestId, fromStatus: ModificationStatus, toStatus: ModificationStatus, at: Instant): ModificationRevision
}

class InMemoryModificationRevisionStore : ModificationRevisionStore {
    private val rows = mutableListOf<ModificationRevision>()
    @Synchronized override fun of(requestId: ModificationRequestId): List<ModificationRevision> =
        rows.filter { it.requestId == requestId }.sortedBy { it.seq }
    @Synchronized override fun append(
        requestId: ModificationRequestId,
        fromStatus: ModificationStatus,
        toStatus: ModificationStatus,
        at: Instant,
    ): ModificationRevision {
        val revision = ModificationRevision(requestId, rows.count { it.requestId == requestId }.toLong(), fromStatus, toStatus, at)
        rows.add(revision)
        return revision
    }
}
