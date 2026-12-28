package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskRunId
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.core.hierarchy.TaskRunStatus
import net.kigawa.kivra.core.hierarchy.TaskStore
import net.kigawa.kivra.hierarchy.HierarchyRunStopService

/**
 * Hierarchy の Run / Artifact API (基本設計仕様 §1)。
 *
 * Task の個別実行 (Run) の開始・終端と、その成果物 (Artifact) の添付・一覧。
 * Task 自体の状態遷移は行わない (Task ライフサイクルは §13 未確定)。
 * Task API と同じ条件で登録し、読み取りは READ、開始・終端・添付は ORDER_MANAGE。
 */
@Serializable
data class HierarchyRunJson(val id: String, val taskId: String, val status: String, val createdAt: String)

@Serializable
data class HierarchyArtifactJson(val id: String, val taskRunId: String, val name: String, val createdAt: String)

@Serializable
data class HierarchyFinishRunRequest(val status: String)

@Serializable
data class HierarchyAttachArtifactRequest(val name: String)

internal fun Route.configureHierarchyRunRoutes(
    tasks: TaskStore,
    runs: TaskRunManager,
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
    /**
     * 停止要求の送信・再試行・通知 (exkes 連携の呼び出し側)。未配線 (既定) では
     * 状態遷移 (CANCELLING) のみを行い、実行者への指示は行わない (連携は別途)。
     */
    stops: HierarchyRunStopService? = null,
    operations: OperationContextService? = null,
) {
    post("/api/hierarchy/tasks/{id}/runs") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyRunError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_run_start")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyRunError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid id"))
            return@post
        }
        val started = runs.start(TaskId(id))
        if (started == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyRunError("task not found"))
            return@post
        }
        call.respond(HttpStatusCode.Created, started.toJson())
    }

    get("/api/hierarchy/tasks/{id}/runs") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyRunError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_run_list")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyRunError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid id"))
            return@get
        }
        if (tasks.get(TaskId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyRunError("task not found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, runs.runsOf(TaskId(id)).map { it.toJson() })
    }

    // 停止要求 (2026-12-19 確定)。RUNNING → CANCELLING に遷移させるだけ。
    // 停止完了 (CANCELLED) は exkes の停止確認後 ([finish] 経由) に確定する。
    post("/api/hierarchy/runs/{id}/stop") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyRunError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_run_stop")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyRunError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid id"))
            return@post
        }
        val scopedRun = runs.get(TaskRunId(id))
        if (!call.scopeAllows(operations, operation) { scopedRun == null || it.allowsRun(scopedRun) }) return@post
        //状態遷移のあと、実行者へ停止要求を送る (再試行・通知つき。未配線なら遷移のみ)。
        val decision = stops?.requestStop(TaskRunId(id)) ?: runs.requestStop(TaskRunId(id))
        when (decision) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, runs.get(TaskRunId(id))!!.toJson())
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyRunError(decision.reason.name.lowercase()))
        }
    }

    post("/api/hierarchy/runs/{id}/finish") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyRunError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_run_finish")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyRunError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid id"))
            return@post
        }
        val scopedRun = runs.get(TaskRunId(id))
        if (!call.scopeAllows(operations, operation) { scopedRun == null || it.allowsRun(scopedRun) }) return@post
        val body = runCatching { call.receive<HierarchyFinishRunRequest>() }.getOrNull()
        val status = try {
            TaskRunStatus.valueOf(body?.status ?: "")
        } catch (_: IllegalArgumentException) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid status"))
            return@post
        }
        if (status != TaskRunStatus.SUCCEEDED && status != TaskRunStatus.FAILED && status != TaskRunStatus.CANCELLED) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid status"))
            return@post
        }
        when (val decision = runs.finish(TaskRunId(id), status)) {
            is Decision.Allowed -> {
                val updated = runs.get(TaskRunId(id))!!
                call.respond(HttpStatusCode.OK, updated.toJson())
            }
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyRunError(decision.reason.name.lowercase()))
        }
    }

    post("/api/hierarchy/runs/{id}/artifacts") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyRunError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_artifact_attach")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyRunError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid id"))
            return@post
        }
        val scopedRun = runs.get(TaskRunId(id))
        if (!call.scopeAllows(operations, operation) { scopedRun == null || it.allowsRun(scopedRun) }) return@post
        val body = runCatching { call.receive<HierarchyAttachArtifactRequest>() }.getOrNull()
        val name = body?.name?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (name == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid name"))
            return@post
        }
        val attached = try {
            runs.attachArtifact(TaskRunId(id), name)
        } catch (_: IllegalArgumentException) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid name"))
            return@post
        }
        if (attached == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyRunError("run not found"))
            return@post
        }
        call.respond(HttpStatusCode.Created, attached.toJson())
    }

    get("/api/hierarchy/runs/{id}/artifacts") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyRunError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_artifact_list")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyRunError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyRunError("invalid id"))
            return@get
        }
        val scopedRun = runs.get(TaskRunId(id))
        if (!call.scopeAllows(operations, operation) { scopedRun == null || it.allowsRun(scopedRun) }) return@get
        if (runs.get(TaskRunId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyRunError("run not found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, runs.artifactsOf(TaskRunId(id)).map { it.toJson() })
    }
}

@Serializable
private data class HierarchyRunError(val error: String)

private fun Decision.Refused.httpStatus(): HttpStatusCode = when (reason) {
    Refusal.NOT_FOUND -> HttpStatusCode.NotFound
    Refusal.WRONG_STATUS, Refusal.REVISION_MISMATCH -> HttpStatusCode.Conflict
    Refusal.NOT_APPROVER -> HttpStatusCode.Forbidden
    else -> HttpStatusCode.BadRequest
}

private fun net.kigawa.kivra.core.hierarchy.TaskRun.toJson() = HierarchyRunJson(
    id = id.value,
    taskId = taskId.value,
    status = status.name,
    createdAt = createdAt.toString(),
)

private fun net.kigawa.kivra.core.hierarchy.Artifact.toJson() = HierarchyArtifactJson(
    id = id.value,
    taskRunId = taskRunId.value,
    name = name,
    createdAt = createdAt.toString(),
)
