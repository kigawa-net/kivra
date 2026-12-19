package net.kigawa.kivra.core.hierarchy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 基本設計仕様 §8 承認済み改変の適用。
 *
 * [ModificationManager] が承認の有効性 (承認者・状態) を、その適用がこの
 * クラスが対象エンティティへの書き戻しを担う。手順:
 * 1. 要求は APPROVED でなければ適用しない ([Refusal.WRONG_STATUS])。
 * 2. 対象の現 revision が承認時の [ModificationRequest.expectedRevision] と
 *    一致しなければ適用しない (承認後の差し替え防止)。
 * 3. [Modification.kind] は UPDATE・DELETE・CREATE_CHILD。UPDATE の対象パスは閉じた集合
 *    (Activity: name/description/status、Order: title/description/status、
 *    Task: title/description/status)。
 *    DELETE は自己削除として適用する (承認済み要求との紐付けで親の承認を検証し、
 *    Root は削除不可、leaf のみ、他種の参照が残れば拒否する)。
 *    CREATE_CHILD は子定義を JSON で [Modification.newValue] に格納して適用する
 *    (2026-12-19 確定)。親 ID 系 (parentId / activityId / orderId) は要求に含めず、
 *    改変対象から導出す。親種別ごとの固定スキーマ、未知のキーは拒否する。
 *    未知パスは [Refusal.INVALID_MODIFICATION]。
 * 4. 適用後に revision を進め (UPDATE/CREATE_CHILD は改変対象の親、DELETE は行自体が消える)、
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
            ModificationKind.CREATE_CHILD -> applyCreateChild(request.target, request)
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

    /**
     * 承認済み CREATE_CHILD 要求の適用 (2026-12-19 確定)。子定義は
     * [Modification.newValue] の JSON で、親 ID 系 (parentId / activityId / orderId) は
     * 要求に含めず改変対象から導出す。親種別ごとの固定スキーマ (Activity: name/type/operation、
     * Order: title、Task: title/execPerms。description は共通で任意)。
     * 子の生成と検証は通常の作成処理 ([ActivityManager.create] / [OrderManager.createChild] /
     * [TaskManager.createChild]) に通し、同じ検証を通す (子 Task の Exec 付与は Order が行う)。
     * 適用後は改変対象 (親) の revision を進める。
     */
    private fun applyCreateChild(target: EntityRef, request: ModificationRequest): Decision {
        if (request.modification.targetPath.isNotEmpty()) return refused(Refusal.INVALID_MODIFICATION)
        return when (target) {
            is EntityRef.Activity -> createChildActivity(target.id, request)
            is EntityRef.Order -> createChildOrder(target.id, request)
            is EntityRef.Task -> createChildTask(target.id, request)
        }
    }

    private fun createChildActivity(id: ActivityId, request: ModificationRequest): Decision {
        val parent = activities.get(id) ?: return refused(Refusal.NOT_FOUND)
        val revisionCheck = checkModificationRevision(parent.revision, request.expectedRevision)
        if (revisionCheck is Decision.Refused) return revisionCheck
        val payload = childPayload(request, setOf("name", "type", "description", "operationKind", "operationConfig"))
            ?: return refused(Refusal.INVALID_MODIFICATION)
        val name = childText(payload, "name", required = true) ?: return refused(Refusal.INVALID_MODIFICATION)
        val description = if (payload.containsKey("description")) {
            childText(payload, "description", required = true) ?: return refused(Refusal.INVALID_MODIFICATION)
        } else {
            ""
        }
        val type = childEnumValue<ActivityType>(payload, "type") ?: return refused(Refusal.INVALID_MODIFICATION)
        val operationKind = when {
            !payload.containsKey("operationKind") -> OperationKind.Noop.name
            else -> childText(payload, "operationKind", required = true) ?: return refused(Refusal.INVALID_MODIFICATION)
        }
        val operationConfig = childStringMap(payload, "operationConfig") ?: return refused(Refusal.INVALID_MODIFICATION)
        val child = Activity(
            // 親の ID は要求に含めず、子の ID はサーバーが生成する (2026-12-19)。
            id = ActivityId(java.util.UUID.randomUUID().toString()),
            parentId = parent.id,
            type = type,
            name = name,
            description = description,
            operation = OperationDefinition(kind = operationKind, config = operationConfig),
            // Bind は通常の作成と同じく空から始める (付与は bind 経路で行う)。
            domainBindPerms = emptySet(),
            scopedBindPerms = emptySet(),
            revision = 0,
            status = ActivityStatus.ACTIVE,
            // 親のプロジェクトに所属する (checkChildProject)。要求には含めない。
            projectId = parent.projectId,
        )
        val decision = ActivityManager(activities, bindings).create(child)
        if (decision is Decision.Refused) return decision
        activities.put(parent.copy(revision = parent.revision + 1))
        return modifications.markApplied(request.id, request.expectedRevision)
    }

    private fun createChildOrder(id: OrderId, request: ModificationRequest): Decision {
        val parent = orders.get(id) ?: return refused(Refusal.NOT_FOUND)
        val revisionCheck = checkModificationRevision(parent.revision, request.expectedRevision)
        if (revisionCheck is Decision.Refused) return revisionCheck
        val payload = childPayload(request, setOf("title", "description")) ?: return refused(Refusal.INVALID_MODIFICATION)
        val title = childText(payload, "title", required = true) ?: return refused(Refusal.INVALID_MODIFICATION)
        val description = if (payload.containsKey("description")) {
            childText(payload, "description", required = true) ?: return refused(Refusal.INVALID_MODIFICATION)
        } else {
            ""
        }
        val child = Order(
            id = OrderId(java.util.UUID.randomUUID().toString()),
            // 所属 Activity と親 Order は改変対象から導出する。
            activityId = parent.activityId,
            parentId = parent.id,
            title = title,
            description = description,
            acceptanceCriteria = emptyList(),
            domainBindPerms = emptySet(),
            scopedBindPerms = emptySet(),
            revision = 0,
            status = OrderStatus.OPEN,
        )
        val decision = OrderManager(activities, orders, bindings).createChild(parent, child)
        if (decision is Decision.Refused) return decision
        orders.put(parent.copy(revision = parent.revision + 1))
        return modifications.markApplied(request.id, request.expectedRevision)
    }

    private fun createChildTask(id: TaskId, request: ModificationRequest): Decision {
        val parent = tasks.get(id) ?: return refused(Refusal.NOT_FOUND)
        val revisionCheck = checkModificationRevision(parent.revision, request.expectedRevision)
        if (revisionCheck is Decision.Refused) return revisionCheck
        val payload = childPayload(request, setOf("title", "description", "execPerms"))
            ?: return refused(Refusal.INVALID_MODIFICATION)
        val title = childText(payload, "title", required = true) ?: return refused(Refusal.INVALID_MODIFICATION)
        val description = if (payload.containsKey("description")) {
            childText(payload, "description", required = true) ?: return refused(Refusal.INVALID_MODIFICATION)
        } else {
            ""
        }
        val execPerms = childExecPerms(payload) ?: return refused(Refusal.INVALID_MODIFICATION)
        val child = Task(
            id = TaskId(java.util.UUID.randomUUID().toString()),
            // 所属 Order と親 Task は改変対象から導出する。
            orderId = parent.orderId,
            parentId = parent.id,
            title = title,
            description = description,
            execPerms = execPerms,
            revision = 0,
            status = TaskStatus.PENDING,
        )
        // Exec の付与者と範囲検証は通常の作成と同じ (Order の Domain 範囲内のみ)。
        val decision = TaskManager(orders, tasks, bindings).createChild(parent, child)
        if (decision is Decision.Refused) return decision
        tasks.put(parent.copy(revision = parent.revision + 1))
        return modifications.markApplied(request.id, request.expectedRevision)
    }

    /** 子定義 payload。オブジェクトで、[allowed] 以外のキーがあれば拒否する (未知パスは拒否)。 */
    private fun childPayload(request: ModificationRequest, allowed: Set<String>): JsonObject? {
        val element = runCatching { Json.parseToJsonElement(request.modification.newValue) }.getOrNull() ?: return null
        val obj = element as? JsonObject ?: return null
        if (obj.keys.any { it !in allowed }) return null
        return obj
    }

    /** 必須テキスト。欠落・不正は null (呼び出し側が拒否する)。 */
    private fun childText(payload: JsonObject, key: String, required: Boolean): String? {
        if (!payload.containsKey(key)) return if (required) null else ""
        val raw = payload[key] as? JsonPrimitive ?: return null
        if (raw.isString) return raw.content.trim().takeIf { validateText(it) }
        return null
    }

    private inline fun <reified E : Enum<E>> childEnumValue(payload: JsonObject, key: String): E? {
        val text = childText(payload, key, required = true) ?: return null
        return try {
            java.lang.Enum.valueOf(E::class.java, text)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** 任意の文字列マップ。件数・キー・値の妥当性を通常の作成と同じ基準で見る。 */
    private fun childStringMap(payload: JsonObject, key: String): Map<String, String>? {
        if (!payload.containsKey(key)) return emptyMap()
        val obj = payload[key] as? JsonObject ?: return null
        if (obj.size > 50) return null
        val out = mutableMapOf<String, String>()
        for ((entryKey, value) in obj) {
            val entryValue = value as? JsonPrimitive ?: return null
            if (!entryValue.isString) return null
            val k = entryKey.trim().takeIf { validateText(it) } ?: return null
            val v = entryValue.content.trim().takeIf { validateText(it) } ?: return null
            out[k] = v
        }
        return out
    }

    /** Task 用の Exec Perm 一覧。resource / actions / constraints の固定スキーマ。 */
    private fun childExecPerms(payload: JsonObject): Set<ExecPerm>? {
        if (!payload.containsKey("execPerms")) return emptySet()
        val array = payload["execPerms"] as? JsonArray ?: return null
        if (array.size > 50) return null
        val out = mutableSetOf<ExecPerm>()
        for (element in array) {
            val obj = element as? JsonObject ?: return null
            if (obj.keys.any { it !in CHILD_PERM_KEYS }) return null
            val resource = obj["resource"] as? JsonPrimitive ?: return null
            if (!resource.isString) return null
            val resourceRef = resource.content.trim().takeIf { validateText(it) } ?: return null
            val actions = obj["actions"] as? JsonArray ?: return null
            if (actions.isEmpty() || actions.size > 50) return null
            val parsedActions = actions.map { action ->
                val primitive = action as? JsonPrimitive ?: return null
                if (!primitive.isString) return null
                primitive.content.trim().takeIf { validateText(it) } ?: return null
            }.toSet()
            val constraints = when {
                !obj.containsKey("constraints") -> emptySet<String>()
                else -> {
                    val array2 = obj["constraints"] as? JsonArray ?: return null
                    if (array2.size > 50) return null
                    array2.map { constraint ->
                        val primitive = constraint as? JsonPrimitive ?: return null
                        if (!primitive.isString) return null
                        primitive.content.trim().takeIf { validateText(it) } ?: return null
                    }.toSet()
                }
            }
            out.add(ExecPerm(ResourceRef(resourceRef), parsedActions, constraints))
        }
        return out
    }

    private fun validated(request: ModificationRequest): String? =
        request.modification.newValue.takeIf { validateText(it) }

    private inline fun <reified E : Enum<E>> enumValueOf(request: ModificationRequest): E? = try {
        java.lang.Enum.valueOf(E::class.java, request.modification.newValue)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Task 用 Exec Perm JSON の許可キー (未知キーは拒否)。 */
private val CHILD_PERM_KEYS = setOf("resource", "actions", "constraints")
