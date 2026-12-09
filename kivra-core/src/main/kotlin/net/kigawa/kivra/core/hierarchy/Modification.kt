package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §8 Modification Model。
 *
 * Activity と Order・Task の改変・自己改変を共通の仕組みで管理する。
 * 承認者は Control Plane が親子関係から決定する (§8.3):
 * Activity の自己改変は親 Activity (Root は不要)、Order の自己改変は
 * Activity 直下なら所属 Activity、Order 直下なら親 Order、
 * Task の自己改変は親 Task (トップレベル Task は所属 Order)。
 */
enum class ModificationStatus { REQUESTED, APPROVED, REJECTED, APPLIED }

enum class ModificationKind { CREATE_CHILD, UPDATE, DELETE }

data class Modification(
    val kind: ModificationKind,
    /** 改変対象内のパス (例: "description", "domainBindPerms")。空は対象全体。 */
    val targetPath: String,
    val newValue: String,
)

data class ModificationRequest(
    val id: ModificationRequestId,
    val target: EntityRef,
    val requester: EntityRef,
    val approver: EntityRef,
    val expectedRevision: Long,
    val modification: Modification,
    val reason: String,
    val status: ModificationStatus,
) {
    init {
        require(expectedRevision >= 0) { "expectedRevision must be >= 0" }
        require(reason.isNotBlank()) { "reason must not be blank" }
    }
}

/** §8.1 自己改変の承認者解決。Root Activity の自己改変は承認不要 (null)。 */
fun resolveSelfModificationApprover(
    target: Activity,
    parent: Activity?,
): EntityRef.Activity? =
    if (target.isRoot) null else parent?.let { EntityRef.Activity(it.id) }

/** §4.3 / §8.1 Order の自己改変の承認者。例外なし。 */
fun resolveSelfModificationApprover(
    target: Order,
    parentOrder: Order?,
): EntityRef =
    if (target.isTopLevel) EntityRef.Activity(target.activityId)
    else EntityRef.Order(requireNotNull(parentOrder) { "child order requires parent" }.id)

/**
 * §8.1 Task の自己改変の承認者。例外なし。親 Task があれば親 Task、
 * トップレベル Task (親なし) は所属 Order が承認する。
 */
fun resolveSelfModificationApprover(
    target: Task,
    parentTask: Task?,
    parentOrder: Order?,
): EntityRef =
    if (target.parentId != null) EntityRef.Task(
        requireNotNull(parentTask) { "child task requires parent" }.id,
    ) else EntityRef.Order(
        requireNotNull(parentOrder) { "top-level task requires order" }.id,
    )

/**
 * 改変要求の承認者をサーバ側で解決する (§8.3: Control Plane が親子関係から決定)。
 * 自己改変要求のみを扱い、要求者は対象自身とする。対象が存在しない場合と、
 * 承認不要な Root Activity の場合は null。
 */
fun resolveRequestApprover(
    target: EntityRef,
    activities: ActivityStore,
    orders: OrderStore,
    tasks: TaskStore,
): EntityRef? {
    return when (target) {
    is EntityRef.Activity -> {
        val activity = activities.get(target.id) ?: return null
        resolveSelfModificationApprover(activity, activity.parentId?.let { activities.get(it) })
    }
    is EntityRef.Order -> {
        val order = orders.get(target.id) ?: return null
        if (order.isTopLevel) {
            if (activities.get(order.activityId) == null) return null
            resolveSelfModificationApprover(order, null)
        } else {
            val parent = orders.get(order.parentId!!) ?: return null
            resolveSelfModificationApprover(order, parent)
        }
    }
    is EntityRef.Task -> {
        val task = tasks.get(target.id) ?: return null
        if (task.parentId != null) {
            val parent = tasks.get(task.parentId) ?: return null
            resolveSelfModificationApprover(task, parent, null)
        } else {
            val order = orders.get(task.orderId) ?: return null
            resolveSelfModificationApprover(task, null, order)
        }
    }
    }
}
