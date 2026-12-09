package net.kigawa.kivra.core.hierarchy

import java.time.Instant

/**
 * 基本設計仕様 §5 Task と §1 Run / Artifact。
 *
 * Task は外部リソースに対する実際の操作を担当し、Exec Perm のみを持つ。
 * 子 Task への Exec 割り当て可否・改変権限は未確定事項 (§13) のため、
 * この層では保持と検証の関数だけを定義する。
 */
enum class TaskStatus { PENDING, RUNNING, COMPLETED, FAILED, CANCELLED }

data class Task(
    val id: TaskId,
    val orderId: OrderId,
    val parentId: TaskId?,
    val title: String,
    val description: String,
    override val execPerms: Set<ExecPerm>,
    val status: TaskStatus,
) : ExecPermHolder {
    init { require(title.isNotBlank()) { "task title must not be blank" } }
}

/** Task の個別実行 (§1 Run)。実行履歴の最小形。 */
enum class TaskRunStatus { PENDING, RUNNING, SUCCEEDED, FAILED, CANCELLED }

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
