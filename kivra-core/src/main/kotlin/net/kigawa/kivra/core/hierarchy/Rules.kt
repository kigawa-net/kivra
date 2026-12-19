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
    /** 子の projectId が親と異なる (Activity の木はプロジェクトを跨がない)。 */
    PROJECT_MISMATCH,
    /** 予算不足 (P3)。上限・割当・予約・消費の検査で拒否する。 */
    INSUFFICIENT_BUDGET,
    /** Plan / Planner / Project (2026-12-15 §5〜§10)。操作主体がその Plan の Planner でない。 */
    NOT_PLANNER,
    /** Plan の対象 (Target Project / 親 Project) が不正。 */
    INVALID_TARGET,
    /** 確定に必要な ACTIVE な Planner がいない (§10 未確定事項の暫定)。 */
    NO_ACTIVE_PLANNERS,
    /** REPLAN の対象 Project に現在 Revision がない (Plan を経ずに作られた Project)。 */
    NO_BASE_REVISION,
    /** 本人操作なのに `X-Acting-Activity` ヘッダが無い (docs/design/23)。 */
    ACTING_REQUIRED,
    /** 本人操作の主体が対象と一致しない (招待された Activity / Planner の対応 Activity)。 */
    ACTING_MISMATCH,
}

/** プロジェクト ID の形 (ULID、サーバーの PROJECT_ID_SHAPE と同じ)。null は無所属。 */
val HIERARCHY_PROJECT_ID_SHAPE = Regex("[0-9A-Z]{26}")

fun allowed(): Decision = Decision.Allowed
fun refused(reason: Refusal): Decision = Decision.Refused(reason)

// ---- §3.4 / §8.1 Activity の管理権限 ----

/** Activity による子 Activity の作成・改変・削除は可。 */
fun canManageChildActivity(
    parent: Activity,
    childParentId: ActivityId?,
): Decision =
    if (childParentId == parent.id) allowed() else refused(Refusal.NOT_PARENT_CHILD)

/**
 * 子の projectId の一貫性。無所属の親の子はプロジェクトを新たに名乗れるが、
 * プロジェクトに属する親の子は同じ projectId でなければならない。
 * 木は一度属したプロジェクトを跨がない。
 */
fun checkChildProject(
    parent: Activity,
    childProjectId: String?,
): Decision =
    if (parent.projectId == null || childProjectId == parent.projectId) allowed()
    else refused(Refusal.PROJECT_MISMATCH)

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

/**
 * Order の管理主体 (§19 未確定事項の確定 2026-12-09)。
 * Order は所属 Activity に管理され (作成・改変は所属 Activity のみ §5.1)、
 * 管理主体の種別 (USER/AI/SYSTEM) は所属 Activity の [ActivityType] に従う。
 * AI・User・System の区別は Order 側の別項目ではなく所属関係で定まる。
 * 所属 Activity が存在しない場合は不明 (null) とし、fail-closed で扱う。
 */
fun managingType(order: Order, activities: ActivityStore): ActivityType? =
    activities.get(order.activityId)?.type

// ---- ライフサイクル (2026-12-09 に確定。§19) ----

/**
 * Activity の状態遷移表。停止・再開・廃止のみ。ARCHIVED は終端で、
 * 廃止からの復帰はない。同一値の維持 (改名のみ等) は常に可。
 */
private val ACTIVITY_STATUS_TRANSITIONS = setOf(
    ActivityStatus.ACTIVE to ActivityStatus.SUSPENDED,
    ActivityStatus.SUSPENDED to ActivityStatus.ACTIVE,
    ActivityStatus.ACTIVE to ActivityStatus.ARCHIVED,
    ActivityStatus.SUSPENDED to ActivityStatus.ARCHIVED,
)

/**
 * Order の状態遷移表。着手→完了/中止のみで、スキップは不可
 * (OPEN のまま COMPLETED にはできない)。COMPLETED / CANCELLED は終端。
 * 同一値の維持 (改名のみ等) は常に可。
 */
private val ORDER_STATUS_TRANSITIONS = setOf(
    OrderStatus.OPEN to OrderStatus.IN_PROGRESS,
    OrderStatus.OPEN to OrderStatus.CANCELLED,
    OrderStatus.IN_PROGRESS to OrderStatus.COMPLETED,
    OrderStatus.IN_PROGRESS to OrderStatus.CANCELLED,
)

/** Activity の状態遷移の検証。表外への遷移は拒否する (fail-closed)。 */
fun checkActivityStatusTransition(from: ActivityStatus, to: ActivityStatus): Decision =
    if (to == from || (from to to) in ACTIVITY_STATUS_TRANSITIONS) allowed()
    else refused(Refusal.INVALID_MODIFICATION)

/** Order の状態遷移の検証。表外への遷移は拒否する (fail-closed)。 */
fun checkOrderStatusTransition(from: OrderStatus, to: OrderStatus): Decision =
    if (to == from || (from to to) in ORDER_STATUS_TRANSITIONS) allowed()
    else refused(Refusal.INVALID_MODIFICATION)

// ---- Task の管理権限 (2026-12-09 に確定。Activity/Order と同型) ----

/** Task による直接の子の改変は可。親子関係の付け替えは不可。 */
fun canManageChildTask(parent: Task, childParentId: TaskId?): Decision =
    if (childParentId == parent.id) allowed() else refused(Refusal.NOT_PARENT_CHILD)

/** Task の自己改変には例外なく親の承認が必要。 */
fun needsApprovalForTaskSelfModification(): Boolean = true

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
    /** 親 Task から子 Task への Exec 委譲 (2026-12-09 に確定。親の Exec の部分集合のみ)。 */
    TASK_TO_CHILD_EXEC,
    /**
     * Root の初期権限の創世記録 (2026-12-09 に確定)。Root には親がいないため、
     * 作成時に運営者が主張した権限集合を granter = target = Root で残す。
     * 由来監査用であり、`grant` による付与には使えない。
     */
    ROOT_BOOTSTRAP,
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
        // Task は BindPermHolder ではないため、この割り当ては Task 専用の
        // checkTaskChildExecAssignment で検証する。ここに来たら呼び出し誤り。
        // Root の創世記録も付与には使えない (作成経路が直接記録する)。
        BindAssignment.TASK_TO_CHILD_EXEC,
        BindAssignment.ROOT_BOOTSTRAP,
        -> return refused(Refusal.INVALID_MODIFICATION)
    }
    return if (covers(source, requested)) allowed() else refused(Refusal.EXCEEDS_HELD_PERMS)
}

/**
 * Bind holder の一貫性 (2026-12-09 に確定。§19 Bind Perm の詳細)。
 * 同一ホルダーの Scoped は Domain の部分集合でなければならない ([covers] 判定)。
 * 子に引き継げる権限は、自身の管理領域で扱える範囲を超えられない。
 * Domain から Scoped を生成する変換は引き続き持たない (型で分離)。
 */
fun checkBindConsistency(domainExecs: Set<ExecPerm>, scopedExecs: Set<ExecPerm>): Decision =
    if (covers(domainExecs, scopedExecs)) allowed() else refused(Refusal.INVALID_MODIFICATION)

/**
 * 親 Task から子 Task への Exec 委譲の検証 (2026-12-09 に確定)。
 * 子の Exec は親の Exec の部分集合でなければならない ([covers])。
 * 親の Exec 自体は Order の Domain 範囲内で付与され、失効は親子関係を
 * 辿って連鎖するため、上位の権限を超えた委譲は起きない (§7.6)。
 */
fun checkTaskChildExecAssignment(parent: Task, requested: Set<ExecPerm>): Decision =
    if (covers(parent.execPerms, requested)) allowed() else refused(Refusal.EXCEEDS_HELD_PERMS)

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
