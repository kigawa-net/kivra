package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §9 Control Plane の管理層の Store 契約とインメモリ実装。
 *
 * 永続化 (MariaDB / Flyway) は後続。ここでは hierarchy ルールの検証と
 * Manager の振る舞いを固定するための、スレッドセーフな最小実装。
 */
interface ActivityStore {
    fun get(id: ActivityId): Activity?
    fun findRoot(): Activity?
    fun childrenOf(parentId: ActivityId): List<Activity>
    fun all(): List<Activity>
    fun ofProject(projectId: String): List<Activity>
    fun put(activity: Activity)
    fun remove(id: ActivityId): Boolean
}

interface OrderStore {
    fun get(id: OrderId): Order?
    fun childrenOf(parentId: OrderId): List<Order>
    fun topLevelsOf(activityId: ActivityId): List<Order>
    fun ofActivity(activityId: ActivityId): List<Order>
    fun all(): List<Order>
    fun put(order: Order)
    fun remove(id: OrderId): Boolean
}

interface TaskStore {
    fun get(id: TaskId): Task?
    fun childrenOf(parentId: TaskId): List<Task>
    fun ofOrder(orderId: OrderId): List<Task>
    fun all(): List<Task>
    fun put(task: Task)
    fun remove(id: TaskId): Boolean
}

interface MessageStore {
    fun put(message: Message)
    fun forRecipient(recipient: EntityRef): List<Message>
    fun conversation(id: ConversationId): List<Message>
}

interface ModificationStore {
    fun get(id: ModificationRequestId): ModificationRequest?
    fun byTarget(target: EntityRef): List<ModificationRequest>
    fun all(): List<ModificationRequest>
    fun put(request: ModificationRequest)
}

class InMemoryActivityStore : ActivityStore {
    private val rows = mutableMapOf<ActivityId, Activity>()
    @Synchronized override fun get(id: ActivityId): Activity? = rows[id]
    @Synchronized override fun findRoot(): Activity? = rows.values.firstOrNull { it.isRoot }
    @Synchronized override fun childrenOf(parentId: ActivityId): List<Activity> =
        rows.values.filter { it.parentId == parentId }
    @Synchronized override fun all(): List<Activity> = rows.values.toList()
    @Synchronized override fun ofProject(projectId: String): List<Activity> =
        rows.values.filter { it.projectId == projectId }
    @Synchronized override fun put(activity: Activity) { rows[activity.id] = activity }
    @Synchronized override fun remove(id: ActivityId): Boolean = rows.remove(id) != null
}

class InMemoryOrderStore : OrderStore {
    private val rows = mutableMapOf<OrderId, Order>()
    @Synchronized override fun get(id: OrderId): Order? = rows[id]
    @Synchronized override fun childrenOf(parentId: OrderId): List<Order> =
        rows.values.filter { it.parentId == parentId }
    @Synchronized override fun topLevelsOf(activityId: ActivityId): List<Order> =
        rows.values.filter { it.activityId == activityId && it.isTopLevel }
    @Synchronized override fun ofActivity(activityId: ActivityId): List<Order> =
        rows.values.filter { it.activityId == activityId }
    @Synchronized override fun all(): List<Order> = rows.values.toList()
    @Synchronized override fun put(order: Order) { rows[order.id] = order }
    @Synchronized override fun remove(id: OrderId): Boolean = rows.remove(id) != null
}

class InMemoryTaskStore : TaskStore {
    private val rows = mutableMapOf<TaskId, Task>()
    @Synchronized override fun get(id: TaskId): Task? = rows[id]
    @Synchronized override fun childrenOf(parentId: TaskId): List<Task> =
        rows.values.filter { it.parentId == parentId }
    @Synchronized override fun ofOrder(orderId: OrderId): List<Task> =
        rows.values.filter { it.orderId == orderId }
    @Synchronized override fun all(): List<Task> = rows.values.toList()
    @Synchronized override fun put(task: Task) { rows[task.id] = task }
    @Synchronized override fun remove(id: TaskId): Boolean = rows.remove(id) != null
}

class InMemoryMessageStore : MessageStore {
    private val rows = mutableListOf<Message>()
    @Synchronized override fun put(message: Message) { rows.add(message) }
    @Synchronized override fun forRecipient(recipient: EntityRef): List<Message> =
        rows.filter { it.recipient == recipient }
    @Synchronized override fun conversation(id: ConversationId): List<Message> =
        rows.filter { it.conversationId == id }
}

class InMemoryModificationStore : ModificationStore {
    private val rows = mutableMapOf<ModificationRequestId, ModificationRequest>()
    @Synchronized override fun get(id: ModificationRequestId): ModificationRequest? = rows[id]
    @Synchronized override fun byTarget(target: EntityRef): List<ModificationRequest> =
        rows.values.filter { it.target == target }
    @Synchronized override fun all(): List<ModificationRequest> = rows.values.toList()
    @Synchronized override fun put(request: ModificationRequest) { rows[request.id] = request }
}

class InMemoryBindingStore : BindingStore {
    private val rows = mutableMapOf<BindingId, PermissionBinding>()
    private var nextId = 0L
    @Synchronized override fun record(binding: PermissionBinding): PermissionBinding {
        val id = BindingId(nextId++)
        val recorded = binding.copy(id = id)
        rows[id] = recorded
        return recorded
    }
    @Synchronized override fun remove(id: BindingId): Boolean = rows.remove(id) != null
    @Synchronized override fun get(id: BindingId): PermissionBinding? = rows[id]
    @Synchronized override fun byTarget(target: EntityRef): List<PermissionBinding> =
        rows.values.filter { it.target == target }
    @Synchronized override fun grantedBy(granter: EntityRef): List<PermissionBinding> =
        rows.values.filter { it.granter == granter }
}
