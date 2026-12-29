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

/**
 * Message の永続化。読み出し ([forRecipient], [conversation]) の順序は
 * (createdAt, id) の昇順で確定する (2026-12-10 に確定。§19 Message 配送の一部)。
 * 完全な到着順序保証 (gapless seq) ではなく、読み手が安定した順序で辿れる
 * ための決定性である。
 *
 * 再送は at-least-once: 同一 [MessageId] の二重送信は [MessageService.send] が
 * 拒否する ([Refusal.ALREADY_EXISTS])。未受領 (QUEUED) の再読出し
 * ([MessageService.pendingFor] / `redeliver`) と受領 (`acknowledge`) の
 * 組み合わせで配送する。重複排除のキーは [MessageId] (内容の一致は問わない)。
 */
interface MessageStore {
    fun get(id: MessageId): Message?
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
    @Synchronized override fun get(id: MessageId): Message? = rows.firstOrNull { it.id == id }
    @Synchronized override fun put(message: Message) { rows.add(message) }
    @Synchronized override fun forRecipient(recipient: EntityRef): List<Message> =
        rows.filter { it.recipient == recipient }.inDeliveryOrder()
    @Synchronized override fun conversation(id: ConversationId): List<Message> =
        rows.filter { it.conversationId == id }.inDeliveryOrder()
}

/** 読み出し順 (createdAt, id) の昇順。全 Store 実装が従う。 */
fun List<Message>.inDeliveryOrder(): List<Message> =
    sortedWith(compareBy({ it.createdAt }, { it.id.value }))

class InMemoryModificationStore : ModificationStore {
    private val rows = mutableMapOf<ModificationRequestId, ModificationRequest>()
    @Synchronized override fun get(id: ModificationRequestId): ModificationRequest? = rows[id]
    @Synchronized override fun byTarget(target: EntityRef): List<ModificationRequest> =
        rows.values.filter { it.target == target }
    @Synchronized override fun all(): List<ModificationRequest> = rows.values.toList()
    @Synchronized override fun put(request: ModificationRequest) { rows[request.id] = request }
}

interface BudgetStore {
    fun get(id: BudgetId): Budget?
    fun byActivity(activityId: ActivityId): List<Budget>
    fun put(budget: Budget)
    fun remove(id: BudgetId): Boolean
}

interface BudgetAllocationStore {
    fun byParent(parentActivityId: ActivityId): List<BudgetAllocation>
    fun byChild(childActivityId: ActivityId): List<BudgetAllocation>
    fun put(allocation: BudgetAllocation)
    fun remove(id: AllocationId): Boolean
}

interface BudgetReservationStore {
    fun get(id: ReservationId): BudgetReservation?
    fun all(): List<BudgetReservation>
    fun byActivity(activityId: ActivityId): List<BudgetReservation>
    fun put(reservation: BudgetReservation)
    fun remove(id: ReservationId): Boolean
}

interface CostEntryStore {
    fun byActivity(activityId: ActivityId): List<CostEntry>

    /** Executor 単位のコスト記録 (Order / Task 単位の消費集計、2026-12-19)。 */
    fun byExecutor(executor: EntityRef): List<CostEntry>
    fun put(entry: CostEntry)
}

interface BudgetRequestStore {
    fun get(id: BudgetRequestId): BudgetRequest?
    fun byActivity(activityId: ActivityId): List<BudgetRequest>
    fun put(request: BudgetRequest)
}

interface BudgetRevisionStore {
    fun of(budgetId: BudgetId): List<BudgetRevision>
    fun append(budgetId: BudgetId, summary: String, at: java.time.Instant): BudgetRevision
}

class InMemoryBudgetStore : BudgetStore {
    private val rows = mutableMapOf<BudgetId, Budget>()
    @Synchronized override fun get(id: BudgetId): Budget? = rows[id]
    @Synchronized override fun byActivity(activityId: ActivityId): List<Budget> =
        rows.values.filter { it.activityId == activityId }
    @Synchronized override fun put(budget: Budget) { rows[budget.id] = budget }
    @Synchronized override fun remove(id: BudgetId): Boolean = rows.remove(id) != null
}

class InMemoryBudgetAllocationStore : BudgetAllocationStore {
    private val rows = mutableMapOf<AllocationId, BudgetAllocation>()
    @Synchronized override fun byParent(parentActivityId: ActivityId): List<BudgetAllocation> =
        rows.values.filter { it.parentActivityId == parentActivityId }
    @Synchronized override fun byChild(childActivityId: ActivityId): List<BudgetAllocation> =
        rows.values.filter { it.childActivityId == childActivityId }
    @Synchronized override fun put(allocation: BudgetAllocation) { rows[allocation.id] = allocation }
    @Synchronized override fun remove(id: AllocationId): Boolean = rows.remove(id) != null
}

class InMemoryBudgetReservationStore : BudgetReservationStore {
    private val rows = mutableMapOf<ReservationId, BudgetReservation>()
    @Synchronized override fun get(id: ReservationId): BudgetReservation? = rows[id]
    @Synchronized override fun all(): List<BudgetReservation> = rows.values.toList()
    @Synchronized override fun byActivity(activityId: ActivityId): List<BudgetReservation> =
        rows.values.filter { it.activityId == activityId }
    @Synchronized override fun put(reservation: BudgetReservation) { rows[reservation.id] = reservation }
    @Synchronized override fun remove(id: ReservationId): Boolean = rows.remove(id) != null
}

class InMemoryCostEntryStore : CostEntryStore {
    private val rows = mutableListOf<CostEntry>()
    @Synchronized override fun byActivity(activityId: ActivityId): List<CostEntry> =
        rows.filter { it.activityId == activityId }
    @Synchronized override fun byExecutor(executor: EntityRef): List<CostEntry> =
        rows.filter { it.executor == executor }
    @Synchronized override fun put(entry: CostEntry) { rows.add(entry) }
}

class InMemoryBudgetRequestStore : BudgetRequestStore {
    private val rows = mutableMapOf<BudgetRequestId, BudgetRequest>()
    @Synchronized override fun get(id: BudgetRequestId): BudgetRequest? = rows[id]
    @Synchronized override fun byActivity(activityId: ActivityId): List<BudgetRequest> =
        rows.values.filter { it.activityId == activityId }
    @Synchronized override fun put(request: BudgetRequest) { rows[request.id] = request }
}

class InMemoryBudgetRevisionStore : BudgetRevisionStore {
    private val rows = mutableListOf<BudgetRevision>()
    @Synchronized override fun of(budgetId: BudgetId): List<BudgetRevision> =
        rows.filter { it.budgetId == budgetId }.sortedBy { it.seq }
    @Synchronized override fun append(budgetId: BudgetId, summary: String, at: java.time.Instant): BudgetRevision {
        val seq = (rows.filter { it.budgetId == budgetId }.maxOfOrNull { it.seq } ?: -1) + 1
        return BudgetRevision(budgetId, seq, summary, at).also { rows.add(it) }
    }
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
