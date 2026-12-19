package net.kigawa.kivra.core.hierarchy

import java.util.UUID

/**
 * P2 (現行 order の hierarchy 一本化、方式 (c) 集約タスク):
 * 現行 order の cycle を hierarchy Run として記録する。
 *
 * hierarchy の Run は Task にしか付けられないため、現行 order ごとに
 * 「cycle 用 Task」1件だけ作り (初回のみ)、全 cycle の Run をそこに記録する。
 * 鎖は Root → project Activity (project_id 持ち、無所属 order は Root 直下) →
 * mirror Order (IN_PROGRESS) → cycle Task の形で自動生成する。Bind は空のまま
 * (範囲検証は空集合で通る) で、記録に失敗しても現行の cycle 動作は壊さない
 * (fail-open。呼び出し側が warn ログに留める)。
 *
 * 終了の対応: cycle の成功・失敗は Run の SUCCEEDED/FAILED、破棄は停止要求 (CANCELLING)。
 * 停止完了 (CANCELLED) は exkes の停止確認後 (2026-12-19)。
 */
interface CycleTaskLinkStore {
    fun findTaskId(currentOrderId: String): String?
    fun put(currentOrderId: String, taskId: String)
}

class InMemoryCycleTaskLinkStore : CycleTaskLinkStore {
    private val rows = mutableMapOf<String, String>()
    @Synchronized
    override fun findTaskId(currentOrderId: String): String? = rows[currentOrderId]
    @Synchronized
    override fun put(currentOrderId: String, taskId: String) {
        rows[currentOrderId] = taskId
    }
}

class CycleTaskRecorder(
    private val activities: ActivityStore,
    private val orders: OrderStore,
    private val tasks: TaskStore,
    private val runManager: TaskRunManager,
    bindings: BindingStore? = null,
    private val links: CycleTaskLinkStore,
) {
    private val activityManager = ActivityManager(activities, bindings)
    private val orderManager = OrderManager(activities, orders, bindings)
    private val taskManager = TaskManager(orders, tasks, bindings)

    /** 集約タスクを返す。既存があればそれを、なければ鎖を作る。作れなければ null。 */
    fun ensureCycleTask(currentOrderId: String, projectId: String?, orderTitle: String): TaskId? {
        if (currentOrderId.isBlank()) return null
        return try {
            ensureCycleTaskOrThrow(currentOrderId, projectId, orderTitle)
        } catch (e: Exception) {
            null
        }
    }

    private fun ensureCycleTaskOrThrow(currentOrderId: String, projectId: String?, orderTitle: String): TaskId? {
        links.findTaskId(currentOrderId)?.let { TaskId(it) }?.takeIf { tasks.get(it) != null }?.let { return it }
        val activity = ensureProjectActivity(projectId) ?: return null
        val order = Order(
            id = OrderId(UUID.randomUUID().toString()),
            activityId = activity.id,
            parentId = null,
            title = orderTitle.takeIf { it.isNotBlank() } ?: currentOrderId,
            description = "現行 order $currentOrderId の cycle 記録用",
            acceptanceCriteria = emptyList(),
            domainBindPerms = emptySet(),
            scopedBindPerms = emptySet(),
            revision = 0,
            status = OrderStatus.IN_PROGRESS,
        )
        if (orderManager.createTopLevel(activity, order) is Decision.Refused) return null
        val task = Task(
            id = TaskId(UUID.randomUUID().toString()),
            orderId = order.id,
            parentId = null,
            title = "cycle",
            description = "現行 order $currentOrderId の cycle 実行記録",
            execPerms = emptySet(),
            revision = 0,
            status = TaskStatus.PENDING,
        )
        if (taskManager.create(order, task) is Decision.Refused) return null
        links.put(currentOrderId, task.id.value)
        return task.id
    }

    /** cycle 開始の記録。集約タスクに Run を開始する。記録できなければ null。 */
    fun cycleStarted(currentOrderId: String, projectId: String?, orderTitle: String): TaskRunId? {
        val taskId = ensureCycleTask(currentOrderId, projectId, orderTitle) ?: return null
        return runManager.start(taskId)?.id
    }

    /** cycle 終了の記録。集約タスクの RUNNING の Run を閉じる。対象がなければ何もしない。 */
    fun cycleEnded(currentOrderId: String, success: Boolean) {
        try {
            val taskId = links.findTaskId(currentOrderId)?.let(::TaskId) ?: return
            val status = if (success) TaskRunStatus.SUCCEEDED else TaskRunStatus.FAILED
            runManager.runsOf(taskId).filter { it.status == TaskRunStatus.RUNNING }.forEach { runManager.finish(it.id, status) }
        } catch (e: Exception) {
            // 記録の失敗は cycle 動作に影響させない。
        }
    }

    /** cycle 破棄の記録。集約タスクの RUNNING の Run に停止要求を出す (RUNNING → CANCELLING)。 */
    fun cycleAbandoned(currentOrderId: String) {
        try {
            val taskId = links.findTaskId(currentOrderId)?.let(::TaskId) ?: return
            runManager.runsOf(taskId).filter { it.status == TaskRunStatus.RUNNING }.forEach { runManager.requestStop(it.id) }
        } catch (e: Exception) {
            // 記録の失敗は cycle 動作に影響させない。
        }
    }

    private fun ensureProjectActivity(projectId: String?): Activity? {
        val root = activities.findRoot() ?: createRoot() ?: return null
        if (projectId == null) return root
        activities.ofProject(projectId).firstOrNull()?.let { return it }
        val child = Activity(
            id = ActivityId(UUID.randomUUID().toString()),
            parentId = root.id,
            type = ActivityType.SYSTEM,
            name = projectId,
            description = "P2 移行用の project 対応 Activity",
            operation = OperationDefinition(kind = OperationKind.Noop.name),
            domainBindPerms = emptySet(),
            scopedBindPerms = emptySet(),
            revision = 0,
            status = ActivityStatus.ACTIVE,
            projectId = projectId,
        )
        if (activityManager.create(child) is Decision.Refused) return null
        return child
    }

    private fun createRoot(): Activity? {
        val root = Activity(
            id = ActivityId(UUID.randomUUID().toString()),
            parentId = null,
            type = ActivityType.SYSTEM,
            name = "Root",
            description = "P2 移行用の Root",
            operation = OperationDefinition(kind = OperationKind.Noop.name),
            domainBindPerms = emptySet(),
            scopedBindPerms = emptySet(),
            revision = 0,
            status = ActivityStatus.ACTIVE,
            projectId = null,
        )
        if (activityManager.create(root) is Decision.Refused) return null
        return root
    }
}
