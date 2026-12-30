package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.time.ZoneOffset
import kotlinx.serialization.Serializable
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.PullRequestBinding
import net.kigawa.kivra.core.RunId
import net.kigawa.kivra.db.AuditTrailEntry
import net.kigawa.kivra.db.DevelopmentRun
import net.kigawa.kivra.db.DevelopmentRunRepository
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.REQUEST_RUN_KEY_PREFIX
import net.kigawa.kivra.db.SELF_DEV_TASK_PREFIX
import net.kigawa.kivra.db.TaskSubmitResult
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.selfdev.review.PrReviewStore

/**
 * Task API (Issue #112): authenticated, persisted Task submission. Every Run here is SIMULATED and CREATED only. No
 * external system is called and no Agent is started. The principal comes from [TaskApiIdentity]; a caller sees only
 * the Runs it submitted (another caller's run id is 404).
 *
 * Registered only when `KIVRA_AUTH_MODE` is set (see [net.kigawa.kivra.auth.resolveTaskApiIdentity]).
 */
@Serializable
data class SubmitTaskRequest(val title: String, val idempotencyKey: String)

@Serializable
data class SubmitCommentRequest(val body: String, val idempotencyKey: String)

/**
 * The Run snapshot returned by POST, GET /api/runs/{id}, GET /api/runs and the operator views (GET /api/admin/runs...),
 *
 * [title] is the task title the authenticated principal submitted, for both kinds. It is shown only to that principal and to
 * operators (ADR 0008 addendum, 2026-10-17). A self-development run (mode SELF_DEV) has no [executed] (it is not a simulation,
 * and kivra does not claim it ran), and [effect] CREATES_PULL_REQUEST. Its pull request, when one exists, comes from the run's
 * binding in the database. GitHub is not called. [pullRequestUrl] is set only when the repository is the configured target repository.
 *
 * [taskBody] is the manual task body (V17) of a self-development run. It is included only in a detail response (with [events]),
 * never in a list, and shown with the same visibility as [title].
 *
 * [prReview] is the latest AI review of the run's pull request (`selfdev_pr_reviews`, V45). It is included only in a detail
 * response, never in a list.
 */
@Serializable
data class TaskRunResponse(
    val runId: String,
    val taskId: String,
    val title: String,
    val taskBody: String? = null,
    val prReview: TaskRunPrReview? = null,
    val state: String,
    val mode: String,
    val executed: Boolean?,
    val effect: String,
    val reasonCode: String?,
    val createdAt: String,
    val updatedAt: String,
    val pullRequestRepository: String? = null,
    val pullRequestNumber: Long? = null,
    val pullRequestUrl: String? = null,
    /** The reference a self-development run's task was resolved from, as `owner/repo#n`. Null when none. Shown like the title. */
    val taskSource: String? = null,
    /** Only in the operator view (GET /api/admin/runs). The authenticated principal that submitted the run. */
    val createdBy: String? = null,
    /** Only in a detail response. The run's audit events (time, action, result, fixed codes). */
    val events: List<RunEventResponse>? = null,
    /** The project id the run belongs to, or null when unassigned. */
    val projectId: String? = null,
    /** The project name the run belongs to, or null when unassigned. */
    val projectName: String? = null,
)

/** The latest AI review of a run's pull request: the row state (`POSTED` / `FAILED` / `INVALID` / `UNKNOWN` / `CLAIMED` / `SKIPPED`), the verdict (`PASS` / `CONCERNS`, only for `POSTED`) and the finding count. */
@Serializable
data class TaskRunPrReview(val state: String, val verdict: String? = null, val findingCount: Int = 0)

/** One audit event of a run. [toState] is set only for a state transition, [reasonCode] for a state transition or an automatic-merge judgement. Actors and payloads are not shown. */
@Serializable
data class RunEventResponse(
    val seq: Long,
    val occurredAt: String,
    val action: String,
    val result: String,
    val toState: String? = null,
    val reasonCode: String? = null,
)

@Serializable
private data class TaskApiError(val error: String)

internal const val MAX_TASK_TITLE_CODE_POINTS = 200
internal const val MAX_IDEMPOTENCY_KEY_CODE_POINTS = 128

/**
 * True for a bidirectional control (LRE, RLE, PDF, LRO, RLO, LRI, RLI, FSI, PDI, LRM, RLM, ALM). Such a character makes text
 * read differently from how it is stored (Trojan Source). ZWJ, ZWNJ and variation selectors are not listed: emoji and Japanese need them.
 */
internal fun isBidiControl(c: Char): Boolean =
    c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' || c == '\u200E' || c == '\u200F' || c == '\u061C'

/** Returns the trimmed value, or null when it is empty, too long (in code points), contains control characters or a bidi control. */
internal fun validatedText(raw: String, maxCodePoints: Int): String? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    if (value.codePointCount(0, value.length) > maxCodePoints) return null
    if (value.any { it.isISOControl() || isBidiControl(it) }) return null
    return value
}

/** True for a self-development run (its task id carries [SELF_DEV_TASK_PREFIX]). */
internal fun DevelopmentRun.isSelfDev(): Boolean = taskId.startsWith(SELF_DEV_TASK_PREFIX)

/**
 * The caller-facing view of a run. [binding] is the run's pull request binding (null when there is none), [targetRepo] the
 * configured self-development repository (null when self-development is not configured: then no link is made).
 */
internal fun DevelopmentRun.toTaskRunResponse(
    binding: PullRequestBinding? = null,
    targetRepo: RepoRef? = null,
    createdBy: String? = null,
    events: List<RunEventResponse>? = null,
    projectName: String? = null,
    taskBody: String? = null,
    prReview: TaskRunPrReview? = null,
): TaskRunResponse {
    val selfDev = isSelfDev()
    return TaskRunResponse(
        runId = runId.value,
        taskId = taskId,
        title = taskTitle.orEmpty(),
        taskBody = taskBody,
        prReview = prReview,
        state = state.name,
        mode = if (selfDev) "SELF_DEV" else "SIMULATED",
        executed = if (selfDev) null else false,
        effect = if (selfDev) "CREATES_PULL_REQUEST" else "SIMULATED_ONLY",
        reasonCode = stateReason,
        createdAt = createdAt.toInstant(ZoneOffset.UTC).toString(),
        updatedAt = updatedAt.toInstant(ZoneOffset.UTC).toString(),
        pullRequestRepository = binding?.repository,
        pullRequestNumber = binding?.prNumber,
        pullRequestUrl = binding?.let { pullRequestUrlOf(it, targetRepo) },
        taskSource = taskSource,
        createdBy = createdBy,
        events = events,
        projectId = projectId,
        projectName = projectName,
    )
}

/** A link only for the configured repository and a positive pull request number. Anything else is not a link. */
internal fun pullRequestUrlOf(binding: PullRequestBinding, targetRepo: RepoRef?): String? {
    if (targetRepo == null || binding.prNumber <= 0) return null
    if (!binding.repository.equals("${targetRepo.owner}/${targetRepo.repo}", ignoreCase = true)) return null
    return "https://github.com/${targetRepo.owner}/${targetRepo.repo}/pull/${binding.prNumber}"
}

/** Builds the view of a run from the database: its binding (self-development only) and, for a detail, its audit events, task body and AI review. */
internal fun DevelopmentRunRepository.viewOf(
    run: DevelopmentRun,
    targetRepo: RepoRef?,
    createdBy: String? = null,
    withEvents: Boolean = false,
    projectRepo: ProjectRepository? = null,
    includeTaskBody: Boolean = false,
    prReview: TaskRunPrReview? = null,
): TaskRunResponse {
    val binding = if (run.isSelfDev()) loadPullRequestBinding(run.runId) else null
    val events = if (withEvents) auditTrail(run.runId).map { it.toRunEventResponse() } else null
    val projectName = run.projectId?.let { projectRepo?.get(it)?.name }
    val taskBody = if (includeTaskBody) run.taskBody else null
    return run.toTaskRunResponse(binding, targetRepo, createdBy, events, projectName, taskBody, prReview)
}

/** The detail view of the latest AI review of [runId] (null when the run was never reviewed or the store is not wired). */
internal fun PrReviewStore?.reviewViewOf(runId: RunId): TaskRunPrReview? =
    this?.latestForRun(runId)?.let { TaskRunPrReview(it.state, it.verdict, it.findingCount) }

private fun AuditTrailEntry.toRunEventResponse(): RunEventResponse = RunEventResponse(
    seq = seq,
    occurredAt = occurredAt.toInstant(ZoneOffset.UTC).toString(),
    action = action,
    result = result,
    toState = toState,
    reasonCode = reasonCode,
)

internal fun Route.configureTaskApiRoutes(
    runs: DevelopmentRunRepository,
    identity: TaskApiIdentity,
    targetRepo: RepoRef? = null,
    guard: PermissionGuard = offPermissionGuard(),
    projectRepo: ProjectRepository? = null,
    operations: OperationContextService? = null,
    prReviews: PrReviewStore? = null,
) {
    post("/api/tasks") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, TaskApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.SPEND_START, "task_submit")) {
            call.respond(HttpStatusCode.Forbidden, TaskApiError("forbidden"))
            return@post
        }
        if (call.resolveOperation(principal, guard, operations) == null) return@post
        // Task API の投入は projectId を持たない。通常モードでは選択中 User Activity の Project に紐づけられないため拒否する (fail-closed)。
        if (!call.requireFullOperationScope(operations)) return@post
        if (!call.requireJsonSameOrigin()) return@post
        val request = try { call.receive<SubmitTaskRequest>() } catch (_: Exception) {
            call.respond(HttpStatusCode.BadRequest, TaskApiError("invalid request body"))
            return@post
        }
        val title = validatedText(request.title, MAX_TASK_TITLE_CODE_POINTS)
        val key = validatedText(request.idempotencyKey, MAX_IDEMPOTENCY_KEY_CODE_POINTS)
        if (title == null || key == null) {
            call.respond(HttpStatusCode.BadRequest, TaskApiError("title must be 1-200 characters and idempotencyKey 1-128 characters, without control characters"))
            return@post
        }
        // The prefix belongs to the Runs of approval requests (ADR 0025 section 3): a Task API key may not collide with them.
        if (key.startsWith(REQUEST_RUN_KEY_PREFIX)) {
            call.respond(HttpStatusCode.BadRequest, TaskApiError("idempotencyKey must not start with $REQUEST_RUN_KEY_PREFIX"))
            return@post
        }
        when (val result = runs.submitTask(principal, key, title)) {
            is TaskSubmitResult.Created -> call.respond(HttpStatusCode.Accepted, result.run.toTaskRunResponse(projectName = result.run.projectId?.let { projectRepo?.get(it)?.name }))
            is TaskSubmitResult.Replayed -> call.respond(HttpStatusCode.OK, result.run.toTaskRunResponse(projectName = result.run.projectId?.let { projectRepo?.get(it)?.name }))
            is TaskSubmitResult.ConflictingTitle -> call.respond(HttpStatusCode.Conflict, TaskApiError("idempotency key was already used with a different title"))
        }
    }

    get("/api/runs/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, TaskApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "task_get")) {
            call.respond(HttpStatusCode.Forbidden, TaskApiError("forbidden"))
            return@get
        }
        if (call.resolveOperation(principal, guard, operations) == null) return@get
        val run = call.pathParam("id")?.let { runs.getTask(RunId(it), principal) }
        // A run of a project the caller may not read is the same 404 as a missing one (ADR 0022 PR-D3).
        val access = guard.resolve(principal, legacyAdmin = true)
        if (run != null) guard.recordReadShadow(access, listOf(run.projectId), "task_get")
        if (run == null || !guard.readScope(access).sees(run.projectId)) {
            call.respond(HttpStatusCode.NotFound, TaskApiError("run not found"))
            return@get
        }
        if (!call.requireProjectScope(operations, run.projectId)) return@get
        call.respond(runs.viewOf(run, targetRepo, withEvents = true, projectRepo = projectRepo, includeTaskBody = true, prReview = prReviews.reviewViewOf(run.runId)))
    }

    get("/api/runs") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, TaskApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "task_list")) {
            call.respond(HttpStatusCode.Forbidden, TaskApiError("forbidden"))
            return@get
        }
        if (call.resolveOperation(principal, guard, operations) == null) return@get
        // The project narrowing (ADR 0022 PR-D): absent is every run, as before. A run with no project is `unassigned`.
        val project = projectFilterOf(call.request.queryParameters["projectId"])
            ?: return@get call.respond(HttpStatusCode.BadRequest, TaskApiError(PROJECT_FILTER_INVALID))
        // The rows the caller may read (ADR 0022 PR-D3): narrowed in SQL, before the limit.
        val access = guard.resolve(principal, legacyAdmin = true)
        val opFilter = operations.projectFilterFor(call.operationContextOrLegacy())
        val rows = runs.listTasks(principal, limit = 50, project = guard.readScope(access).narrow(project).intersect(opFilter))
        guard.recordReadShadow(access, rows.map { it.projectId }, "task_list")
        call.respond(rows.map { runs.viewOf(it, targetRepo, projectRepo = projectRepo) })
    }

    post("/api/runs/{id}/comments") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, TaskApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.SPEND_START, "task_comment")) {
            call.respond(HttpStatusCode.Forbidden, TaskApiError("forbidden"))
            return@post
        }
        if (call.resolveOperation(principal, guard, operations) == null) return@post
        if (!call.requireJsonSameOrigin()) return@post
        val request = try { call.receive<SubmitCommentRequest>() } catch (_: Exception) {
            call.respond(HttpStatusCode.BadRequest, TaskApiError("invalid request body"))
            return@post
        }
        val body = validatedText(request.body, 2000)
        val key = validatedText(request.idempotencyKey, MAX_IDEMPOTENCY_KEY_CODE_POINTS)
        if (body == null || key == null) {
            call.respond(HttpStatusCode.BadRequest, TaskApiError("body must be 1-2000 characters and idempotencyKey 1-128 characters, without control characters"))
            return@post
        }
        val runId = call.pathParam("id")
        if (runId == null) {
            call.respond(HttpStatusCode.BadRequest, TaskApiError("missing run id"))
            return@post
        }
        val run = runs.getTask(RunId(runId), principal)
        if (run == null) {
            call.respond(HttpStatusCode.NotFound, TaskApiError("run not found"))
            return@post
        }
        if (!call.requireProjectScope(operations, run.projectId)) return@post
        val eventId = runs.enqueueComment(RunId(runId), principal, body)
        if (eventId == null) {
            call.respond(HttpStatusCode.NotFound, TaskApiError("run not found"))
        } else {
            call.respond(HttpStatusCode.Accepted, mapOf("eventId" to eventId))
        }
    }
}
