package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §3 Activity。
 *
 * Activity Type が「誰が判断するか」、Operation が「どのように活動するか」を表す (§3.2)。
 * 状態遷移は未確定事項 (§13) のため、最小の [ActivityStatus] に留める。
 */
enum class ActivityType { USER, AI, SYSTEM }

/** ライフサイクルは未確定 (§13 状態管理)。最小の暫定値。 */
enum class ActivityStatus { ACTIVE, SUSPENDED, ARCHIVED }

data class ActivityContext(val activityId: ActivityId)

/**
 * Activity の振る舞い (§3.2)。実行と受信メッセージ処理を定義する。
 */
interface ActivityOperation {
    suspend fun execute(context: ActivityContext)
    suspend fun onMessage(context: ActivityContext, message: Message)
}

/**
 * 永続化される Operation の定義 (§3.5 [operation][Activity.operation])。
 * 実行コードそのものではなく種類と設定だけを持ち、
 * OperationController が定義から [ActivityOperation] を解決する。
 */
data class OperationDefinition(
    val kind: String,
    val config: Map<String, String> = emptyMap(),
) {
    init { require(kind.isNotBlank()) { "operation kind must not be blank" } }
}

data class Activity(
    val id: ActivityId,
    val parentId: ActivityId?,
    val type: ActivityType,
    val name: String,
    val description: String,
    val operation: OperationDefinition,
    override val domainBindPerms: Set<DomainBindPerm>,
    override val scopedBindPerms: Set<ScopedBindPerm>,
    val revision: Long,
    val status: ActivityStatus,
    /**
     * 所属プロジェクト (ULID)。null は無所属。プロジェクトに属する親の子は
     * 同じ projectId を持つ ([checkChildProject])。Root は全体で1つのみ (§2)
     * のため、プロジェクトの木は Root の子孫としてぶら下がる。
     */
    val projectId: String? = null,
    /** 活動予算への参照 (P3)。空は予算なし。 */
    val budgetIds: Set<BudgetId> = emptySet(),
) : BindPermHolder {
    init {
        require(name.isNotBlank()) { "activity name must not be blank" }
        require(revision >= 0) { "revision must be >= 0" }
        require(projectId == null || HIERARCHY_PROJECT_ID_SHAPE.matches(projectId)) {
            "projectId must be a ULID or null"
        }
    }
}

val Activity.isRoot: Boolean get() = parentId == null
