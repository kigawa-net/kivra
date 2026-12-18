package net.kigawa.kivra.hierarchy

import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.DependencyService
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.core.hierarchy.allowed
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.refused

/**
 * 親→子削除の参照ガード (REST / MCP 共通)。
 *
 * [net.kigawa.kivra.core.hierarchy.ActivityManager.deleteChild] 等の domain は
 * 同種の子の有無だけを検証する。DB の FK は RESTRICT のため、他種の参照が残ると
 * 削除が DB 層で弾かれて 500 になる。先にここで 400 (INVALID_MODIFICATION) にする:
 * - Activity: 所属 Order が残れば不可 (子 Activity は domain が見る)。
 * - Order: 直下 Task・依存辺が残れば不可 (子 Order は domain が見る)。
 * - Task: 実行 Run・依存辺が残れば不可 (子 Task は domain が見る)。
 *
 * Message・改変要求・bindings は履歴/監査であり、削除で消さない
 * (bindings の割り当て行だけは Manager が掃除する)。
 */
fun canDeleteActivityChild(activityId: ActivityId, orders: OrderManager): Decision =
    if (orders.ofActivity(activityId).isNotEmpty()) refused(Refusal.INVALID_MODIFICATION) else allowed()

fun canDeleteOrderChild(
    orderId: OrderId,
    tasks: TaskManager,
    dependencies: DependencyService,
): Decision {
    if (tasks.ofOrder(orderId).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
    if (dependencies.orderDependenciesOf(orderId).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
    if (dependencies.orderDependentsOf(orderId).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
    return allowed()
}

fun canDeleteTaskChild(
    taskId: TaskId,
    runs: TaskRunManager,
    dependencies: DependencyService,
): Decision {
    if (runs.runsOf(taskId).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
    if (dependencies.taskDependenciesOf(taskId).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
    if (dependencies.taskDependentsOf(taskId).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
    return allowed()
}
