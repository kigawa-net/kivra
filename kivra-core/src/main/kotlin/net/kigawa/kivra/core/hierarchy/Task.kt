package net.kigawa.kivra.core.hierarchy

import java.time.Instant

/**
 * 基本設計仕様 §5 Task と §1 Run / Artifact。
 *
 * Task は外部リソースに対する実際の操作を担当し、Exec Perm のみを持つ (Bind Perm は持たない)。
 * 子 Task の改変は親 Task が行い、Task の自己改変には例外なく親の承認が
 * 必要 (2026-12-09 に確定。Activity/Order と同型。承認者は親 Task、
 * トップレベル Task は所属 Order)。子 Task への Exec 付与は Order が行う
 * (`ORDER_TO_OWN_TASK_EXEC`。`TASK_TO_CHILD_EXEC` は 2026-12-19 に廃止)。
 */
enum class TaskStatus { PENDING, RUNNING, COMPLETED, FAILED, CANCELLED }

data class Task(
    val id: TaskId,
    val orderId: OrderId,
    val parentId: TaskId?,
    val title: String,
    val description: String,
    override val execPerms: Set<ExecPerm>,
    val revision: Long,
    val status: TaskStatus,
) : ExecPermHolder {
    init {
        require(title.isNotBlank()) { "task title must not be blank" }
        require(revision >= 0) { "revision must be >= 0" }
    }
}

/** Task の個別実行 (§1 Run)。実行履歴の最小形。 */
enum class TaskRunStatus { PENDING, RUNNING, CANCELLING, SUCCEEDED, FAILED, CANCELLED }

data class TaskRun(
    val id: TaskRunId,
    val taskId: TaskId,
    val status: TaskRunStatus,
    val createdAt: Instant,
)

/** 成果物・実行結果 (§1 Artifact) の最小形。 */
data class Artifact(
    val id: ArtifactId,
    val taskRunId: TaskRunId,
    val name: String,
    val createdAt: Instant,
) {
    init { require(name.isNotBlank()) { "artifact name must not be blank" } }
}
