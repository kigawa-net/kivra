package net.kigawa.kivra.core.hierarchy

import java.time.Instant
import java.util.UUID

/**
 * 基本設計仕様 §1 Run / Artifact の管理層連携。
 *
 * Run は Task の個別実行、Artifact はその成果物・実行結果である。
 * Task と Run の対応は [TaskRunStore.byTask] で辿る。
 * Task の状態は最新の実行イベントを反映する (2026-12-09 に確定):
 * 開始で RUNNING、終端で実行結果に対応する状態 (SUCCEEDED→COMPLETED、
 * FAILED→FAILED、CANCELLED→CANCELLED)。再実行すれば再び RUNNING に
 * 戻る。PENDING は未開始を表す。revision は実行イベントごとに進む。
 * 終了済みの Run への書き込みは拒否する ([Refusal.WRONG_STATUS])。
 */
interface TaskRunStore {
    fun get(id: TaskRunId): TaskRun?
    fun byTask(taskId: TaskId): List<TaskRun>
    fun put(run: TaskRun)
}

interface ArtifactStore {
    fun get(id: ArtifactId): Artifact?
    fun byRun(taskRunId: TaskRunId): List<Artifact>
    fun put(artifact: Artifact)
}

class InMemoryTaskRunStore : TaskRunStore {
    private val rows = mutableMapOf<TaskRunId, TaskRun>()
    @Synchronized override fun get(id: TaskRunId): TaskRun? = rows[id]
    @Synchronized override fun byTask(taskId: TaskId): List<TaskRun> =
        rows.values.filter { it.taskId == taskId }
    @Synchronized override fun put(run: TaskRun) { rows[run.id] = run }
}

class InMemoryArtifactStore : ArtifactStore {
    private val rows = mutableMapOf<ArtifactId, Artifact>()
    @Synchronized override fun get(id: ArtifactId): Artifact? = rows[id]
    @Synchronized override fun byRun(taskRunId: TaskRunId): List<Artifact> =
        rows.values.filter { it.taskRunId == taskRunId }
    @Synchronized override fun put(artifact: Artifact) { rows[artifact.id] = artifact }
}

class TaskRunManager(
    private val tasks: TaskStore,
    private val runs: TaskRunStore,
    private val artifacts: ArtifactStore,
) {
    fun get(runId: TaskRunId): TaskRun? = runs.get(runId)

    fun runsOf(taskId: TaskId): List<TaskRun> = runs.byTask(taskId)

    fun artifactsOf(runId: TaskRunId): List<Artifact> = artifacts.byRun(runId)

    /** Task が存在するときだけ実行を開始する。ID はサーバ採番。Task は RUNNING になる。 */
    fun start(taskId: TaskId): TaskRun? {
        val task = tasks.get(taskId) ?: return null
        val run = TaskRun(
            id = TaskRunId(UUID.randomUUID().toString()),
            taskId = taskId,
            status = TaskRunStatus.RUNNING,
            createdAt = Instant.now(),
        )
        runs.put(run)
        tasks.put(task.copy(status = TaskStatus.RUNNING, revision = task.revision + 1))
        return run
    }

    /**
     * 停止要求 (2026-12-19 確定)。RUNNING → CANCELLING。停止要求と停止完了を区別する:
     * exkes の停止確認 ([finish] の CANCELLED) が来て初めて CANCELLED になる。
     * 確認前に CANCELLED にしない。停止失敗は CANCELLING のまま再試行・通知 (exkes 側)。
     */
    fun requestStop(runId: TaskRunId): Decision {
        val current = runs.get(runId) ?: return refused(Refusal.NOT_FOUND)
        if (current.status != TaskRunStatus.RUNNING) return refused(Refusal.WRONG_STATUS)
        runs.put(current.copy(status = TaskRunStatus.CANCELLING))
        return allowed()
    }

    /**
     * 実行を終端状態で閉じる。SUCCEEDED / FAILED は RUNNING からのみ、
     * CANCELLED は停止確認として CANCELLING からのみ遷移する
     * (2026-12-19: 停止要求と停止完了を区別。確認前に CANCELLED にしない)。
     * それ以外は拒否する (二重完了・未開始の完了・未要求の停止確認を防ぐ)。
     * Task は実行結果に対応する状態に進む。
     */
    fun finish(runId: TaskRunId, status: TaskRunStatus): Decision {
        require(status == TaskRunStatus.SUCCEEDED || status == TaskRunStatus.FAILED || status == TaskRunStatus.CANCELLED) {
            "finish needs a terminal status"
        }
        val current = runs.get(runId) ?: return refused(Refusal.NOT_FOUND)
        val from = if (status == TaskRunStatus.CANCELLED) TaskRunStatus.CANCELLING else TaskRunStatus.RUNNING
        if (current.status != from) return refused(Refusal.WRONG_STATUS)
        runs.put(current.copy(status = status))
        tasks.get(current.taskId)?.let { task ->
            tasks.put(task.copy(status = status.toTaskStatus(), revision = task.revision + 1))
        }
        return allowed()
    }

    private fun TaskRunStatus.toTaskStatus(): TaskStatus = when (this) {
        TaskRunStatus.PENDING -> TaskStatus.PENDING
        TaskRunStatus.RUNNING -> TaskStatus.RUNNING
        // 停止要求中も実行はまだ生きている (停止確認前)。Task は RUNNING のまま。
        TaskRunStatus.CANCELLING -> TaskStatus.RUNNING
        TaskRunStatus.SUCCEEDED -> TaskStatus.COMPLETED
        TaskRunStatus.FAILED -> TaskStatus.FAILED
        TaskRunStatus.CANCELLED -> TaskStatus.CANCELLED
    }

    /** 存在する Run に成果物を添付する。ID はサーバ採番。 */
    fun attachArtifact(runId: TaskRunId, name: String): Artifact? {
        if (runs.get(runId) == null) return null
        require(name.isNotBlank()) { "artifact name must not be blank" }
        val artifact = Artifact(
            id = ArtifactId(UUID.randomUUID().toString()),
            taskRunId = runId,
            name = name,
            createdAt = Instant.now(),
        )
        artifacts.put(artifact)
        return artifact
    }
}
