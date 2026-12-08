package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §3.4 §4.2 §6.2 §7.3 §8.1 の判定則。純粋関数で fail-closed。
 *
 * [Decision.Allowed] の場合のみ実行・配送・割り当てしてよい。
 * 判定に必要な関係情報が欠落・不明な場合は [Decision.Refused] にする。
 */
sealed interface Decision {
    data object Allowed : Decision
    data class Refused(val reason: Refusal) : Decision
}

enum class Refusal {
    NOT_PARENT_CHILD,
    NOT_SAME_ACTIVITY,
    NOT_DIRECT_PARENT_CHILD,
    SELF_MODIFICATION_NEEDS_APPROVAL,
    CANNOT_MODIFY_PARENT,
    CANNOT_MODIFY_SIBLING,
    CANNOT_MODIFY_OTHER_ACTIVITY,
    MESSAGE_NOT_PERMITTED,
    EXCEEDS_HELD_PERMS,
    REVISION_MISMATCH,
    ALREADY_EXISTS,
    NOT_FOUND,
    NOT_APPROVER,
    WRONG_STATUS,
    UNKNOWN_OPERATION,
    INVALID_MODIFICATION,
    CYCLIC_DEPENDENCY,
}

fun allowed(): Decision = Decision.Allowed
fun refused(reason: Refusal): Decision = Decision.Refused(reason)

// ---- §3.4 / §8.1 Activity の管理権限 ----

/** Activity による子 Activity の作成・改変・削除は可。 */
fun canManageChildActivity(
    parent: Activity,
    childParentId: ActivityId?,
): Decision =
    if (childParentId == parent.id) allowed() else refused(Refusal.NOT_PARENT_CHILD)

/** Activity による自身の Order の改変は可 (§3.4 / §4.2)。 */
fun canActivityModifyOwnOrder(activity: Activity, order: Order): Decision =
    if (order.activityId == activity.id) allowed() else refused(Refusal.CANNOT_MODIFY_OTHER_ACTIVITY)

/**
 * Activity の自己改変 (§3.4 / §8.1)。
 * Root Operation を持つ Activity (親なし) のみ承認を免除する。
 */
fun needsApprovalForActivitySelfModification(activity: Activity): Boolean = !activity.isRoot

// ---- §4.2 / §8.1 Order の管理権限 ----

fun canManageChildOrder(parent: Order, childParentId: OrderId?): Decision =
    if (childParentId == parent.id) allowed() else refused(Refusal.NOT_PARENT_CHILD)

/**
 * Order の所属 Activity の一致検証 (§4.1: 子 Order も親と同じ Activity に所属)。
 */
fun checkChildOrderSameActivity(parent: Order, childActivityId: ActivityId): Decision =
    if (childActivityId == parent.activityId) allowed() else refused(Refusal.NOT_SAME_ACTIVITY)

/** Order の自己改変には例外なく親の承認が必要 (§4.3)。 */
fun needsApprovalForOrderSelfModification(): Boolean = true

// ---- §6.2 Message 送信権限 ----

data class MessageRelation(
    val sameActivity: Boolean = false,
    val senderIsOwnerActivity: Boolean = false,
    val isDirectParentChild: Boolean = false,
    val orderToOwnActivity: Boolean = false,
)

/**
 * §6.2 の送信可否表。
 *
 * - Activity -> 他の Activity: 可 / 自身の Order: 可 / Task: 不可。
 * - Order -> 所属 Activity: 可 / 同一 Activity の Order: 可 (要 [MessageRelation.sameActivity]) /
 *   直接の子 Task: 可 (要 [MessageRelation.isDirectParentChild]、設計案)。
 * - Task -> 直接の親 Order: 可 (要 [MessageRelation.isDirectParentChild]) /
 *   直接の親・子 Task: 可 (要 [MessageRelation.isDirectParentChild]) / その他: 不可。
 */
fun canSendMessage(sender: EntityRef, recipient: EntityRef, relation: MessageRelation = MessageRelation()): Decision {
    val ok = when (sender) {
        is EntityRef.Activity -> when (recipient) {
            is EntityRef.Activity -> sender.id != recipient.id
            is EntityRef.Order -> relation.senderIsOwnerActivity
            is EntityRef.Task -> false
        }
        is EntityRef.Order -> when (recipient) {
            is EntityRef.Activity -> relation.orderToOwnActivity
            is EntityRef.Order -> sender.id != recipient.id && relation.sameActivity
            is EntityRef.Task -> relation.isDirectParentChild
        }
        is EntityRef.Task -> when (recipient) {
            is EntityRef.Activity -> false
            is EntityRef.Order -> relation.isDirectParentChild
            is EntityRef.Task -> sender.id != recipient.id && relation.isDirectParentChild
        }
    }
    return if (ok) allowed() else refused(Refusal.MESSAGE_NOT_PERMITTED)
}

// ---- §7.3 権限の割り当て ----

enum class BindAssignment {
    ACTIVITY_TO_CHILD_DOMAIN,
    ACTIVITY_TO_CHILD_SCOPED,
    ACTIVITY_TO_OWN_ORDER_DOMAIN,
    ACTIVITY_TO_OWN_ORDER_SCOPED,
    ORDER_TO_CHILD_DOMAIN,
    ORDER_TO_CHILD_SCOPED,
    ORDER_TO_OWN_TASK_EXEC,
}

/**
 * §7.3 の割り当て表に従い、付与者の保持範囲で [requested] を割り当て可能か検証する。
 * 範囲超過は拒否 (§7.6)。Domain -> Scoped の生成は不可 (別 API を持たないため検証対象外)。
 */
fun checkBindAssignment(
    granter: BindPermHolder,
    assignment: BindAssignment,
    requested: Set<ExecPerm>,
): Decision {
    val source: Set<ExecPerm> = when (assignment) {
        BindAssignment.ACTIVITY_TO_CHILD_DOMAIN,
        BindAssignment.ACTIVITY_TO_CHILD_SCOPED,
        -> granter.scopedExecPerms()
        BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN -> granter.domainExecPerms()
        BindAssignment.ACTIVITY_TO_OWN_ORDER_SCOPED,
        BindAssignment.ORDER_TO_CHILD_DOMAIN,
        BindAssignment.ORDER_TO_CHILD_SCOPED,
        -> granter.scopedExecPerms()
        BindAssignment.ORDER_TO_OWN_TASK_EXEC -> granter.domainExecPerms()
    }
    return if (covers(source, requested)) allowed() else refused(Refusal.EXCEEDS_HELD_PERMS)
}

// ---- §8.3 Revision 検証 ----

/** 承認は変更内容と Revision に紐付ける。承認後の差し替え防止。 */
fun checkModificationRevision(currentRevision: Long, expectedRevision: Long): Decision =
    if (currentRevision == expectedRevision) allowed() else refused(Refusal.REVISION_MISMATCH)

/**
 * §6.2 の送信可否判定に必要な関係を、Store から組み立てる。
 * 送信側・受信側のいずれかが存在しない場合は null (検証不能 = fail-closed)。
 * Task -> Activity など検証可能に不可の場合も、判定自体は [canSendMessage] が行う。
 */
fun resolveMessageRelation(
    sender: EntityRef,
    recipient: EntityRef,
    activities: ActivityStore,
    orders: OrderStore,
    tasks: TaskStore,
): MessageRelation? {
    return when (sender) {
    is EntityRef.Activity -> when (recipient) {
        is EntityRef.Activity -> MessageRelation()
        is EntityRef.Order -> {
            val order = orders.get(recipient.id) ?: return null
            MessageRelation(senderIsOwnerActivity = order.activityId == sender.id)
        }
        is EntityRef.Task -> MessageRelation()
    }
    is EntityRef.Order -> {
        val order = orders.get(sender.id) ?: return null
        when (recipient) {
            is EntityRef.Activity -> MessageRelation(orderToOwnActivity = recipient.id == order.activityId)
            is EntityRef.Order -> {
                val other = orders.get(recipient.id) ?: return null
                MessageRelation(sameActivity = other.activityId == order.activityId)
            }
            is EntityRef.Task -> {
                val task = tasks.get(recipient.id) ?: return null
                MessageRelation(isDirectParentChild = task.orderId == order.id && task.parentId == null)
            }
        }
    }
    is EntityRef.Task -> {
        val task = tasks.get(sender.id) ?: return null
        when (recipient) {
            is EntityRef.Activity -> MessageRelation()
            is EntityRef.Order -> {
                val order = orders.get(recipient.id) ?: return null
                MessageRelation(isDirectParentChild = task.orderId == order.id && task.parentId == null)
            }
            is EntityRef.Task -> {
                if (recipient.id == task.id) return MessageRelation()
                val other = tasks.get(recipient.id) ?: return null
                MessageRelation(isDirectParentChild = other.parentId == task.id || task.parentId == other.id)
            }
        }
    }
}
}
