package net.kigawa.kivra.core.hierarchy

import java.util.UUID

/**
 * 基本設計仕様 §9 Control Plane の管理層 (Manager / Service)。
 *
 * §3.4 §4.2 §8.1 の管理権限を強制する:
 * - 子の作成・改変・削除は親経由で可。
 * - 自己改変は親の承認が必要 (Root Activity のみ免除、Order に例外なし)。
 * - Task への Exec 割り当ては Order の Domain Bind 範囲内 (§7.3)。
 *
 * 改変の適用は [ModificationManager] の承認と Revision に紐付ける (§8.3)。
 * 承認後に内容が差し替わると [checkModificationRevision] で拒否される。
 */
class ActivityManager(private val store: ActivityStore) {
    fun get(id: ActivityId): Activity? = store.get(id)

    fun all(): List<Activity> = store.all()

    fun childrenOf(parentId: ActivityId): List<Activity> = store.childrenOf(parentId)

    /** Root (親なし) または子を作成する。Root は全体で1つのみ (§2)。 */
    fun create(activity: Activity): Decision {
        if (store.get(activity.id) != null) return refused(Refusal.ALREADY_EXISTS)
        val parentId = activity.parentId
        if (parentId == null) {
            if (store.findRoot() != null) return refused(Refusal.ALREADY_EXISTS)
        } else {
            val parent = store.get(parentId) ?: return refused(Refusal.NOT_FOUND)
            val d = canManageChildActivity(parent, activity.parentId)
            if (d is Decision.Refused) return d
        }
        store.put(activity)
        return allowed()
    }

    /** 親による子の改変。Revision の CAS 付き。 */
    fun updateChild(parentId: ActivityId, updated: Activity, expectedRevision: Long): Decision {
        val parent = store.get(parentId) ?: return refused(Refusal.NOT_FOUND)
        val current = store.get(updated.id) ?: return refused(Refusal.NOT_FOUND)
        val d = canManageChildActivity(parent, current.parentId)
        if (d is Decision.Refused) return d
        if (updated.parentId != current.parentId) return refused(Refusal.NOT_PARENT_CHILD)
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        store.put(updated.copy(revision = current.revision + 1))
        return allowed()
    }

    /**
     * 自己改変。非 Root は承認済みの [ModificationRequest] が必要。
     * Root は親の承認を免除する (§3.4)。
     */
    fun updateSelf(updated: Activity, expectedRevision: Long, approval: ModificationRequest?): Decision {
        val current = store.get(updated.id) ?: return refused(Refusal.NOT_FOUND)
        if (updated.parentId != current.parentId) return refused(Refusal.NOT_PARENT_CHILD)
        if (needsApprovalForActivitySelfModification(current)) {
            val a = checkSelfApproval(
                approval = approval,
                target = EntityRef.Activity(current.id),
                expectedRevision = expectedRevision,
            )
            if (a is Decision.Refused) return a
        }
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        store.put(updated.copy(revision = current.revision + 1))
        return allowed()
    }

    fun deleteChild(parentId: ActivityId, childId: ActivityId): Decision {
        val parent = store.get(parentId) ?: return refused(Refusal.NOT_FOUND)
        val child = store.get(childId) ?: return refused(Refusal.NOT_FOUND)
        val d = canManageChildActivity(parent, child.parentId)
        if (d is Decision.Refused) return d
        if (store.childrenOf(childId).isNotEmpty()) return refused(Refusal.NOT_PARENT_CHILD)
        store.remove(childId)
        return allowed()
    }
}

class OrderManager(
    private val activities: ActivityStore,
    private val store: OrderStore,
) {
    fun get(id: OrderId): Order? = store.get(id)

    fun all(): List<Order> = store.all()

    fun ofActivity(activityId: ActivityId): List<Order> = store.ofActivity(activityId)

    fun childrenOf(parentId: OrderId): List<Order> = store.childrenOf(parentId)

    /** Activity 直下の Order を作成する。所属は Activity と一致させる (§4.1)。 */
    fun createTopLevel(activity: Activity, order: Order): Decision {
        if (activities.get(activity.id) == null) return refused(Refusal.NOT_FOUND)
        if (store.get(order.id) != null) return refused(Refusal.ALREADY_EXISTS)
        if (!order.isTopLevel) return refused(Refusal.NOT_PARENT_CHILD)
        val d = canActivityModifyOwnOrder(activity, order)
        if (d is Decision.Refused) return d
        store.put(order)
        return allowed()
    }

    /** 子 Order を作成する。親と同じ Activity に所属させる (§4.1)。 */
    fun createChild(parent: Order, order: Order): Decision {
        if (store.get(parent.id) == null) return refused(Refusal.NOT_FOUND)
        if (store.get(order.id) != null) return refused(Refusal.ALREADY_EXISTS)
        val d = canManageChildOrder(parent, order.parentId)
        if (d is Decision.Refused) return d
        val s = checkChildOrderSameActivity(parent, order.activityId)
        if (s is Decision.Refused) return s
        store.put(order)
        return allowed()
    }

    /** 親 Order による子の改変。Revision の CAS 付き。 */
    fun updateChild(parentId: OrderId, updated: Order, expectedRevision: Long): Decision {
        val parent = store.get(parentId) ?: return refused(Refusal.NOT_FOUND)
        val current = store.get(updated.id) ?: return refused(Refusal.NOT_FOUND)
        val d = canManageChildOrder(parent, current.parentId)
        if (d is Decision.Refused) return d
        if (updated.activityId != current.activityId || updated.parentId != current.parentId) {
            return refused(Refusal.NOT_SAME_ACTIVITY)
        }
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        store.put(updated.copy(revision = current.revision + 1))
        return allowed()
    }

    /** 自己改変には例外なく親の承認が必要 (§4.3)。 */
    fun updateSelf(updated: Order, expectedRevision: Long, approval: ModificationRequest?): Decision {
        val current = store.get(updated.id) ?: return refused(Refusal.NOT_FOUND)
        if (updated.activityId != current.activityId || updated.parentId != current.parentId) {
            return refused(Refusal.NOT_SAME_ACTIVITY)
        }
        val a = checkSelfApproval(
            approval = approval,
            target = EntityRef.Order(current.id),
            expectedRevision = expectedRevision,
        )
        if (a is Decision.Refused) return a
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        store.put(updated.copy(revision = current.revision + 1))
        return allowed()
    }
}

class TaskManager(
    private val orders: OrderStore,
    private val store: TaskStore,
) {
    fun get(id: TaskId): Task? = store.get(id)

    fun all(): List<Task> = store.all()

    fun ofOrder(orderId: OrderId): List<Task> = store.ofOrder(orderId)

    fun childrenOf(parentId: TaskId): List<Task> = store.childrenOf(parentId)

    /**
     * Order 直下の Task を作成する。Exec Perm は Order の Domain Bind 範囲内のみ
     * 割り当て可能 (§7.3 ORDER_TO_OWN_TASK_EXEC)。
     */
    fun create(order: Order, task: Task): Decision {
        if (orders.get(order.id) == null) return refused(Refusal.NOT_FOUND)
        if (store.get(task.id) != null) return refused(Refusal.ALREADY_EXISTS)
        if (task.orderId != order.id || task.parentId != null) return refused(Refusal.NOT_PARENT_CHILD)
        val d = checkBindAssignment(order, BindAssignment.ORDER_TO_OWN_TASK_EXEC, task.execPerms)
        if (d is Decision.Refused) return d
        store.put(task)
        return allowed()
    }

    /**
     * 子 Task を作成する。子 Task の改変権限・Bind 可否は未確定事項 (§13) のため、
     * ここでは構造 (同一 Order・親子関係) と Exec 範囲のみ検証する暫定実装。
     */
    fun createChild(parent: Task, task: Task): Decision {
        if (store.get(parent.id) == null) return refused(Refusal.NOT_FOUND)
        if (store.get(task.id) != null) return refused(Refusal.ALREADY_EXISTS)
        if (task.orderId != parent.orderId || task.parentId != parent.id) {
            return refused(Refusal.NOT_PARENT_CHILD)
        }
        val order = orders.get(parent.orderId) ?: return refused(Refusal.NOT_FOUND)
        val d = checkBindAssignment(order, BindAssignment.ORDER_TO_OWN_TASK_EXEC, task.execPerms)
        if (d is Decision.Refused) return d
        store.put(task)
        return allowed()
    }

    /** Task に Revision は無い (§5.3)。存在確認のみの置換 (暫定)。 */
    fun update(task: Task): Decision {
        if (store.get(task.id) == null) return refused(Refusal.NOT_FOUND)
        store.put(task)
        return allowed()
    }
}

class MessageService(
    private val store: MessageStore,
    private val deliveries: MessageDeliveryStore? = null,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
) {
    /**
     * §6.2 の送信権限を検証して配送する。関係情報 ([MessageRelation]) は
     * 呼び出し側 (Control Plane) が親子・所属関係から組み立てる。
     */
    fun send(message: Message, relation: MessageRelation = MessageRelation()): Decision {
        val d = canSendMessage(message.sender, message.recipient, relation)
        if (d is Decision.Refused) return d
        store.put(message)
        deliveries?.put(
            MessageDelivery(message.id, message.recipient, DeliveryStatus.QUEUED, java.time.Instant.now(clock)),
        )
        return allowed()
    }

    /**
     * 関係を Store から解決して送信する。送信側・受信側のいずれかが
     * 存在しない場合は [Refusal.NOT_FOUND] (検証不能 = fail-closed)。
     */
    fun sendResolved(
        message: Message,
        activities: ActivityStore,
        orders: OrderStore,
        tasks: TaskStore,
    ): Decision {
        val relation = resolveMessageRelation(message.sender, message.recipient, activities, orders, tasks)
            ?: return refused(Refusal.NOT_FOUND)
        return send(message, relation)
    }

    fun forRecipient(recipient: EntityRef): List<Message> = store.forRecipient(recipient)

    fun conversation(id: ConversationId): List<Message> = store.conversation(id)

    /**
     * 受信側の受領記録。未知の Message は拒否し、受領済みの再送は冪等に成功する
     * (at-least-once 配送の再送で二重扱いしない)。
     */
    fun acknowledge(messageId: MessageId): Decision {
        val deliveries = deliveries ?: return refused(Refusal.NOT_FOUND)
        val current = deliveries.get(messageId) ?: return refused(Refusal.NOT_FOUND)
        if (current.status == DeliveryStatus.DELIVERED) return allowed()
        deliveries.put(current.copy(status = DeliveryStatus.DELIVERED, updatedAt = java.time.Instant.now(clock)))
        return allowed()
    }

    fun deliveryOf(messageId: MessageId): MessageDelivery? = deliveries?.get(messageId)
}

class ModificationManager(
    private val store: ModificationStore,
    private val revisions: ModificationRevisionStore? = null,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
) {
    fun get(id: ModificationRequestId): ModificationRequest? = store.get(id)

    fun historyOf(id: ModificationRequestId): List<ModificationRevision> =
        revisions?.of(id) ?: emptyList()

    fun request(
        target: EntityRef,
        requester: EntityRef,
        approver: EntityRef,
        expectedRevision: Long,
        modification: Modification,
        reason: String,
    ): ModificationRequest {
        val request = ModificationRequest(
            id = ModificationRequestId(UUID.randomUUID().toString()),
            target = target,
            requester = requester,
            approver = approver,
            expectedRevision = expectedRevision,
            modification = modification,
            reason = reason,
            status = ModificationStatus.REQUESTED,
        )
        store.put(request)
        return request
    }

    /** 承認者本人のみ決定できる。REQUESTED 以外は遷移しない。 */
    fun decide(id: ModificationRequestId, approver: EntityRef, approved: Boolean): Decision {
        val current = store.get(id) ?: return refused(Refusal.NOT_FOUND)
        if (current.status != ModificationStatus.REQUESTED) return refused(Refusal.WRONG_STATUS)
        if (current.approver != approver) return refused(Refusal.NOT_APPROVER)
        val next = if (approved) ModificationStatus.APPROVED else ModificationStatus.REJECTED
        store.put(current.copy(status = next))
        revisions?.append(id, ModificationStatus.REQUESTED, next, java.time.Instant.now(clock))
        return allowed()
    }

    /**
     * 適用の記録。APPROVED かつ [currentRevision] が承認時の Revision と一致するときのみ。
     * 実際のエンティティ更新は各 Manager の update 系で行い、本関数は履歴のための遷移。
     */
    fun markApplied(id: ModificationRequestId, currentRevision: Long): Decision {
        val current = store.get(id) ?: return refused(Refusal.NOT_FOUND)
        if (current.status != ModificationStatus.APPROVED) return refused(Refusal.WRONG_STATUS)
        val r = checkModificationRevision(currentRevision, current.expectedRevision)
        if (r is Decision.Refused) return r
        store.put(current.copy(status = ModificationStatus.APPLIED))
        revisions?.append(id, ModificationStatus.APPROVED, ModificationStatus.APPLIED, java.time.Instant.now(clock))
        return allowed()
    }
}

private fun checkSelfApproval(
    approval: ModificationRequest?,
    target: EntityRef,
    expectedRevision: Long,
): Decision {
    if (approval == null) return refused(Refusal.SELF_MODIFICATION_NEEDS_APPROVAL)
    if (approval.status != ModificationStatus.APPROVED) return refused(Refusal.SELF_MODIFICATION_NEEDS_APPROVAL)
    if (approval.target != target) return refused(Refusal.SELF_MODIFICATION_NEEDS_APPROVAL)
    if (approval.expectedRevision != expectedRevision) return refused(Refusal.REVISION_MISMATCH)
    return allowed()
}
