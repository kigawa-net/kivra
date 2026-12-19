package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §7 の standalone 付与 (暫定運用則。§13 未確定のため)。
 *
 * 作成時の記録 ([Managers] の `recordBinding`) と同じ割り当て表に従うが、作成と
 * 切り離して後から権限を足す。[PermissionManager.grant] が範囲検証と記録だけを
 * 担うのに対し、こちらは Control Plane の操作として対象エンティティの権限集合
 * への書き戻し (revision 進行) まで行う。
 *
 * 暫定運用則 (fail-closed):
 * - granter は割り当て表の付与者種別 (Activity / Order) の実体でなければならない。
 * - target は割り当て表の付与先種別であり、granter と階層関係にあること
 *   (子の Activity / 直下の Order / 子の Order / 直下 Task・子 Task)。無関係な組は拒否し、
 *   親子・所属の付け替えはこの経路では行わない。
 * - [BindAssignment.ROOT_BOOTSTRAP] は Root 起動時の自己辺であり、起動経路に閉じる。
 *   standalone 付与では拒否する (`TASK_TO_CHILD_EXEC` は 2026-12-19 に廃止)。
 * - 範囲は [checkBindAssignment] で検証し、超過は拒否して何も書かない。
 *   Domain Bind と Scoped Bind は独立 (2026-12-19) のため holder 一貫性の検証は無い。
 *
 * 失効は [PermissionManager.revokeDetailed] + [RevocationService] の既存経路で
 * 辿れる (記録の assignment を残すため)。
 */
class GrantService(
    private val activities: ActivityStore,
    private val orders: OrderStore,
    private val tasks: TaskStore,
    private val bindings: BindingStore,
) {
    fun grant(
        granterRef: EntityRef,
        targetRef: EntityRef,
        assignment: BindAssignment,
        requested: Set<ExecPerm>,
        expectedRevision: Long,
    ): GrantDecision {
        if (requested.isEmpty()) return GrantDecision.Refused(Refusal.INVALID_MODIFICATION)
        val granterHolder: BindPermHolder = when (assignment) {
            BindAssignment.ACTIVITY_TO_CHILD_DOMAIN,
            BindAssignment.ACTIVITY_TO_CHILD_SCOPED,
            BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN,
            BindAssignment.ACTIVITY_TO_OWN_ORDER_SCOPED,
            -> {
                if (granterRef !is EntityRef.Activity) return GrantDecision.Refused(Refusal.INVALID_MODIFICATION)
                activities.get(granterRef.id) ?: return GrantDecision.Refused(Refusal.NOT_FOUND)
            }
            BindAssignment.ORDER_TO_CHILD_DOMAIN,
            BindAssignment.ORDER_TO_CHILD_SCOPED,
            BindAssignment.ORDER_TO_OWN_TASK_EXEC,
            -> {
                if (granterRef !is EntityRef.Order) return GrantDecision.Refused(Refusal.INVALID_MODIFICATION)
                orders.get(granterRef.id) ?: return GrantDecision.Refused(Refusal.NOT_FOUND)
            }
            BindAssignment.ROOT_BOOTSTRAP,
            -> return GrantDecision.Refused(Refusal.INVALID_MODIFICATION)
        }
        val check = checkBindAssignment(granterHolder, assignment, requested)
        if (check is Decision.Refused) return GrantDecision.Refused(check.reason)
        return when (assignment) {
            BindAssignment.ACTIVITY_TO_CHILD_DOMAIN,
            BindAssignment.ACTIVITY_TO_CHILD_SCOPED,
            -> grantToChildActivity(granterRef as EntityRef.Activity, targetRef, assignment, requested, expectedRevision)
            BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN,
            BindAssignment.ACTIVITY_TO_OWN_ORDER_SCOPED,
            -> grantToOwnOrder(granterRef as EntityRef.Activity, targetRef, assignment, requested, expectedRevision)
            BindAssignment.ORDER_TO_CHILD_DOMAIN,
            BindAssignment.ORDER_TO_CHILD_SCOPED,
            -> grantToChildOrder(granterRef as EntityRef.Order, targetRef, assignment, requested, expectedRevision)
            BindAssignment.ORDER_TO_OWN_TASK_EXEC ->
                grantToOwnTask(granterRef as EntityRef.Order, targetRef, assignment, requested, expectedRevision)
            BindAssignment.ROOT_BOOTSTRAP,
            -> GrantDecision.Refused(Refusal.INVALID_MODIFICATION)
        }
    }

    private fun record(
        granterRef: EntityRef,
        targetRef: EntityRef,
        assignment: BindAssignment,
        requested: Set<ExecPerm>,
    ): GrantDecision.Granted =
        GrantDecision.Granted(bindings.record(PermissionBinding(null, granterRef, targetRef, assignment, requested)))

    private fun grantToChildActivity(
        granterRef: EntityRef.Activity,
        targetRef: EntityRef,
        assignment: BindAssignment,
        requested: Set<ExecPerm>,
        expectedRevision: Long,
    ): GrantDecision {
        if (targetRef !is EntityRef.Activity) return GrantDecision.Refused(Refusal.INVALID_MODIFICATION)
        val current = activities.get(targetRef.id) ?: return GrantDecision.Refused(Refusal.NOT_FOUND)
        if (current.parentId != granterRef.id) return GrantDecision.Refused(Refusal.NOT_PARENT_CHILD)
        val revision = checkModificationRevision(current.revision, expectedRevision)
        if (revision is Decision.Refused) return GrantDecision.Refused(revision.reason)
        val updated = when (assignment) {
            BindAssignment.ACTIVITY_TO_CHILD_DOMAIN ->
                current.copy(domainBindPerms = current.domainBindPerms + DomainBindPerm(requested))
            else ->
                current.copy(scopedBindPerms = current.scopedBindPerms + ScopedBindPerm(requested))
        }
        activities.put(updated.copy(revision = current.revision + 1))
        return record(granterRef, targetRef, assignment, requested)
    }

    private fun grantToOwnOrder(
        granterRef: EntityRef.Activity,
        targetRef: EntityRef,
        assignment: BindAssignment,
        requested: Set<ExecPerm>,
        expectedRevision: Long,
    ): GrantDecision {
        if (targetRef !is EntityRef.Order) return GrantDecision.Refused(Refusal.INVALID_MODIFICATION)
        val current = orders.get(targetRef.id) ?: return GrantDecision.Refused(Refusal.NOT_FOUND)
        if (current.activityId != granterRef.id || !current.isTopLevel) {
            return GrantDecision.Refused(Refusal.NOT_SAME_ACTIVITY)
        }
        val revision = checkModificationRevision(current.revision, expectedRevision)
        if (revision is Decision.Refused) return GrantDecision.Refused(revision.reason)
        val updated = when (assignment) {
            BindAssignment.ACTIVITY_TO_OWN_ORDER_DOMAIN ->
                current.copy(domainBindPerms = current.domainBindPerms + DomainBindPerm(requested))
            else ->
                current.copy(scopedBindPerms = current.scopedBindPerms + ScopedBindPerm(requested))
        }
        orders.put(updated.copy(revision = current.revision + 1))
        return record(granterRef, targetRef, assignment, requested)
    }

    private fun grantToChildOrder(
        granterRef: EntityRef.Order,
        targetRef: EntityRef,
        assignment: BindAssignment,
        requested: Set<ExecPerm>,
        expectedRevision: Long,
    ): GrantDecision {
        if (targetRef !is EntityRef.Order) return GrantDecision.Refused(Refusal.INVALID_MODIFICATION)
        val current = orders.get(targetRef.id) ?: return GrantDecision.Refused(Refusal.NOT_FOUND)
        if (current.parentId != granterRef.id) return GrantDecision.Refused(Refusal.NOT_PARENT_CHILD)
        val revision = checkModificationRevision(current.revision, expectedRevision)
        if (revision is Decision.Refused) return GrantDecision.Refused(revision.reason)
        val updated = when (assignment) {
            BindAssignment.ORDER_TO_CHILD_DOMAIN ->
                current.copy(domainBindPerms = current.domainBindPerms + DomainBindPerm(requested))
            else ->
                current.copy(scopedBindPerms = current.scopedBindPerms + ScopedBindPerm(requested))
        }
        orders.put(updated.copy(revision = current.revision + 1))
        return record(granterRef, targetRef, assignment, requested)
    }

    private fun grantToOwnTask(
        granterRef: EntityRef.Order,
        targetRef: EntityRef,
        assignment: BindAssignment,
        requested: Set<ExecPerm>,
        expectedRevision: Long,
    ): GrantDecision {
        if (targetRef !is EntityRef.Task) return GrantDecision.Refused(Refusal.INVALID_MODIFICATION)
        val current = tasks.get(targetRef.id) ?: return GrantDecision.Refused(Refusal.NOT_FOUND)
        // 直下 Task・子 Task とも Order が付与する (2026-12-19。TASK_TO_CHILD_EXEC 廃止)。
        if (current.orderId != granterRef.id) {
            return GrantDecision.Refused(Refusal.NOT_PARENT_CHILD)
        }
        val revision = checkModificationRevision(current.revision, expectedRevision)
        if (revision is Decision.Refused) return GrantDecision.Refused(revision.reason)
        tasks.put(current.copy(execPerms = current.execPerms + requested, revision = current.revision + 1))
        return record(granterRef, targetRef, assignment, requested)
    }
}

sealed interface GrantDecision {
    data class Granted(val binding: PermissionBinding) : GrantDecision
    data class Refused(val reason: Refusal) : GrantDecision
}
