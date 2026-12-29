package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.RunId
import net.kigawa.kivra.db.ActiveSelfDevLimitException
import net.kigawa.kivra.db.DevelopmentRun
import net.kigawa.kivra.db.DevelopmentRunRepository
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.REQUEST_RUN_KEY_PREFIX
import net.kigawa.kivra.db.SELF_DEV_TASK_PREFIX
import net.kigawa.kivra.db.TaskSubmitResult
import net.kigawa.kivra.github.GitHubPort
import net.kigawa.kivra.github.GitHubResult
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.github.RunBranch

/**
 * Self-development routes (ADR 0008 part 7, Issue #56). They are registered only when `KIVRA_SELFDEV_ENABLED=true` (see
 * `SelfDevSettings`). Authentication is the Task API's: the same [TaskApiIdentity], so a caller sees only its own runs.
 *
 * The only write is `POST /api/selfdev/tasks` (and its alias `POST /api/projects/{projectId}/runs`). It creates a PR_ONLY run. kivra never merges
 * or closes a pull request.
 */
internal class SelfDevRouteDeps(
    val runs: DevelopmentRunRepository,
    val identity: TaskApiIdentity,
    /** The one repository the runner may touch. Pull requests are looked up in this repository only. */
    val repo: RepoRef,
    val maxActiveRuns: Int,
    val github: GitHubPort,
    /** The projects a new self-development task may be assigned to (ADR 0022). */
    val projects: ProjectRepository,
    /** The permission entrance. The default is the roles off and no store: today's rules. */
    val guard: PermissionGuard = offPermissionGuard(),
    /** 操作コンテキスト (V87)。通常モードは選択中 User Activity の Project に絞る。未配線は LEGACY (既存テスト)。 */
    val operations: OperationContextService? = null,
) {
    fun withGuard(guard: PermissionGuard, operations: OperationContextService? = this.operations) =
        SelfDevRouteDeps(runs, identity, repo, maxActiveRuns, github, projects, guard, operations)
}

/**
 * Body of `POST /api/selfdev/tasks`. Strict: any other field (`target`, `repo`, `branch`, ...) is rejected with 400 and never reflected.
 * [body] is the optional task body (Issue #229, at most 8,000 characters, see [validatedBody]). The title may be a reference (an issue),
 * which kivra resolves (see `TaskReference`).
 */
@Serializable
data class SubmitSelfDevTaskRequest(
    val title: String,
    val idempotencyKey: String,
    val body: String? = null,
    /** The project of the Run (ADR 0022). Required; a missing one is a 400. */
    val projectId: String? = null,
)

/** The task body of a submission: trimmed, at most [MAX_TASK_BODY_CODE_POINTS] code points, with no control characters but line feed and tab, and no bidi control ([isBidiControl]). Null when empty. */
internal fun validatedBody(raw: String?): String? {
    if (raw == null) return null
    val value = raw.trim()
    if (value.isEmpty()) return null
    if (value.codePointCount(0, value.length) > MAX_TASK_BODY_CODE_POINTS) return null
    if (value.any { (it.isISOControl() && it != '\n' && it != '\t') || isBidiControl(it) }) return null
    return value
}

internal const val MAX_TASK_BODY_CODE_POINTS = 8_000

/** A self-development run as the caller may see it. Never the task text, a patch, or model output. */
@Serializable
data class SelfDevRunResponse(
    val runId: String,
    val state: String,
    val mode: String = "SELF_DEV",
    val note: String? = null,
    val reasonCode: String? = null,
    val pullRequestNumber: Int? = null,
    val pullRequestUrl: String? = null,
    /** The project of the run (ADR 0022), or null when it has none. */
    val projectId: String? = null,
)

@Serializable
private data class SelfDevError(val error: String)

private const val SELF_DEV_NOTE = "PR を作るまで、数分かかる。進捗は GET /api/selfdev/runs/{id}"
private val strictJson = Json { ignoreUnknownKeys = false }
private val RUN_ID_SHAPE = Regex("[0-9A-Z]{26}")

internal fun Route.configureSelfDevRoutes(deps: SelfDevRouteDeps) {
    // The Run submission: the old route (the body's projectId) and its alias (the path's project; a body projectId must match it). The same handler.
    post("/api/selfdev/tasks") { submitSelfDevRun(deps, call) }
    post("/api/projects/{projectId}/runs") { submitSelfDevRun(deps, call) }

    get("/api/selfdev/runs/{id}") {
        val principal = deps.identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, SelfDevError("unauthorized"))
            return@get
        }
        if (!deps.guard.permits(principal, Permission.READ, "selfdev_run_get")) {
            call.respond(HttpStatusCode.Forbidden, SelfDevError("forbidden"))
            return@get
        }
        if (call.resolveOperation(principal, deps.guard, deps.operations) == null) return@get
        val id = call.pathParam("id")?.takeIf { RUN_ID_SHAPE.matches(it) }
        val run = id?.let { deps.runs.getTask(RunId(it), principal) }?.takeIf { it.taskId.startsWith(SELF_DEV_TASK_PREFIX) }
        // A run of a project the caller may not read is the same 404 as a missing one (ADR 0022 PR-D3).
        val access = deps.guard.resolve(principal, legacyAdmin = true)
        if (run != null) deps.guard.recordReadShadow(access, listOf(run.projectId), "selfdev_run_get")
        if (run == null || !deps.guard.readScope(access).sees(run.projectId)) {
            // Another caller's run and a missing run are the same 404.
            call.respond(HttpStatusCode.NotFound, SelfDevError("run not found"))
            return@get
        }
        if (!call.requireProjectScope(deps.operations, run.projectId)) return@get
        val pullRequest = pullRequestOf(deps, run.runId.value)
        call.respond(
            run.toSelfDevResponse().copy(
                pullRequestNumber = pullRequest?.number,
                pullRequestUrl = pullRequest?.htmlUrl,
            ),
        )
    }

    // The old list announces the alias only when it names a project (ADR 0022). Without a project (the whole list) there is no alias to move to.
    get("/api/selfdev/runs") {
        call.deprecatedBy("/api/projects/{projectId}/runs", call.request.queryParameters["projectId"])
        listSelfDevRuns(deps, call)
    }
    // The alias of the list under a project: the same handler; the path's project is the project.
    get("/api/projects/{projectId}/runs") { listSelfDevRuns(deps, call) }
}

/**
 * GET the caller's Runs: the whole list (no project named), the old route's `projectId` query, or the alias with the path's project. The alias
 * answers 404 for a project that does not exist, and for one the caller may not read (as the other aliases do).
 */
private suspend fun listSelfDevRuns(deps: SelfDevRouteDeps, call: ApplicationCall) {
    val principal = deps.identity.principal(call.request.headers)
    if (principal == null) {
        call.respond(HttpStatusCode.Unauthorized, SelfDevError("unauthorized"))
        return
    }
    if (!deps.guard.permits(principal, Permission.READ, "selfdev_run_list")) {
        call.respond(HttpStatusCode.Forbidden, SelfDevError("forbidden"))
        return
    }
    if (call.resolveOperation(principal, deps.guard, deps.operations) == null) return
    val operation = call.operationContextOrLegacy()
    val pinned = call.pathParam("projectId")
    if (pinned != null && !deps.projects.projectExistsForPath(pinned)) {
        call.respond(HttpStatusCode.NotFound, SelfDevError(PROJECT_NOT_FOUND))
        return
    }
    // The rows the caller may read (ADR 0022 PR-D3): narrowed in SQL, before the limit.
    val access = deps.guard.resolve(principal, legacyAdmin = true)
    val scope = deps.guard.readScope(access)
    if (pinned != null && !scope.sees(pinned)) {
        call.respond(HttpStatusCode.NotFound, SelfDevError(PROJECT_NOT_FOUND))
        return
    }
    if (pinned != null && !call.requireProjectScope(deps.operations, pinned)) return
    val opFilter = deps.operations.projectFilterFor(operation)
    val project = when (val s = listScopeOf(pinned, call.request.queryParameters["projectId"])) {
        is ListScope.Refused -> return call.respond(HttpStatusCode.BadRequest, SelfDevError(s.error))
        is ListScope.Filtered -> scope.narrow(s.filter).intersect(opFilter)
    }
    val rows = deps.runs.listTasks(principal, limit = LIST_LIMIT, selfDev = true, project = project)
    deps.guard.recordReadShadow(access, rows.map { it.projectId }, "selfdev_run_list")
    call.respond(rows.map { it.toSelfDevResponse() })
}

/** POST a Run: the old route (the body's projectId, required) or the alias (the path's project; a body projectId must equal it). */
private suspend fun submitSelfDevRun(deps: SelfDevRouteDeps, call: ApplicationCall) {
    val pinned = call.pathParam("projectId")
    val principal = deps.identity.principal(call.request.headers)
    if (principal == null) {
        call.respond(HttpStatusCode.Unauthorized, SelfDevError("unauthorized"))
        return
    }
    val access = deps.guard.resolve(principal, legacyAdmin = true)
    if (deps.guard.check(access, Permission.SPEND_START, "selfdev_submit") is GuardResult.Deny) {
        call.respond(HttpStatusCode.Forbidden, SelfDevError("forbidden"))
        return
    }
    if (call.resolveOperation(principal, deps.guard, deps.operations) == null) return
    if (!call.requireJsonSameOrigin()) return
    val request = try {
        strictJson.decodeFromString(SubmitSelfDevTaskRequest.serializer(), call.receiveText())
    } catch (_: Exception) {
        call.respond(HttpStatusCode.BadRequest, SelfDevError("invalid request body"))
        return
    }
    val title = validatedText(request.title, MAX_TASK_TITLE_CODE_POINTS)
    val key = validatedText(request.idempotencyKey, MAX_IDEMPOTENCY_KEY_CODE_POINTS)
    if (title == null || key == null) {
        call.respond(HttpStatusCode.BadRequest, SelfDevError("title must be 1-200 characters and idempotencyKey 1-128 characters, without control characters"))
        return
    }
    // The prefix belongs to the Runs of approval requests (ADR 0025 section 3): a self-development key may not collide with them.
    if (key.startsWith(REQUEST_RUN_KEY_PREFIX)) {
        call.respond(HttpStatusCode.BadRequest, SelfDevError("idempotencyKey must not start with $REQUEST_RUN_KEY_PREFIX"))
        return
    }
    // A blank body is the same as none. A non-blank body that fails the rules is a 400, and nothing is stored.
    val rawBody = request.body
    val body = validatedBody(rawBody)
    if (rawBody != null && body == null && rawBody.isNotBlank()) {
        call.respond(HttpStatusCode.BadRequest, SelfDevError("body must be at most 8000 characters, and may contain line breaks but no other control characters"))
        return
    }
    // The alias takes the path's project (an unknown one is 404); the body's projectId, when given, must be the same.
    val projectId = when (val scope = pinned?.let { deps.projects.scopeOfPath(it, request.projectId) } ?: deps.projects.scopeOf(request.projectId)) {
        is ProjectScope.Refused -> {
            call.respond(scope.status, SelfDevError(scope.error))
            return
        }
        is ProjectScope.Assigned -> scope.projectId
    }
    if (!call.requireProjectScope(deps.operations, projectId)) return
    // The project check (ADR 0022 PR-D): under the project mode off or shadow this is the same answer as before.
    if (deps.guard.checkInProject(access, projectId, Permission.SPEND_START, "selfdev_submit") is GuardResult.Deny) {
        call.respond(HttpStatusCode.Forbidden, SelfDevError("forbidden"))
        return
    }
    try {
        val submitted = deps.runs.submitTask(
            principal, key, title, selfDev = true, maxActiveSelfDev = deps.maxActiveRuns, body = body, projectId = projectId,
        )
        when (submitted) {
            is TaskSubmitResult.Created -> call.respond(HttpStatusCode.Accepted, submitted.run.toSelfDevResponse(note = SELF_DEV_NOTE))
            is TaskSubmitResult.Replayed -> call.respond(HttpStatusCode.OK, submitted.run.toSelfDevResponse(note = SELF_DEV_NOTE))
            is TaskSubmitResult.ConflictingTitle ->
                call.respond(HttpStatusCode.Conflict, SelfDevError("idempotency key was already used with a different request"))
        }
    } catch (_: ActiveSelfDevLimitException) {
        call.respond(HttpStatusCode.TooManyRequests, SelfDevError("too many active self-development runs"))
    }
}

private const val LIST_LIMIT = 100

/** The one open-or-closed pull request of the run in the target repository, found by its marker. Null when none or ambiguous. */
private suspend fun pullRequestOf(deps: SelfDevRouteDeps, runId: String): net.kigawa.kivra.github.PullRequest? {
    val list = when (val r = deps.github.findPullRequestsByHead(deps.repo, RunBranch.name(runId))) {
        is GitHubResult.Success -> r.value
        else -> return null
    }
    return list.filter { it.repo == deps.repo && it.hasMarker(runId) }.singleOrNull()
}

/**
 * Fields a caller may see on the self-development API (paths under `/api/selfdev`). The title is not returned here. The Task API views
 * (`/api/runs`, `/api/admin/runs`) do show it, to the principal and operators (ADR 0008 addendum, 2026-10-17).
 */
private fun DevelopmentRun.toSelfDevResponse(note: String? = null): SelfDevRunResponse = SelfDevRunResponse(
    runId = runId.value,
    state = state.name,
    note = note,
    reasonCode = stateReason,
    projectId = projectId,
)
