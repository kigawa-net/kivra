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
class ActivityManager(private val store: ActivityStore, private val bindings: BindingStore? = null) {
    fun get(id: ActivityId): Activity? = store.get(id)

    fun all(): List<Activity> = store.all()

    fun childrenOf(parentId: ActivityId): List<Activity> = store.childrenOf(parentId)

    fun ofProject(projectId: String): List<Activity> = store.ofProject(projectId)

    /** Root (親なし) または子を作成する。Root は全体で1つのみ (§2)。子は親と同じ projectId を持つ。 */
    fun create(activity: Activity): Decision {
        if (store.get(activity.id) != null) return refused(Refusal.ALREADY_EXISTS)
        val parentId = activity.parentId
        if (parentId == null) {
            if (store.findRoot() != null) return refused(Refusal.ALREADY_EXISTS)
        } else {
            val parent = store.get(parentId) ?: return refused(Refusal.NOT_FOUND)
            val d = canManageChildActivity(parent, activity.parentId)
            if (d is Decision.Refused) return d
            val p = checkChildProject(parent, activity.projectId)
            if (p is Decision.Refused) return p
        }
        // holder 一貫性 (Scoped ⊆ Domain) は Root・子とも作成時に検証する (§19 Bind Perm の詳細)。
        val c = checkBindConsistency(activity.domainExecPerms(), activity.scopedExecPerms())
        if (c is Decision.Refused) return c
        // 実行設定の検証 (polling の intervalSeconds は 5〜3600 の整数。§19 Operation の種類)。
        val o = validateOperationConfig(activity.operation)
        if (o is Decision.Refused) return o
        store.put(activity)
        if (parentId == null) {
            // Root の初期権限の創世記録 (2026-12-09 に確定): 親がいないため検証対象がなく、
            // 作成を許可された運営者の主張をそのまま残す。発行元は最初のブートストラップ操作。
            // granter = target = Root の自己辺であり、失効カスケードは全体に及ぶ (§7.6 の均一適用)。
            bindings.recordBinding(
                EntityRef.Activity(activity.id), EntityRef.Activity(activity.id),
                BindAssignment.ROOT_BOOTSTRAP, activity.allBoundExecPerms(),
            )
        }
        if (parentId != null) {
            bindings.recordBinding(
                EntityRef.Activity(parentId), EntityRef.Activity(activity.id),
                BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, activity.domainExecPerms(),
            )
            bindings.recordBinding(
                EntityRef.Activity(parentId), EntityRef.Activity(activity.id),
                BindAssignment.ACTIVITY_TO_CHILD_SCOPED, activity.scopedExecPerms(),
            )
        }
        return allowed()
    }

    /** 親による子の改変。Revision の CAS 付き。 */
    fun updateChild(parentId: ActivityId, updated: Activity, expectedRevision: Long): Decision {
        val parent = store.get(parentId) ?: return refused(Refusal.NOT_FOUND)
        val current = store.get(updated.id) ?: return refused(Refusal.NOT_FOUND)
        val d = canManageChildActivity(parent, current.parentId)
        if (d is Decision.Refused) return d
        if (updated.parentId != current.parentId) return refused(Refusal.NOT_PARENT_CHILD)
        val c = checkBindConsistency(updated.domainExecPerms(), updated.scopedExecPerms())
        if (c is Decision.Refused) return c
        val t = checkActivityStatusTransition(current.status, updated.status)
        if (t is Decision.Refused) return t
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
        val c = checkBindConsistency(updated.domainExecPerms(), updated.scopedExecPerms())
        if (c is Decision.Refused) return c
        val t = checkActivityStatusTransition(current.status, updated.status)
        if (t is Decision.Refused) return t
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
        bindings?.purgeEntity(EntityRef.Activity(childId))
        return allowed()
    }

    /**
     * 自己削除。承認済みの DELETE 改変要求との紐付けで検証する (親の承認)。
     * Root は単一 Root 則 (§2) のため削除不可。子の参照 (所属 Order) が残る
     * 場合は呼び出し側 (Control Plane) が先に拒否する。割り当て記録は掃除する。
     */
    fun deleteSelf(id: ActivityId, expectedRevision: Long, approval: ModificationRequest?): Decision {
        val current = store.get(id) ?: return refused(Refusal.NOT_FOUND)
        if (current.isRoot) return refused(Refusal.INVALID_MODIFICATION)
        val a = checkSelfApproval(approval, EntityRef.Activity(id), expectedRevision)
        if (a is Decision.Refused) return a
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        if (store.childrenOf(id).isNotEmpty()) return refused(Refusal.NOT_PARENT_CHILD)
        store.remove(id)
        bindings?.purgeEntity(EntityRef.Activity(id))
        return allowed()
    }

    /**
     * Control Plane による operation 定義の運転調整 (種別・設定の変更)。
     * 対象の自己改変ではなく親の承認も要さない (RevocationService と同じ整理)。
     * 種別・設定は省略可 (省略側は現状維持)。Revision の CAS 付きで更新後に +1 する。
     */
    fun updateOperation(id: ActivityId, kind: String?, config: Map<String, String>?, expectedRevision: Long): Decision {
        val current = store.get(id) ?: return refused(Refusal.NOT_FOUND)
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        val nextKind = kind ?: current.operation.kind
        if (nextKind.isBlank()) return refused(Refusal.INVALID_MODIFICATION)
        val nextConfig = config ?: current.operation.config
        val o = validateOperationConfig(OperationDefinition(kind = nextKind, config = nextConfig))
        if (o is Decision.Refused) return o
        store.put(
            current.copy(
                operation = OperationDefinition(kind = nextKind, config = nextConfig),
                revision = current.revision + 1,
            ),
        )
        return allowed()
    }
}

class OrderManager(
    private val activities: ActivityStore,
    private val store: OrderStore,
    private val bindings: BindingStore? = null,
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
        val c = checkBindConsistency(order.domainExecPerms(), order.scopedExecPerms())
        if (c is Decision.Refused) return c
        store.put(order)
        bindings.recordBinding(
            EntityRef.Activity(activity.id), EntityRef.Order(order.id),
            BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN, order.domainExecPerms(),
        )
        bindings.recordBinding(
            EntityRef.Activity(activity.id), EntityRef.Order(order.id),
            BindAssignment.ACTIVITY_TO_OWN_ORDER_SCOPED, order.scopedExecPerms(),
        )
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
        val c = checkBindConsistency(order.domainExecPerms(), order.scopedExecPerms())
        if (c is Decision.Refused) return c
        store.put(order)
        bindings.recordBinding(
            EntityRef.Order(parent.id), EntityRef.Order(order.id),
            BindAssignment.ORDER_TO_CHILD_DOMAIN, order.domainExecPerms(),
        )
        bindings.recordBinding(
            EntityRef.Order(parent.id), EntityRef.Order(order.id),
            BindAssignment.ORDER_TO_CHILD_SCOPED, order.scopedExecPerms(),
        )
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
        val c = checkBindConsistency(updated.domainExecPerms(), updated.scopedExecPerms())
        if (c is Decision.Refused) return c
        val t = checkOrderStatusTransition(current.status, updated.status)
        if (t is Decision.Refused) return t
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
        val c = checkBindConsistency(updated.domainExecPerms(), updated.scopedExecPerms())
        if (c is Decision.Refused) return c
        val t = checkOrderStatusTransition(current.status, updated.status)
        if (t is Decision.Refused) return t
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

    /**
     * 親 Order による子の削除 (leaf のみ)。子の参照 (直下 Task・依存辺) が残る
     * 場合は呼び出し側 (Control Plane) が先に拒否する。DB の FK は RESTRICT のため、
     * ここでは同種の子の有無だけを検証する。割り当て記録は掃除する。
     */
    fun deleteChild(parentId: OrderId, childId: OrderId): Decision {
        val parent = store.get(parentId) ?: return refused(Refusal.NOT_FOUND)
        val child = store.get(childId) ?: return refused(Refusal.NOT_FOUND)
        val d = canManageChildOrder(parent, child.parentId)
        if (d is Decision.Refused) return d
        if (store.childrenOf(childId).isNotEmpty()) return refused(Refusal.NOT_PARENT_CHILD)
        store.remove(childId)
        bindings?.purgeEntity(EntityRef.Order(childId))
        return allowed()
    }

    /**
     * 自己削除。承認済みの DELETE 改変要求との紐付けで検証する (親の承認:
     * トップレベルは所属 Activity、子は親 Order)。トップレベルも改変フロー
     * では削除できる (直接削除の 400 は親→子の経路のみ)。子の参照 (直下 Task・
     * 依存辺) が残る場合は呼び出し側 (Control Plane) が先に拒否する。
     * 割り当て記録は掃除する。
     */
    fun deleteSelf(id: OrderId, expectedRevision: Long, approval: ModificationRequest?): Decision {
        val current = store.get(id) ?: return refused(Refusal.NOT_FOUND)
        val a = checkSelfApproval(approval, EntityRef.Order(id), expectedRevision)
        if (a is Decision.Refused) return a
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        if (store.childrenOf(id).isNotEmpty()) return refused(Refusal.NOT_PARENT_CHILD)
        store.remove(id)
        bindings?.purgeEntity(EntityRef.Order(id))
        return allowed()
    }
}

class TaskManager(
    private val orders: OrderStore,
    private val store: TaskStore,
    private val bindings: BindingStore? = null,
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
        bindings.recordBinding(
            EntityRef.Order(order.id), EntityRef.Task(task.id),
            BindAssignment.ORDER_TO_OWN_TASK_EXEC, task.execPerms,
        )
        return allowed()
    }

    /**
     * 子 Task を作成する。Exec は親 Task からの委譲であり、親の Exec の
     * 部分集合でなければならない (2026-12-09 に確定)。Order の Domain 範囲
     * との照合も残す (多層防御。親の Exec 自体が Order 範囲内のため、
     * 通常は親の検証がより厳しい)。割り当て元は親 Task として記録し、
     * 上位の失効が親子関係を辿って連鎖する (§7.6)。
     */
    fun createChild(parent: Task, task: Task): Decision {
        if (store.get(parent.id) == null) return refused(Refusal.NOT_FOUND)
        if (store.get(task.id) != null) return refused(Refusal.ALREADY_EXISTS)
        val d = canManageChildTask(parent, task.parentId)
        if (d is Decision.Refused) return d
        if (task.orderId != parent.orderId) {
            return refused(Refusal.NOT_PARENT_CHILD)
        }
        val t = checkTaskChildExecAssignment(parent, task.execPerms)
        if (t is Decision.Refused) return t
        val order = orders.get(parent.orderId) ?: return refused(Refusal.NOT_FOUND)
        val b = checkBindAssignment(order, BindAssignment.ORDER_TO_OWN_TASK_EXEC, task.execPerms)
        if (b is Decision.Refused) return b
        store.put(task)
        bindings.recordBinding(
            EntityRef.Task(parent.id), EntityRef.Task(task.id),
            BindAssignment.TASK_TO_CHILD_EXEC, task.execPerms,
        )
        return allowed()
    }

    /** 親 Task による直接の子の改変。親子の付け替え・所属 Order の変更は不可。Revision の CAS 付き。 */
    fun updateChild(parentId: TaskId, updated: Task, expectedRevision: Long): Decision {
        val parent = store.get(parentId) ?: return refused(Refusal.NOT_FOUND)
        val current = store.get(updated.id) ?: return refused(Refusal.NOT_FOUND)
        val d = canManageChildTask(parent, current.parentId)
        if (d is Decision.Refused) return d
        if (updated.orderId != current.orderId || updated.parentId != current.parentId) {
            return refused(Refusal.NOT_PARENT_CHILD)
        }
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        store.put(updated.copy(revision = current.revision + 1))
        return allowed()
    }

    /** 自己改変には例外なく親の承認が必要。承認は承認済み要求との紐付けで検証する。 */
    fun updateSelf(updated: Task, expectedRevision: Long, approval: ModificationRequest?): Decision {
        val current = store.get(updated.id) ?: return refused(Refusal.NOT_FOUND)
        if (updated.orderId != current.orderId || updated.parentId != current.parentId) {
            return refused(Refusal.NOT_PARENT_CHILD)
        }
        if (needsApprovalForTaskSelfModification()) {
            val a = checkSelfApproval(
                approval = approval,
                target = EntityRef.Task(current.id),
                expectedRevision = expectedRevision,
            )
            if (a is Decision.Refused) return a
        }
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        store.put(updated.copy(revision = current.revision + 1))
        return allowed()
    }

    /**
     * 親 Task による子の削除 (leaf のみ)。子の参照 (実行 Run・依存辺) が残る
     * 場合は呼び出し側 (Control Plane) が先に拒否する。DB の FK は RESTRICT のため、
     * ここでは同種の子の有無だけを検証する。割り当て記録は掃除する。
     */
    fun deleteChild(parentId: TaskId, childId: TaskId): Decision {
        val parent = store.get(parentId) ?: return refused(Refusal.NOT_FOUND)
        val child = store.get(childId) ?: return refused(Refusal.NOT_FOUND)
        val d = canManageChildTask(parent, child.parentId)
        if (d is Decision.Refused) return d
        if (store.childrenOf(childId).isNotEmpty()) return refused(Refusal.NOT_PARENT_CHILD)
        store.remove(childId)
        bindings?.purgeEntity(EntityRef.Task(childId))
        return allowed()
    }

    /**
     * 自己削除。承認済みの DELETE 改変要求との紐付けで検証する (親の承認:
     * 子は親 Task、トップレベルは所属 Order)。子の参照 (実行 Run・依存辺) が
     * 残る場合は呼び出し側 (Control Plane) が先に拒否する。割り当て記録は掃除する。
     */
    fun deleteSelf(id: TaskId, expectedRevision: Long, approval: ModificationRequest?): Decision {
        val current = store.get(id) ?: return refused(Refusal.NOT_FOUND)
        val a = checkSelfApproval(approval, EntityRef.Task(id), expectedRevision)
        if (a is Decision.Refused) return a
        val r = checkModificationRevision(current.revision, expectedRevision)
        if (r is Decision.Refused) return r
        if (store.childrenOf(id).isNotEmpty()) return refused(Refusal.NOT_PARENT_CHILD)
        store.remove(id)
        bindings?.purgeEntity(EntityRef.Task(id))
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
     *
     * 同一 [MessageId] の二重送信は [Refusal.ALREADY_EXISTS] で拒否し、
     * 何も書かない (at-least-once 再送時の重複排除。内容の一致は問わない)。
     */
    fun send(message: Message, relation: MessageRelation = MessageRelation()): Decision {
        val d = canSendMessage(message.sender, message.recipient, relation)
        if (d is Decision.Refused) return d
        if (store.get(message.id) != null) return refused(Refusal.ALREADY_EXISTS)
        if (deliveries?.get(message.id) != null) return refused(Refusal.ALREADY_EXISTS)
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
     * 未受領 (QUEUED) の再送候補を受信者ごとに読み出す (at-least-once 再送の読み口)。
     * 配送記録のない構成では空を返す。配送記録だけあり本文がない行は
     * 辿れないため除く (fail-closed の読み捨て: 呼び側が照合で検出する)。
     * 順序はストアの配送順 ([inDeliveryOrder]) に従う。
     */
    fun pendingFor(recipient: EntityRef): List<Message> {
        val deliveries = deliveries ?: return emptyList()
        val queued = deliveries.byRecipient(recipient)
            .filter { it.status == DeliveryStatus.QUEUED }
            .mapNotNull { store.get(it.messageId) }
        return queued.inDeliveryOrder()
    }

    /**
     * 単一 Message の再送可否。再送自体 (外部への再放出) は呼び側が行い、
     * ここでは QUEUED の確認だけする: 未知は [Refusal.NOT_FOUND]、
     * 受領済みは [Refusal.WRONG_STATUS] で拒否する。
     */
    fun redeliver(messageId: MessageId): Decision {
        val deliveries = deliveries ?: return refused(Refusal.NOT_FOUND)
        val current = deliveries.get(messageId) ?: return refused(Refusal.NOT_FOUND)
        if (current.status != DeliveryStatus.QUEUED) return refused(Refusal.WRONG_STATUS)
        if (store.get(messageId) == null) return refused(Refusal.NOT_FOUND)
        return allowed()
    }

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

    fun byTarget(target: EntityRef): List<ModificationRequest> = store.byTarget(target)

    fun all(): List<ModificationRequest> = store.all()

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

/**
 * 割り当ての記録 (record-only)。検証は行わない: 作成経路の検証は従来通りであり
 * (Task の Exec のみ範囲検証、Order / Activity の Bind は operator 指定を verbatim 保存)、
 * ここでは成功した作成の割り当て元を残すだけである (§7.6 割り当て元の記録)。
 * store 未配線・空集合のときは何もしない。
 */
private fun BindingStore?.recordBinding(
    granter: EntityRef,
    target: EntityRef,
    assignment: BindAssignment,
    perms: Set<ExecPerm>,
) {
    if (this == null || perms.isEmpty()) return
    record(PermissionBinding(id = null, granter = granter, target = target, assignment = assignment, perms = perms))
}
