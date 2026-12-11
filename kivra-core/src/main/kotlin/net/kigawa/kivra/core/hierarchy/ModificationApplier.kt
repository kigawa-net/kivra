package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §8 承認済み改変の適用。
 *
 * [ModificationManager] が承認の有効性 (承認者・状態) を、その適用がこの
 * クラスが対象エンティティへの書き戻しを担う。手順:
 * 1. 要求は APPROVED でなければ適用しない ([Refusal.WRONG_STATUS])。
 * 2. 対象の現 revision が承認時の [ModificationRequest.expectedRevision] と
 *    一致しなければ適用しない (承認後の差し替え防止)。
 * 3. [Modification.kind] は UPDATE か DELETE。UPDATE の対象パスは閉じた集合
 *    (Activity: name/description/status、Order: title/description/status、
 *    Task: title/description/status)。
 *    DELETE は自己削除として適用する (承認済み要求との紐付けで親の承認を検証し、
 *    Root は削除不可、leaf のみ、他種の参照が残れば拒否する)。
 *    CREATE_CHILD・未知パスは [Refusal.INVALID_MODIFICATION]。
 * 4. 適用後に revision を進め (UPDATE のみ。DELETE は行自体が消える)、
 *    要求を APPLIED に遷移させる。
 *
 * テキストの妥当性は [validateText] (空でないこと等) に委ねる。
 */
class ModificationApplier(
    private val activities: ActivityStore,
    private val orders: OrderStore,
    private val modifications: ModificationManager,
    private val tasks: TaskStore,
    private val validateText: (String) -> Boolean = { it.isNotBlank() },
    /** 割り当て記録の掃除 (DELETE 用)。他種の参照ガード (DELETE 用)。未配線時は DELETE を fail-closed で拒否する。 */
    private val bindings: BindingStore? = null,
    private val runManager: TaskRunManager? = null,
    private val dependencies: DependencyService? = null,
) {
    fun apply(id: ModificationRequestId): Decision {
        val request = modifications.get(id) ?: return refused(Refusal.NOT_FOUND)
        if (request.status != ModificationStatus.APPROVED) return refused(Refusal.WRONG_STATUS)
        return when (request.modification.kind) {
            ModificationKind.UPDATE -> applyUpdate(request.target, request)
            ModificationKind.DELETE -> applyDelete(request.target, request)
            ModificationKind.CREATE_CHILD -> refused(Refusal.INVALID_MODIFICATION)
        }
    }

    private fun applyUpdate(target: EntityRef, request: ModificationRequest): Decision = when (target) {
        is EntityRef.Activity -> applyToActivity(target.id, request)
        is EntityRef.Order -> applyToOrder(target.id, request)
        is EntityRef.Task -> applyToTask(target.id, request)
    }

    /**
     * 承認済み DELETE 要求の適用。要求自体が承認 (APPROVED・対象・Revision 一致)
     * であり、Manager の deleteSelf にそのまま渡す。適用前に他種の参照
     * (直接削除と同じガード: Activity は所属 Order、Order は直下 Task・依存辺、
     * Task は実行 Run・依存辺) が残れば拒否する。Message・改変要求は履歴として残し、
     * 割り当て記録は Manager が掃除する。
     */
    private fun applyDelete(target: EntityRef, request: ModificationRequest): Decision {
        val runs = runManager ?: return refused(Refusal.INVALID_MODIFICATION)
        val deps = dependencies ?: return refused(Refusal.INVALID_MODIFICATION)
        return when (target) {
            is EntityRef.Activity -> {
                if (orders.ofActivity(target.id).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
                val d = ActivityManager(activities, bindings).deleteSelf(target.id, request.expectedRevision, request)
                if (d is Decision.Refused) return d
                modifications.markApplied(request.id, request.expectedRevision)
            }
            is EntityRef.Order -> {
                if (tasks.ofOrder(target.id).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
                if (deps.orderDependenciesOf(target.id).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
                if (deps.orderDependentsOf(target.id).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
                val d = OrderManager(activities, orders, bindings).deleteSelf(target.id, request.expectedRevision, request)
                if (d is Decision.Refused) return d
                modifications.markApplied(request.id, request.expectedRevision)
            }
            is EntityRef.Task -> {
                if (runs.runsOf(target.id).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
                if (deps.taskDependenciesOf(target.id).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
                if (deps.taskDependentsOf(target.id).isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
                val d = TaskManager(orders, tasks, bindings).deleteSelf(target.id, request.expectedRevision, request)
                if (d is Decision.Refused) return d
                modifications.markApplied(request.id, request.expectedRevision)
            }
        }
    }

    private fun applyToActivity(id: ActivityId, request: ModificationRequest): Decision {
        val current = activities.get(id) ?: return refused(Refusal.NOT_FOUND)
        val revisionCheck = checkModificationRevision(current.revision, request.expectedRevision)
        if (revisionCheck is Decision.Refused) return revisionCheck
        val updated = when (request.modification.targetPath) {
            "name" -> current.copy(name = validated(request) ?: return refused(Refusal.INVALID_MODIFICATION))
            "description" -> current.copy(description = validated(request) ?: return refused(Refusal.INVALID_MODIFICATION))
            "status" -> {
                val next = enumValueOf<ActivityStatus>(request) ?: return refused(Refusal.INVALID_MODIFICATION)
                val t = checkActivityStatusTransition(current.status, next)
                if (t is Decision.Refused) return t
                current.copy(status = next)
            }
            else -> return refused(Refusal.INVALID_MODIFICATION)
        }
        activities.put(updated.copy(revision = current.revision + 1))
        return modifications.markApplied(request.id, request.expectedRevision)
    }

    private fun applyToOrder(id: OrderId, request: ModificationRequest): Decision {
        val current = orders.get(id) ?: return refused(Refusal.NOT_FOUND)
        val revisionCheck = checkModificationRevision(current.revision, request.expectedRevision)
        if (revisionCheck is Decision.Refused) return revisionCheck
        val updated = when (request.modification.targetPath) {
            "title" -> current.copy(title = validated(request) ?: return refused(Refusal.INVALID_MODIFICATION))
            "description" -> current.copy(description = validated(request) ?: return refused(Refusal.INVALID_MODIFICATION))
            "status" -> {
                val next = enumValueOf<OrderStatus>(request) ?: return refused(Refusal.INVALID_MODIFICATION)
                val t = checkOrderStatusTransition(current.status, next)
                if (t is Decision.Refused) return t
                current.copy(status = next)
            }
            else -> return refused(Refusal.INVALID_MODIFICATION)
        }
        orders.put(updated.copy(revision = current.revision + 1))
        return modifications.markApplied(request.id, request.expectedRevision)
    }

    private fun applyToTask(id: TaskId, request: ModificationRequest): Decision {
        val current = tasks.get(id) ?: return refused(Refusal.NOT_FOUND)
        val revisionCheck = checkModificationRevision(current.revision, request.expectedRevision)
        if (revisionCheck is Decision.Refused) return revisionCheck
        val updated = when (request.modification.targetPath) {
            "title" -> current.copy(title = validated(request) ?: return refused(Refusal.INVALID_MODIFICATION))
            "description" -> current.copy(description = validated(request) ?: return refused(Refusal.INVALID_MODIFICATION))
            "status" -> current.copy(status = enumValueOf<TaskStatus>(request) ?: return refused(Refusal.INVALID_MODIFICATION))
            else -> return refused(Refusal.INVALID_MODIFICATION)
        }
        tasks.put(updated.copy(revision = current.revision + 1))
        return modifications.markApplied(request.id, request.expectedRevision)
    }

    private fun validated(request: ModificationRequest): String? =
        request.modification.newValue.takeIf { validateText(it) }

    private inline fun <reified E : Enum<E>> enumValueOf(request: ModificationRequest): E? = try {
        java.lang.Enum.valueOf(E::class.java, request.modification.newValue)
    } catch (_: IllegalArgumentException) {
        null
    }
}
