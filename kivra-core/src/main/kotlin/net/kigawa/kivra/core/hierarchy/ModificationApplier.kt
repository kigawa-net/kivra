package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §8 承認済み改変の適用。
 *
 * [ModificationManager] が承認の有効性 (承認者・状態) を、その適用がこの
 * クラスが対象エンティティへの書き戻しを担う。手順:
 * 1. 要求は APPROVED でなければ適用しない ([Refusal.WRONG_STATUS])。
 * 2. 対象の現 revision が承認時の [ModificationRequest.expectedRevision] と
 *    一致しなければ適用しない (承認後の差し替え防止)。
 * 3. [Modification.kind] は UPDATE のみ。対象パスは閉じた集合
 *    (Activity: name/description/status、Order: title/description/status、
 *    Task: title/description/status)。
 *    それ以外は [Refusal.INVALID_MODIFICATION]。
 * 4. 適用後に revision を進め、要求を APPLIED に遷移させる。
 *
 * テキストの妥当性は [validateText] (空でないこと等) に委ねる。
 */
class ModificationApplier(
    private val activities: ActivityStore,
    private val orders: OrderStore,
    private val modifications: ModificationManager,
    private val tasks: TaskStore,
    private val validateText: (String) -> Boolean = { it.isNotBlank() },
) {
    fun apply(id: ModificationRequestId): Decision {
        val request = modifications.get(id) ?: return refused(Refusal.NOT_FOUND)
        if (request.status != ModificationStatus.APPROVED) return refused(Refusal.WRONG_STATUS)
        if (request.modification.kind != ModificationKind.UPDATE) return refused(Refusal.INVALID_MODIFICATION)
        return when (val target = request.target) {
            is EntityRef.Activity -> applyToActivity(target.id, request)
            is EntityRef.Order -> applyToOrder(target.id, request)
            is EntityRef.Task -> applyToTask(target.id, request)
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
