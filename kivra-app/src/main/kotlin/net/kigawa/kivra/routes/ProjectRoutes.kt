package net.kigawa.kivra.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.math.BigDecimal
import java.time.ZoneOffset
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.chat.ChatReplyEvent
import net.kigawa.kivra.chat.ChatToolDeps
import net.kigawa.kivra.chat.ChatToolRunner
import net.kigawa.kivra.chat.ProjectChatReplier
import net.kigawa.kivra.core.RunId
import net.kigawa.kivra.core.chat.ChatActionCode
import net.kigawa.kivra.core.chat.approvalReasonText
import net.kigawa.kivra.mcp.safeTaskTitle
import net.kigawa.kivra.db.BackfillReport
import net.kigawa.kivra.db.ProjectChatActionRepository
import net.kigawa.kivra.config.ClaudeAccountOption
import net.kigawa.kivra.db.ClaudeAccountCatalog
import net.kigawa.kivra.db.DbBudgetStore
import net.kigawa.kivra.db.DevelopmentRunRepository
import net.kigawa.kivra.db.ProjectBudgetStatus
import net.kigawa.kivra.db.ProjectActivityEntry
import net.kigawa.kivra.db.ImportAllResult
import net.kigawa.kivra.db.MemberPutResult
import net.kigawa.kivra.db.MemberRemoveResult
import net.kigawa.kivra.db.PROJECT_MEMBER_ROLES
import net.kigawa.kivra.db.ProjectBackfillRepository
import net.kigawa.kivra.db.ProjectDrainRepository
import net.kigawa.kivra.db.ProjectDrainResult
import net.kigawa.kivra.db.ProjectDeleteResult
import net.kigawa.kivra.db.ProjectChatMessageRow
import net.kigawa.kivra.db.ProjectChatRepository
import net.kigawa.kivra.db.ProjectChatSessionRow
import net.kigawa.kivra.db.ProjectMemberRepository
import net.kigawa.kivra.db.ProjectMemberRow
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.ProjectRow
import net.kigawa.kivra.db.ProjectSpend
import net.kigawa.kivra.db.RepoAddResult
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.modelgateway.GatewayException
import org.slf4j.LoggerFactory

@Serializable
private data class ProjectError(val error: String)

/** The 409 of a project that still has rows: a fixed code and the count of each kind. No ids and no names. */
@Serializable
private data class ProjectNotEmptyError(val error: String, val counts: Map<String, Long>)

/** The 409 of a drain refused because the project is busy: a fixed code and the counts of what blocks it. No ids and no names. */
@Serializable
private data class ProjectBusyError(val error: String, val counts: Map<String, Long>)

/**
 * Project routes (V38): CRUD for projects and Run assignment.
 *
 * Authentication and authorization (Issue #387): every handler first resolves the caller through the Task API
 * [identity] (unauthenticated -> 401), then checks the [guard] (insufficient permission -> 403), exactly like
 * the neighbouring Task API routes. Reads need [Permission.READ]; creating, updating and deleting projects and
 * changing a Run's project need [Permission.ORDER_MANAGE], so under `KIVRA_SELFDEV_ROLES_MODE=enforce` a
 * viewer or the AI cannot manage projects. State-changing requests also go through [requireJsonSameOrigin],
 * like the other management routes.
 *
 * Projects have no owner column yet (the per-project authorization model is Issue #425), so visibility is
 * role-based, not per-principal. A Run, on the other hand, has an owning principal: assigning or unassigning a
 * Run owned by another principal additionally needs [Permission.ORDER_MANAGE] (the operator case, as with
 * `/api/admin/runs`); a caller without it gets a 404 for another principal's Run, so its existence is not
 * revealed.
 *
 * `GET /api/projects/{id}/dashboard` (read only, one screen): the project's Runs by state, the most recent Runs, the Runs' ledger
 * cost and their recent audit events. The operator (ORDER_MANAGE) counts every Run of the project; anyone else only their own, so
 * the scope is the same as the Run list's (scope "ALL" or "OWN" says which).
 */
internal fun Route.configureProjectRoutes(
    projectRepo: ProjectRepository,
    runs: DevelopmentRunRepository,
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
    /** The configured self-development repository: a pull request link is made only for it. Null: no link. */
    targetRepo: RepoRef? = null,
    /** The backfill of the project scope (ADR 0022, PR-B): `POST /api/projects/backfill`. */
    backfill: ProjectBackfillRepository,
    /** The members of a project (ADR 0022, PR-D2): `/api/projects/{id}/members`. */
    members: ProjectMemberRepository,
    /** The monthly budget of a project (ADR 0022, PR-E): `/api/projects/{id}/budget` and the dashboard's budget. */
    budgets: DbBudgetStore,
    /** The drain of a project into another (ADR 0022): `POST /api/projects/{id}/drain`. */
    drain: ProjectDrainRepository,
    /** The project chat (V55): `/api/projects/{id}/chat`. Null: the chat routes are not registered. */
    chatRepo: ProjectChatRepository? = null,
    /** The project chat's action proposals (ADR 0023): proposed on the chat read, for an operator who may act. Null: no actions. */
    chatActions: ProjectChatActionRepository? = null,
    /** The AI reply of the chat (`POST /api/projects/{id}/chat/stream`). Null: the stream route is not registered. */
    chatReply: ProjectChatReplier? = null,
    /** The tools of the chat's AI (ADR 0023 追補 5), run as the operator who sent the message. Null: the reply has no tool. */
    chatTools: ChatToolDeps? = null,
    /** The named Claude accounts a project may choose: the ones an operator registered (V68) plus the environment seed. */
    claudeAccounts: ClaudeAccountCatalog = ClaudeAccountCatalog(),
    /** 操作コンテキスト (V87)。通常モードは選択中 User Activity の部分木に属する Project だけを扱う。 */
    operations: OperationContextService? = null,
) {
    /** The authenticated caller, or null after responding 401. */
    suspend fun ApplicationCall.principalOr401(): String? {
        val principal = identity.principal(request.headers)
        if (principal == null) respond(HttpStatusCode.Unauthorized, ProjectError("unauthorized"))
        return principal
    }

    /**
     * True when [principal] may act on the chat action [code] in [projectId] (ADR 0023): the code's permission ([permission]), in the project's
     * scope, and never the AI principal. Only such an operator sees the proposal of that code.
     */
    fun mayActOnChatCode(principal: String, projectId: String, code: ChatActionCode): Boolean =
        chatActionVisibleTo(guard, principal, projectId, code)

    /** True when [principal] may act on at least one chat action code of [projectId]; the proposer runs for such an operator only. */
    fun mayActOnChat(principal: String, projectId: String): Boolean = ChatActionCode.entries.any { mayActOnChatCode(principal, projectId, it) }

    /** True when [principal] holds [permission]; responds 403 otherwise. */
    suspend fun ApplicationCall.permitOr403(principal: String, permission: Permission, route: String): Boolean {
        if (!guard.permits(principal, permission, route)) {
            respond(HttpStatusCode.Forbidden, ProjectError("forbidden"))
            return false
        }
        return resolveOperation(principal, guard, operations) != null
    }

    /**
     * Whether the caller may read [projectId] (ADR 0022 PR-D3, the read scope). A project it may not read is a 404, the same as an unknown
     * project, so the answer does not tell them apart. Shadow only logs.
     */
    fun mayReadProject(principal: String, projectId: String, route: String): Boolean {
        val access = guard.resolve(principal, legacyAdmin = true)
        guard.recordReadShadow(access, listOf(projectId), route)
        return guard.readScope(access).sees(projectId)
    }

    route("/api/projects") {
        get {
            val principal = call.principalOr401() ?: return@get
            if (!call.permitOr403(principal, Permission.READ, "project_list")) return@get
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@get
            // The projects the caller may read (ADR 0022 PR-D3): every project unless ENFORCE; then its member projects only.
            val access = guard.resolve(principal, legacyAdmin = true)
            val scope = guard.readScope(access)
            val operation = call.operationContextOrLegacy()
            val opScope = operations?.scope(operation)
            val projects = projectRepo.listAll()
            guard.recordReadShadow(access, projects.map { it.projectId }, "project_list")
            call.respond(
                projects
                    .filter { scope.sees(it.projectId) && (opScope?.allowsProject(it.projectId) ?: true) }
                    .map { it.toResponse() },
            )
        }
        post {
            val principal = call.principalOr401() ?: return@post
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_create")) return@post
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@post
            // 新規 Project は選択中 User Activity に紐づかないため、通常モードでは作成を拒否する (fail-closed)。
            if (!call.requireFullOperationScope(operations)) return@post
            if (!call.requireJsonSameOrigin()) return@post
            val input = call.receive<ProjectCreateRequest>()
            val project = projectRepo.create(input.name, input.description)
            call.respond(HttpStatusCode.Created, project.toResponse())
        }
        // The backfill (ADR 0022, PR-B). An operator's action: it changes rows of every project, so it needs ORDER_MANAGE. A dry run
        // (the default) only counts. Idempotent: it writes only rows whose project_id is NULL.
        post("backfill") {
            val principal = call.principalOr401() ?: return@post
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_backfill")) return@post
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@post
            if (!call.requireFullOperationScope(operations)) return@post
            if (!call.requireJsonSameOrigin()) return@post
            val dryRun = when (call.request.queryParameters["dryRun"]) {
                null, "true" -> true
                "false" -> false
                else -> return@post call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_dry_run"))
            }
            val report = backfill.run(dryRun)
            projectAdminLog.info(
                "project admin action: action=PROJECT_BACKFILL mode={} actor={} counts={}",
                if (dryRun) "DRY_RUN" else "EXECUTE",
                operatorTag(principal),
                report.tables.entries.joinToString(",") { (table, t) -> "$table:${t.matched}/${t.updated}/${t.unmatched}" },
            )
            call.respond(report.toResponse())
        }
    }

    // The repositories a project owns (ADR 0022, V51). Reads need READ; changes need ORDER_MANAGE, as the project itself does.
    route("/api/projects/{projectId}/repos") {
        get {
            val principal = call.principalOr401() ?: return@get
            if (!call.permitOr403(principal, Permission.READ, "project_repos_list")) return@get
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@get
            val projectId = call.pathParam("projectId")
                ?: return@get call.respond(HttpStatusCode.NotFound)
            if (projectRepo.get(projectId) == null || !mayReadProject(principal, projectId, "project_repos_list")) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.respond(projectRepo.listRepos(projectId).map { ProjectRepoResponse(repoKey = it) })
        }
        put {
            val principal = call.principalOr401() ?: return@put
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_repo_add")) return@put
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@put
            if (!call.requireJsonSameOrigin()) return@put
            val projectId = call.pathParam("projectId")
                ?: return@put call.respond(HttpStatusCode.NotFound)
            val input = call.receive<ProjectRepoRequest>()
            val repoKey = parseRepoKey(input.repoKey)
                ?: return@put call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_repo_key"))
            when (projectRepo.addRepo(projectId, repoKey)) {
                RepoAddResult.ADDED -> {
                    projectAdminLog.info("project admin action: action=PROJECT_REPO_ADDED actor={} projectId={}", operatorTag(principal), projectId)
                    call.respond(HttpStatusCode.Created, ProjectRepoResponse(repoKey = repoKey))
                }
                RepoAddResult.CONFLICT -> call.respond(HttpStatusCode.Conflict, ProjectError("repo_already_mapped"))
                RepoAddResult.PROJECT_NOT_FOUND -> call.respond(HttpStatusCode.NotFound)
            }
        }
        delete {
            val principal = call.principalOr401() ?: return@delete
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_repo_remove")) return@delete
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@delete
            if (!call.requireJsonSameOrigin()) return@delete
            val projectId = call.pathParam("projectId")
                ?: return@delete call.respond(HttpStatusCode.NotFound)
            // The repository is named in the query (`?repoKey=owner/name`), so the path stays one segment.
            val repoKey = call.request.queryParameters["repoKey"]?.let { parseRepoKey(it) }
                ?: return@delete call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_repo_key"))
            if (!projectRepo.removeRepo(projectId, repoKey)) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                projectAdminLog.info("project admin action: action=PROJECT_REPO_REMOVED actor={} projectId={}", operatorTag(principal), projectId)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    // The members of a project (ADR 0022, PR-D2). Everything here needs ORDER_MANAGE: the list shows the assignees' names and the roles,
    // and a change decides who may act in the project. A project with members keeps at least one ADMIN (409 otherwise).
    route("/api/projects/{projectId}/members") {
        get {
            val principal = call.principalOr401() ?: return@get
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_members_list")) return@get
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@get
            val projectId = call.pathParam("projectId")
                ?: return@get call.respond(HttpStatusCode.NotFound)
            if (!members.projectExists(projectId) || !mayReadProject(principal, projectId, "project_members_list")) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.respond(members.list(projectId).map { it.toResponse() })
        }
        // Every ACTIVE assignee that is not a member yet, added with the given role. `dryRun=true` (the default) only counts.
        post("import-all") {
            val principal = call.principalOr401() ?: return@post
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_members_import")) return@post
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@post
            if (!call.requireJsonSameOrigin()) return@post
            val dryRun = when (call.request.queryParameters["dryRun"]) {
                null, "true" -> true
                "false" -> false
                else -> return@post call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_dry_run"))
            }
            val projectId = call.pathParam("projectId")
                ?: return@post call.respond(HttpStatusCode.NotFound)
            val input = call.receive<ProjectMemberImportRequest>()
            if (input.role !in PROJECT_MEMBER_ROLES) return@post call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_role"))
            val result = members.importAll(projectId, input.role, dryRun)
                ?: return@post call.respond(HttpStatusCode.NotFound)
            if (!dryRun) {
                projectAdminLog.info(
                    "project admin action: action=PROJECT_MEMBERS_IMPORTED actor={} projectId={} role={} added={}",
                    operatorTag(principal), projectId, input.role, result.added,
                )
            }
            call.respond(result.toResponse(input.role))
        }
        route("{assigneeId}") {
            // Adds the assignee with the role, or changes the role of a member. The same role again changes nothing (200).
            put {
                val principal = call.principalOr401() ?: return@put
                if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_member_put")) return@put
                val scopedProjectId = call.pathParam("projectId")
                if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@put
                if (!call.requireJsonSameOrigin()) return@put
                val projectId = call.pathParam("projectId")
                    ?: return@put call.respond(HttpStatusCode.NotFound)
                val assigneeId = call.pathParam("assigneeId")
                    ?: return@put call.respond(HttpStatusCode.NotFound)
                val input = call.receive<ProjectMemberRequest>()
                if (input.role !in PROJECT_MEMBER_ROLES) return@put call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_role"))
                when (members.addAsOperator(projectId, assigneeId, input.role, principal)) {
                    MemberPutResult.CREATED -> call.respond(HttpStatusCode.Created, ProjectMemberRoleResponse(assigneeId, input.role))
                    MemberPutResult.UPDATED -> call.respond(ProjectMemberRoleResponse(assigneeId, input.role))
                    MemberPutResult.UNCHANGED -> call.respond(ProjectMemberRoleResponse(assigneeId, input.role))
                    MemberPutResult.PROJECT_NOT_FOUND, MemberPutResult.ASSIGNEE_NOT_FOUND -> call.respond(HttpStatusCode.NotFound)
                    MemberPutResult.LAST_ADMIN -> call.respond(HttpStatusCode.Conflict, ProjectError("last_admin"))
                }
            }
            // Removes a member. The body is `{}`, as with the repository removal: the server accepts only JSON on a state-changing request.
            delete {
                val principal = call.principalOr401() ?: return@delete
                if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_member_remove")) return@delete
                val scopedProjectId = call.pathParam("projectId")
                if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@delete
                if (!call.requireJsonSameOrigin()) return@delete
                val projectId = call.pathParam("projectId")
                    ?: return@delete call.respond(HttpStatusCode.NotFound)
                val assigneeId = call.pathParam("assigneeId")
                    ?: return@delete call.respond(HttpStatusCode.NotFound)
                when (members.removeAsOperator(projectId, assigneeId, principal)) {
                    MemberRemoveResult.REMOVED -> call.respond(HttpStatusCode.NoContent)
                    MemberRemoveResult.NOT_MEMBER, MemberRemoveResult.PROJECT_NOT_FOUND -> call.respond(HttpStatusCode.NotFound)
                    MemberRemoveResult.LAST_ADMIN -> call.respond(HttpStatusCode.Conflict, ProjectError("last_admin"))
                }
            }
        }
    }

    // The monthly budget of a project (ADR 0022, PR-E). Everything here needs ORDER_MANAGE: the limit and the consumption are the operator's
    // view, and the dashboard shows them to the operator only. A project without a row has no limit. Audit lines carry no amounts.
    route("/api/projects/{projectId}/budget") {
        get {
            val principal = call.principalOr401() ?: return@get
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_budget_get")) return@get
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@get
            val projectId = call.pathParam("projectId")
                ?: return@get call.respond(HttpStatusCode.NotFound)
            if (projectRepo.get(projectId) == null || !mayReadProject(principal, projectId, "project_budget_get")) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.respond(budgets.projectBudget(projectId).toResponse())
        }
        // Sets the monthly limit (whole yen) and the soft ratio (default 0.8). Both are checked before anything is written: 400 otherwise.
        put {
            val principal = call.principalOr401() ?: return@put
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_budget_put")) return@put
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@put
            if (!call.requireJsonSameOrigin()) return@put
            val projectId = call.pathParam("projectId")
                ?: return@put call.respond(HttpStatusCode.NotFound)
            val input = call.parseBudgetRequest()
                ?: return@put call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_budget"))
            val status = budgets.setProjectBudget(projectId, input.monthlyLimitJpy, input.softRatio)
                ?: return@put call.respond(HttpStatusCode.NotFound)
            projectAdminLog.info("project admin action: action=PROJECT_BUDGET_SET actor={} projectId={}", operatorTag(principal), projectId)
            call.respond(status.toResponse())
        }
        // Removes the limit. The consumption is still booked. Idempotent: a project without a limit is 204 as well.
        delete {
            val principal = call.principalOr401() ?: return@delete
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_budget_delete")) return@delete
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@delete
            if (!call.requireJsonSameOrigin()) return@delete
            val projectId = call.pathParam("projectId")
                ?: return@delete call.respond(HttpStatusCode.NotFound)
            if (budgets.clearProjectBudget(projectId) == null) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                projectAdminLog.info("project admin action: action=PROJECT_BUDGET_CLEARED actor={} projectId={}", operatorTag(principal), projectId)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    route("/api/projects/{projectId}/claude-account") {
        get {
            val principal = call.principalOr401() ?: return@get
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_claude_account_get")) return@get
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@get
            val projectId = call.pathParam("projectId") ?: return@get call.respond(HttpStatusCode.NotFound)
            if (projectRepo.get(projectId) == null || !mayReadProject(principal, projectId, "project_claude_account_get")) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.respond(ProjectClaudeAccountResponse(projectRepo.claudeAccount(projectId), claudeAccounts.available()))
        }
        put {
            val principal = call.principalOr401() ?: return@put
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_claude_account_put")) return@put
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@put
            if (!call.requireJsonSameOrigin()) return@put
            val projectId = call.pathParam("projectId") ?: return@put call.respond(HttpStatusCode.NotFound)
            if (projectRepo.get(projectId) == null) return@put call.respond(HttpStatusCode.NotFound)
            val body = runCatching { call.receive<JsonObject>() }.getOrNull()
            val account = body?.get("accountId") as? JsonPrimitive
            if (body?.size != 1 || account?.isString != true || !claudeAccounts.contains(account.content)) {
                return@put call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_account"))
            }
            if (!projectRepo.setClaudeAccount(projectId, account.content)) return@put call.respond(HttpStatusCode.NotFound)
            logClaudeAccountSetting(principal, projectId, account.content)
            call.respond(HttpStatusCode.NoContent)
        }
        delete {
            val principal = call.principalOr401() ?: return@delete
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_claude_account_delete")) return@delete
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@delete
            if (!call.requireJsonSameOrigin()) return@delete
            val projectId = call.pathParam("projectId") ?: return@delete call.respond(HttpStatusCode.NotFound)
            if (!projectRepo.clearClaudeAccount(projectId)) return@delete call.respond(HttpStatusCode.NotFound)
            logClaudeAccountSetting(principal, projectId, null)
            call.respond(HttpStatusCode.NoContent)
        }
    }

    route("/api/projects/{projectId}") {
        get("dashboard") {
            val principal = call.principalOr401() ?: return@get
            if (!call.permitOr403(principal, Permission.READ, "project_dashboard")) return@get
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@get
            val projectId = call.pathParam("projectId")
                ?: return@get call.respond(HttpStatusCode.NotFound)
            val project = projectRepo.get(projectId)
                ?: return@get call.respond(HttpStatusCode.NotFound)
            if (!mayReadProject(principal, projectId, "project_dashboard")) return@get call.respond(HttpStatusCode.NotFound)
            val everyRun = guard.permits(principal, Permission.ORDER_MANAGE, "project_dashboard")
            val scope = if (everyRun) null else principal
            val countsByState = runs.countProjectRunsByState(projectId, scope)
            call.respond(
                ProjectDashboardResponse(
                    project = project.toResponse(),
                    scope = if (everyRun) "ALL" else "OWN",
                    tasks = ProjectTaskCounts(total = countsByState.values.sum(), byState = countsByState),
                    recentRuns = runs.listProjectRuns(projectId, scope, DASHBOARD_RECENT_RUNS).map {
                        // The creator is shown only to the operator, as in GET /api/admin/runs.
                        runs.viewOf(it, targetRepo, createdBy = if (everyRun) it.principal else null, projectRepo = projectRepo)
                    },
                    spend = projectRepo.runSpend(projectId, scope).toResponse(),
                    activity = runs.projectActivity(projectId, scope, DASHBOARD_ACTIVITY).map { it.toResponse() },
                    // The operator's view only: a viewer sees no limit and no consumption of the project.
                    budget = if (everyRun) budgets.projectBudget(projectId).toResponse() else null,
                ),
            )
        }
        // The project chat (V55). Registered only when a chat repository is given. Reads need READ and the project's read scope; sending
        // a message needs ORDER_MANAGE. The message is only stored here: no Task is submitted.
        if (chatRepo != null) {
            get("chat") {
                val principal = call.principalOr401() ?: return@get
                if (!call.permitOr403(principal, Permission.READ, "project_chat_get")) return@get
                val scopedProjectId = call.pathParam("projectId")
                if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@get
                val projectId = call.pathParam("projectId")
                    ?: return@get call.respond(HttpStatusCode.NotFound)
                if (projectRepo.get(projectId) == null || !mayReadProject(principal, projectId, "project_chat_get")) {
                    return@get call.respond(HttpStatusCode.NotFound)
                }
                val session = chatRepo.getSession(projectId)
                    ?: return@get call.respond(HttpStatusCode.NotFound)
                // Only an operator who may confirm a code sees its proposals (the AI never does). The proposer runs here, on the read.
                val actions = if (chatActions != null && mayActOnChat(principal, projectId)) {
                    proposeChatActions(chatActions, projectId) { mayActOnChatCode(principal, projectId, it) }
                } else {
                    emptyList()
                }
                call.respond(chatSessionResponse(chatRepo, session, actions))
            }
            post("chat") {
                val principal = call.principalOr401() ?: return@post
                if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_chat_send")) return@post
                val scopedProjectId = call.pathParam("projectId")
                if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@post
                if (!call.requireJsonSameOrigin()) return@post
                val projectId = call.pathParam("projectId")
                    ?: return@post call.respond(HttpStatusCode.NotFound)
                if (projectRepo.get(projectId) == null || !mayReadProject(principal, projectId, "project_chat_send")) {
                    return@post call.respond(HttpStatusCode.NotFound)
                }
                val input = call.receive<ChatSendMessageRequest>()
                if (input.content.isBlank()) return@post call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_content"))
                if (input.title.length > CHAT_TITLE_MAX) return@post call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_title"))
                val session = chatRepo.getSession(projectId)
                    ?: chatRepo.createSession(projectId, input.title.ifBlank { DEFAULT_CHAT_TITLE })
                val message = chatRepo.appendMessage(session.projectId, "user", input.content)
                call.respond(HttpStatusCode.Created, message.toResponse())
            }
            // The AI reply, streamed as server-sent events over a POST. Registered only with a reply service (the self-development model gateway),
            // so without it the chat only stores messages. Same checks as the POST. The user's message is stored first; see respondChatReply.
            if (chatReply != null) {
                post("chat/stream") {
                    val principal = call.principalOr401() ?: return@post
                    if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_chat_stream")) return@post
                    val scopedProjectId = call.pathParam("projectId")
                    if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@post
                    if (!call.requireJsonSameOrigin()) return@post
                    val projectId = call.pathParam("projectId")
                        ?: return@post call.respond(HttpStatusCode.NotFound)
                    if (projectRepo.get(projectId) == null || !mayReadProject(principal, projectId, "project_chat_stream")) {
                        return@post call.respond(HttpStatusCode.NotFound)
                    }
                    val input = call.receive<ChatSendMessageRequest>()
                    if (input.content.isBlank()) return@post call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_content"))
                    if (input.content.length > ProjectChatReplier.CONTENT_MAX) {
                        return@post call.respond(HttpStatusCode.BadRequest, ProjectError("content_too_long"))
                    }
                    if (input.title.length > CHAT_TITLE_MAX) return@post call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_title"))
                    val session = chatRepo.getSession(projectId)
                        ?: chatRepo.createSession(projectId, input.title.ifBlank { DEFAULT_CHAT_TITLE })
                    // The turn before this one (the same session) is stopped, and has stored its partial reply, before this message is stored.
                    chatTurns.exclusive(session.projectId) {
                        val message = chatRepo.appendMessage(session.projectId, "user", input.content)
                        // The tools run as this operator, in this project (ADR 0023 追補 5). The permissions are read once per turn.
                        val runner = chatTools?.forTurn(session.projectId, principal)
                        call.respondChatReply(chatRepo, chatReply, session.projectId, message, runner)
                    }
                }
            }
        }
        get {
            val principal = call.principalOr401() ?: return@get
            if (!call.permitOr403(principal, Permission.READ, "project_get")) return@get
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@get
            val projectId = call.pathParam("projectId")
                ?: return@get call.respond(HttpStatusCode.NotFound)
            val project = projectRepo.get(projectId)
            if (project == null || !mayReadProject(principal, projectId, "project_get")) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                call.respond(project.toResponse())
            }
        }
        put {
            val principal = call.principalOr401() ?: return@put
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_update")) return@put
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@put
            if (!call.requireJsonSameOrigin()) return@put
            val projectId = call.pathParam("projectId")
                ?: return@put call.respond(HttpStatusCode.NotFound)
            val input = call.receive<ProjectUpdateRequest>()
            val project = projectRepo.updateAsOperator(projectId, input.name, input.description, principal)
            if (project == null) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                call.respond(project.toResponse())
            }
        }
        // Only an empty project is deleted (ADR 0022): nothing is cascaded or unassigned. A project that still has rows is a 409 with the
        // count of each kind; the caller removes them first (see docs/runbook-selfdev.md).
        delete {
            val principal = call.principalOr401() ?: return@delete
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_delete")) return@delete
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@delete
            if (!call.requireJsonSameOrigin()) return@delete
            val projectId = call.pathParam("projectId")
                ?: return@delete call.respond(HttpStatusCode.NotFound)
            when (val result = projectRepo.deleteIfEmpty(projectId)) {
                ProjectDeleteResult.Deleted -> {
                    projectAdminLog.info("project admin action: action=PROJECT_DELETED actor={} projectId={}", operatorTag(principal), projectId)
                    call.respond(HttpStatusCode.NoContent)
                }
                ProjectDeleteResult.NotFound -> call.respond(HttpStatusCode.NotFound)
                is ProjectDeleteResult.NotEmpty -> {
                    projectAdminLog.info(
                        "project admin action: action=PROJECT_DELETE_BLOCKED actor={} projectId={} counts={}",
                        operatorTag(principal),
                        projectId,
                        result.counts.toMap().entries.joinToString(",") { (kind, n) -> "$kind=$n" },
                    )
                    call.respond(HttpStatusCode.Conflict, ProjectNotEmptyError(error = "PROJECT_NOT_EMPTY", counts = result.counts.toMap()))
                }
            }
        }
        // Empties this project into the target (ADR 0022, the drain). The members, budget and Claude account setting of this
        // project are removed (the last ADMIN included, the one place where that is allowed). Operators only. A dry run
        // (the default) only counts. Refused with 409 PROJECT_BUSY while this project has a Run that is not terminal, or a reservation in progress.
        post("drain") {
            val principal = call.principalOr401() ?: return@post
            if (!call.permitOr403(principal, Permission.ORDER_MANAGE, "project_drain")) return@post
            val scopedProjectId = call.pathParam("projectId")
            if (scopedProjectId != null && !call.requireProjectScope(operations, scopedProjectId)) return@post
            if (!call.requireJsonSameOrigin()) return@post
            val dryRun = when (call.request.queryParameters["dryRun"]) {
                null, "true" -> true
                "false" -> false
                else -> return@post call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_dry_run"))
            }
            val projectId = call.pathParam("projectId")
                ?: return@post call.respond(HttpStatusCode.NotFound)
            val input = runCatching { call.receive<ProjectDrainRequest>() }.getOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, ProjectError("invalid_body"))
            if (projectRepo.get(projectId) == null || !mayReadProject(principal, projectId, "project_drain")) {
                return@post call.respond(HttpStatusCode.NotFound)
            }
            // The target is checked with the same rules as a new entity's project (ProjectScope.kt): required, well formed, existing.
            val targetId = input.targetProjectId
            when (val target = projectRepo.scopeOf(targetId)) {
                is ProjectScope.Refused -> return@post call.respond(target.status, ProjectError(target.error))
                is ProjectScope.Assigned -> Unit
            }
            if (targetId == projectId) return@post call.respond(HttpStatusCode.BadRequest, ProjectError("same_project"))
            if (!call.requireProjectScope(operations, targetId)) return@post
            if (!mayReadProject(principal, targetId, "project_drain")) return@post call.respond(HttpStatusCode.NotFound)
            when (val result = drain.drain(projectId, targetId, dryRun)) {
                ProjectDrainResult.NotFound -> {
                    projectAdminLog.info("project admin action: action=PROJECT_DRAIN mode={} result=NOT_FOUND actor={}", drainMode(dryRun), operatorTag(principal))
                    call.respond(HttpStatusCode.NotFound)
                }
                is ProjectDrainResult.Busy -> {
                    projectAdminLog.info(
                        "project admin action: action=PROJECT_DRAIN mode={} result=PROJECT_BUSY actor={} counts={}",
                        drainMode(dryRun),
                        operatorTag(principal),
                        "activeRuns=${result.busy.activeRuns},reservedBudget=${result.busy.reservedBudget}",
                    )
                    call.respond(
                        HttpStatusCode.Conflict,
                        ProjectBusyError(error = "PROJECT_BUSY", counts = mapOf("activeRuns" to result.busy.activeRuns, "reservedBudget" to result.busy.reservedBudget)),
                    )
                }
                is ProjectDrainResult.Done -> {
                    projectAdminLog.info(
                        "project admin action: action=PROJECT_DRAIN mode={} result=OK actor={} counts={}",
                        drainMode(dryRun),
                        operatorTag(principal),
                        result.counts.toMap().entries.joinToString(",") { (kind, n) -> "$kind=$n" },
                    )
                    call.respond(ProjectDrainResponse(dryRun = dryRun, targetProjectId = targetId, counts = result.counts.toMap()))
                }
            }
        }
    }

    route("/api/runs/{runId}/project") {
        put {
            val principal = call.principalOr401() ?: return@put
            if (call.resolveOperation(principal, guard, operations) == null) return@put
            val runId = call.pathParam("runId")
                ?: return@put call.respond(HttpStatusCode.NotFound)
            val run = runs.getAnyTask(RunId(runId))
                ?: return@put call.respond(HttpStatusCode.NotFound)
            val canManage = guard.permits(principal, Permission.ORDER_MANAGE, "project_run_assign")
            if (!canManage && run.principal != principal) {
                // Another principal's Run is indistinguishable from a missing one.
                return@put call.respond(HttpStatusCode.NotFound)
            }
            if (!canManage) {
                return@put call.respond(HttpStatusCode.Forbidden, ProjectError("forbidden"))
            }
            if (!call.requireJsonSameOrigin()) return@put
            val input = call.receive<ProjectAssignRequest>()
            if (!call.requireProjectScope(operations, input.projectId)) return@put
            if (run.projectId != null && !call.requireProjectScope(operations, run.projectId)) return@put
            val assigned = projectRepo.assignRunToProject(runId, input.projectId)
            if (!assigned) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                call.respond(HttpStatusCode.NoContent)
            }
        }
        delete {
            val principal = call.principalOr401() ?: return@delete
            if (call.resolveOperation(principal, guard, operations) == null) return@delete
            val runId = call.pathParam("runId")
                ?: return@delete call.respond(HttpStatusCode.NotFound)
            val run = runs.getAnyTask(RunId(runId))
                ?: return@delete call.respond(HttpStatusCode.NotFound)
            val canManage = guard.permits(principal, Permission.ORDER_MANAGE, "project_run_unassign")
            if (!canManage && run.principal != principal) {
                return@delete call.respond(HttpStatusCode.NotFound)
            }
            if (!canManage) {
                return@delete call.respond(HttpStatusCode.Forbidden, ProjectError("forbidden"))
            }
            if (!call.requireJsonSameOrigin()) return@delete
            if (!call.requireProjectScope(operations, run.projectId)) return@delete
            val unassigned = projectRepo.unassignRun(runId)
            if (!unassigned) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

@Serializable
data class ProjectCreateRequest(val name: String, val description: String? = null)

@Serializable
data class ProjectUpdateRequest(val name: String, val description: String? = null)

@Serializable
data class ProjectAssignRequest(val projectId: String)

@Serializable
data class ProjectRepoRequest(val repoKey: String)

@Serializable
data class ProjectRepoResponse(val repoKey: String)

@Serializable
data class ProjectMemberRequest(val role: String)

@Serializable
data class ProjectMemberImportRequest(val role: String)

/** The body of `POST /api/projects/{id}/drain`: the project that receives every row of this one. */
@Serializable
data class ProjectDrainRequest(val targetProjectId: String)

/** The drain's answer: whether it was a dry run, the target, and the rows of each kind that were (or, for a dry run, would be) moved. */
@Serializable
data class ProjectDrainResponse(val dryRun: Boolean, val targetProjectId: String, val counts: Map<String, Long>)

/** A member: the assignee's id and display name, its role in the project and its state (ACTIVE or DISABLED). */
@Serializable
data class ProjectMemberResponse(val assigneeId: String, /** The worker id (ADR 0033 stage 2 parallel naming). 1:1 with assigneeId while every worker is assignee-derived. */ val workerId: String, val displayName: String, val role: String, val state: String, val assignable: Boolean = false)

@Serializable
data class ProjectMemberRoleResponse(val assigneeId: String, val role: String)

/** The result of a bulk import (`import-all`): the counts only. */
@Serializable
data class ImportAllResponse(
    val dryRun: Boolean,
    val role: String,
    val candidates: Long,
    val added: Long,
    val alreadyMember: Long,
    val disabled: Long,
)

/** The backfill result per table: matched (with a project to give), updated (written), unmatched (stays NULL). */
@Serializable
data class BackfillResponse(val dryRun: Boolean, val tables: List<BackfillTableResponse>)

@Serializable
data class BackfillTableResponse(val table: String, val matched: Long, val updated: Long, val unmatched: Long)

@Serializable
data class ProjectResponse(
    val projectId: String,
    val name: String,
    val description: String?,
    /** Plan / Project の列 (V84・V86、docs/design/30-existing-project-api.md)。この API では読み取り専用。 */
    val status: String,
    val parentId: String?,
    val parentActivityId: String?,
    val currentRevisionId: String?,
)

/** The project dashboard (`GET /api/projects/{id}/dashboard`). Money is decimal yen as a string (the budget screen's form). */
@Serializable
data class ProjectDashboardResponse(
    val project: ProjectResponse,
    /** "ALL": the caller may manage projects, so every Run of the project is counted. "OWN": only the caller's own Runs are. */
    val scope: String,
    val tasks: ProjectTaskCounts,
    val recentRuns: List<TaskRunResponse>,
    val spend: ProjectSpendResponse,
    val activity: List<ProjectActivityResponse>,
    /** The project's monthly budget (ADR 0022, PR-E). Only for the operator (scope "ALL"); null for everyone else. */
    val budget: ProjectBudgetResponse? = null,
)

/**
 * A project's budget for the current JST month (ADR 0022, PR-E). Money is decimal yen as a string. [monthlyLimitJpy], [softRatio],
 * [softLimitJpy] and [remainingJpy] are null when the project has no limit. [softExceeded] is a warning only.
 */
@Serializable
data class ProjectBudgetResponse(
    val projectId: String,
    val period: String,
    val monthlyLimitJpy: String?,
    val softRatio: String?,
    val softLimitJpy: String?,
    val committedJpy: String,
    val reservedJpy: String,
    val remainingJpy: String?,
    val softExceeded: Boolean,
)

/** The body of `PUT /api/projects/{id}/budget`: the limit in whole yen, and the soft ratio (0 < ratio <= 1; default 0.8). */
internal data class ProjectBudgetInput(val monthlyLimitJpy: BigDecimal, val softRatio: BigDecimal)

@Serializable
private data class ProjectClaudeAccountResponse(val accountId: String?, val available: List<ClaudeAccountOption>)

/** The Runs of the dashboard's scope: their total and the count per state (only states that occur). */
@Serializable
data class ProjectTaskCounts(val total: Long, val byState: Map<String, Long>)

/**
 * The ledger cost of the dashboard's Runs, in yen. A Run has no spending limit of its own, so there is no limit here.
 * The Planner's cost is not included (it belongs to a cycle, not to one Run).
 */
@Serializable
data class ProjectSpendResponse(
    val committedJpy: String,
    val reservedJpy: String,
    val lapsedJpy: String,
    val unpricedJpy: String,
    val totalJpy: String,
)

/** One audit event of a Run of the dashboard. Only fixed codes (including an automatic-merge judgement reason in [reasonCode]); no actor and no free text. */
@Serializable
data class ProjectActivityResponse(
    val runId: String,
    val occurredAt: String,
    val action: String,
    val result: String,
    val toState: String? = null,
    val reasonCode: String? = null,
)

/** The body of `POST /api/projects/{id}/chat`. [title] names the session when this message creates it; otherwise it is ignored. */
@Serializable
data class ChatSendMessageRequest(val content: String, val title: String = "")

@Serializable
data class ChatMessageResponse(val id: Long, val sessionId: String, val role: String, val content: String, val createdAt: String)

/** A chat session with its latest messages (oldest first). [sessionId] is the project id. [actions] are the open proposals (ADR 0023). */
@Serializable
data class ChatSessionResponse(
    val sessionId: String,
    val title: String,
    val updatedAt: String,
    val messages: List<ChatMessageResponse>,
    val messageCount: Long,
    /** The open proposals (PROPOSED) for an operator who may confirm them; empty for everyone else. Added with ADR 0023. */
    val actions: List<ChatActionResponse> = emptyList(),
)

/**
 * One open proposal: its ID, the allow-list code, the server's fixed label, the order or Task it is for and when it was proposed. [detail] is set
 * for an approval (TASK_APPROVE, TASK_REJECT) only: what is being approved, read when the chat is read (ADR 0023 stage 2).
 */
@Serializable
data class ChatActionResponse(
    val actionId: String,
    val code: String,
    val label: String,
    val targetId: String?,
    val proposedAt: String,
    val detail: ChatActionDetail? = null,
    /** Who proposed it: RULE (the rule-based proposer) or AI (the chat's AI, through a tool; ADR 0023 追補 5). A fixed code. */
    val origin: String = "RULE",
    /** The member proposals only (MEMBER_ADD, MEMBER_REMOVE): the assignee and, for an add, the role. Read when the chat is read. */
    val member: ChatActionMember? = null,
)

/**
 * The member of a member proposal (ADR 0023 追補 5). [displayName] is the assignee's name as the operators set it (the members route shows the
 * same name to the same operators); it is cut and a control or bidi character gives a fixed marker. [role] is the add's fixed role code.
 */
@Serializable
data class ChatActionMember(val assigneeId: String, val displayName: String?, val role: String? = null)

/**
 * What an approval proposal is about. [taskTitle] is AI-written text (the planner's): it is shown as plain text, marked as such, and never
 * interpreted. It is [safeTaskTitle]'s output (200 code points at most; a control or bidi character gives a fixed marker). [reasonText] is the
 * server's fixed Japanese text for [stateReason]. The Task's body and its paths are never returned here.
 */
@Serializable
data class ChatActionDetail(val taskTitle: String, val stateReason: String?, val reasonText: String)

private const val CHAT_RECENT_MESSAGES = 50
private const val CHAT_TITLE_MAX = 256
private const val DEFAULT_CHAT_TITLE = "Chat"

private fun chatSessionResponse(repo: ProjectChatRepository, session: ProjectChatSessionRow, actions: List<ChatActionResponse>): ChatSessionResponse {
    val count = repo.countMessages(session.projectId)
    val offset = (count - CHAT_RECENT_MESSAGES).coerceAtLeast(0)
    return ChatSessionResponse(
        sessionId = session.projectId,
        title = session.title,
        updatedAt = session.updatedAt.toString(),
        messages = repo.getMessages(session.projectId, CHAT_RECENT_MESSAGES, offset).map { it.toResponse() },
        messageCount = count,
        actions = actions,
    )
}

/**
 * The permission an operator needs for an action of [this] code (ADR 0023 section 4). Each code names one REST operation, and that route's
 * permission is the one it needs. Exhaustive on purpose: a new code does not compile until it names its permission.
 */
internal fun ChatActionCode.permission(): Permission = when (this) {
    ChatActionCode.ORDER_START_CYCLE, ChatActionCode.ORDER_ABANDON_CYCLE -> Permission.ORDER_MANAGE
    // The stop request is the REST route's permission (STOP_REQUEST), not ORDER_MANAGE.
    ChatActionCode.ORDER_STOP_REQUEST -> Permission.STOP_REQUEST
    ChatActionCode.TASK_REPLAN, ChatActionCode.TASK_APPROVE, ChatActionCode.TASK_REJECT -> Permission.GOAL_WRITE
    // The members routes' permission (ADR 0022 PR-D2): ORDER_MANAGE.
    ChatActionCode.MEMBER_ADD, ChatActionCode.MEMBER_REMOVE -> Permission.ORDER_MANAGE
}

/**
 * True when [principal] may act on the chat action [code] in [projectId] (ADR 0023): the code's permission ([ChatActionCode.permission]) in the
 * project's scope, and never the AI principal. Only such an operator is shown the proposal of that code, and only it may confirm or dismiss it.
 */
internal fun chatActionVisibleTo(guard: PermissionGuard, principal: String, projectId: String, code: ChatActionCode): Boolean {
    val access = guard.resolve(principal, legacyAdmin = true)
    return !access.isAi && guard.checkInProject(access, projectId, code.permission(), "project_chat_get") is GuardResult.Allow
}

/**
 * Runs the rule-based proposer (ADR 0023) and returns the open proposals that [visibleTo] allows (the caller's permission for each code). A failure
 * of the proposer never fails the chat read: it is logged with its exception class only (no ids, no text), and the chat answers without proposals.
 */
private fun proposeChatActions(
    repo: ProjectChatActionRepository,
    projectId: String,
    visibleTo: (ChatActionCode) -> Boolean,
): List<ChatActionResponse> {
    try {
        repo.refresh(projectId)
    } catch (e: Exception) {
        projectAdminLog.warn("project chat proposer failed: error={}", e::class.simpleName)
    }
    return repo.proposed(projectId).mapNotNull { row ->
        val code = ChatActionCode.entries.firstOrNull { it.name == row.code }?.takeIf(visibleTo) ?: return@mapNotNull null
        ChatActionResponse(
            actionId = row.actionId,
            code = code.name,
            label = code.label,
            targetId = row.targetId,
            proposedAt = row.proposedAt.toString(),
            detail = if (code == ChatActionCode.TASK_APPROVE || code == ChatActionCode.TASK_REJECT) approvalDetailOf(repo, row.targetId) else null,
            origin = row.origin,
            member = if (code == ChatActionCode.MEMBER_ADD || code == ChatActionCode.MEMBER_REMOVE) {
                row.targetId?.let { id -> ChatActionMember(id, repo.assigneeNameOf(id)?.let(::safeTaskTitle), row.paramCode) }
            } else {
                null
            },
        )
    }
}

/** The detail of an approval proposal's Task, read now (never stored with the proposal). Null when the Task is missing. */
private fun approvalDetailOf(repo: ProjectChatActionRepository, taskId: String?): ChatActionDetail? {
    if (taskId == null) return null
    val task = repo.approvalTaskOf(taskId) ?: return null
    return ChatActionDetail(
        taskTitle = safeTaskTitle(task.title),
        stateReason = task.stateReason,
        reasonText = approvalReasonText(task.stateReason),
    )
}

private fun ProjectChatMessageRow.toResponse() = ChatMessageResponse(
    id = id, sessionId = sessionId, role = role, content = content, createdAt = createdAt.toString(),
)

/** The `delta` frame of the chat reply stream: one piece of the text. */
@Serializable
private class ChatDeltaFrame(val text: String)

/** The `error` frame of the chat reply stream: a fixed code (a gateway error kind, or NO_REPLY / EMPTY_REPLY). Never a message. */
@Serializable
private class ChatErrorFrame(val code: String)

/**
 * The `tool` frame of the chat reply stream (ADR 0023 追補 5): the tool's wire name ("unknown" for a name the server does not know), its fixed
 * status (STARTED, OK, DENIED, PROPOSED, FAILED) and, at the end of a call, its fixed code. Never the arguments or the result's data.
 */
@Serializable
private class ChatToolFrame(val name: String, val status: String, val code: String? = null)

/** Orders the chat turns of a session: a new turn stops the one before it (see [ChatTurnRegistry]). */
private val chatTurns = net.kigawa.kivra.chat.ChatTurnRegistry()
private val chatReplyLog = LoggerFactory.getLogger("net.kigawa.kivra.project.chat")
private val chatJson = Json

/**
 * Streams the reply to [userMessage] (already stored) as server-sent events. Frames: `user` (the stored message, first), `delta` (`{"text"}`),
 * `tool` (`{"name","status","code"}`, around each tool call of [runner]; ADR 0023 追補 5), `done` (the stored assistant message, last on success)
 * and `error` (`{"code"}`, last on failure). The response is 200 from the start, so every failure after it is an `error` frame.
 *
 * Only the assistant's text is stored: the tool calls and their results are never written to the history. A tool call that started finishes
 * before a cancellation is seen (see [ProjectChatReplier.converse]), and the text so far is then stored as below.
 *
 * Storage, decided here: the assistant message is the complete text when the model completed the reply. When the reply ends early (a client
 * that has gone, for example because the operator sent a new message, or a gateway failure or a stream that ends without a completion), the
 * text generated so far is stored instead, unless it is blank. A refusal before any text, and an empty reply, store nothing. The user message
 * stays, because it was stored before this runs. Storing happens before the `done` frame is written, so a client that goes just after the
 * completion still has its reply stored.
 */
private suspend fun ApplicationCall.respondChatReply(
    repo: ProjectChatRepository,
    replier: ProjectChatReplier,
    sessionId: String,
    userMessage: ProjectChatMessageRow,
    runner: ChatToolRunner?,
) {
    // Nothing may hold the frames back: no cache, and no proxy buffering (nginx honours X-Accel-Buffering).
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("X-Accel-Buffering", "no")
    respondTextWriter(ContentType.Text.EventStream) {
        writeChatFrame(this, "user", chatJson.encodeToString(ChatMessageResponse.serializer(), userMessage.toResponse()))
        var completed: String? = null
        var failure: String? = null
        val partial = StringBuilder()
        // The text generated so far, stored when the reply ends early. Runs even when this coroutine is cancelled (a client that has gone).
        suspend fun storePartial() {
            val text = partial.toString()
            if (text.isBlank()) return
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { repo.appendMessage(sessionId, "assistant", text) }
        }
        // A write to a client that has gone throws here; the exception ends the collection, which cancels the model call.
        try {
            replier.converse(sessionId, runner).collect { event ->
                when (event) {
                    is ChatReplyEvent.TextDelta -> partial.append(event.text).also { writeChatFrame(this, "delta", chatJson.encodeToString(ChatDeltaFrame.serializer(), ChatDeltaFrame(event.text))) }
                    is ChatReplyEvent.Tool -> writeChatFrame(
                        this, "tool", chatJson.encodeToString(ChatToolFrame.serializer(), ChatToolFrame(event.name, event.status.name, event.code)),
                    )
                    is ChatReplyEvent.Completed -> { completed = event.text }
                    is ChatReplyEvent.Failed -> { failure = event.code }
                }
            }
        } catch (e: GatewayException) {
            // Refused before the first event (no route, budget or policy).
            failure = e.error.kind.name
        } catch (e: Throwable) {
            // The client went (or the call was cancelled): keep what was generated, then let the exception end the response.
            storePartial()
            throw e
        }
        val text = completed
        if (failure != null || text.isNullOrBlank()) {
            val code = failure ?: if (completed == null) "NO_REPLY" else "EMPTY_REPLY"
            storePartial()
            chatReplyLog.warn("project chat reply incomplete: code={}", code)
            writeChatFrame(this, "error", chatJson.encodeToString(ChatErrorFrame.serializer(), ChatErrorFrame(code)))
            return@respondTextWriter
        }
        val stored = repo.appendMessage(sessionId, "assistant", text)
        writeChatFrame(this, "done", chatJson.encodeToString(ChatMessageResponse.serializer(), stored.toResponse()))
    }
}

/** One server-sent event: its `event` name and its single-line JSON `data`, then flushed. */
private fun writeChatFrame(writer: java.io.Writer, event: String, data: String) {
    writer.write("event: $event\ndata: $data\n\n")
    writer.flush()
}

private const val DASHBOARD_RECENT_RUNS = 10

/** Audit lines of the project administration: fixed codes and ids only. A repository name is never logged. */
private val projectAdminLog = LoggerFactory.getLogger("net.kigawa.kivra.project.admin")

/**
 * Adds [assigneeId] to [projectId] with [role] (or changes its role), as the operator [principal], with the members route's audit line. Shared by
 * `PUT /api/projects/{id}/members/{assigneeId}` and the confirmation of a chat proposal (MEMBER_ADD, ADR 0023 追補 5). The caller checked the
 * permission (ORDER_MANAGE) and the role ([PROJECT_MEMBER_ROLES]).
 */
internal fun ProjectMemberRepository.addAsOperator(projectId: String, assigneeId: String, role: String, principal: String): MemberPutResult {
    val r = put(projectId, assigneeId, role)
    when (r) {
        MemberPutResult.CREATED -> projectAdminLog.info(
            "project admin action: action=PROJECT_MEMBER_ADDED actor={} projectId={} target={} role={}",
            operatorTag(principal), projectId, operatorTag(assigneeId), role,
        )
        MemberPutResult.UPDATED -> projectAdminLog.info(
            "project admin action: action=PROJECT_MEMBER_ROLE_CHANGED actor={} projectId={} target={} role={}",
            operatorTag(principal), projectId, operatorTag(assigneeId), role,
        )
        else -> Unit
    }
    return r
}

/** Removes a member as the operator, with the members route's audit line. Shared by the DELETE route and a chat MEMBER_REMOVE confirmation. */
internal fun ProjectMemberRepository.removeAsOperator(projectId: String, assigneeId: String, principal: String): MemberRemoveResult {
    val r = remove(projectId, assigneeId)
    if (r == MemberRemoveResult.REMOVED) {
        projectAdminLog.info(
            "project admin action: action=PROJECT_MEMBER_REMOVED actor={} projectId={} target={}",
            operatorTag(principal), projectId, operatorTag(assigneeId),
        )
    }
    return r
}

/**
 * Updates the name and description of [projectId], as `PUT /api/projects/{id}` does (the same repository call). Shared with the chat's
 * immediate tool (ADR 0023 追補 5), which also writes an audit line of ids only.
 */
internal fun ProjectRepository.updateAsOperator(projectId: String, name: String, description: String?, principal: String): ProjectRow? {
    val updated = update(projectId, name, description)
    if (updated != null) {
        projectAdminLog.info("project admin action: action=PROJECT_UPDATED actor={} projectId={}", operatorTag(principal), projectId)
    }
    return updated
}

/** The audit mode of a drain: a dry run counts, a real drain writes. */
private fun drainMode(dryRun: Boolean): String = if (dryRun) "DRY_RUN" else "EXECUTE"

/** owner/name as [RepoRef] accepts it (the rule of the self-development target), or null. The value is returned as given. */
internal fun parseRepoKey(value: String): String? {
    val parts = value.split('/')
    if (parts.size != 2) return null
    return runCatching { RepoRef(parts[0], parts[1]) }.getOrNull()?.toString()
}

private fun ProjectMemberRow.toResponse() = ProjectMemberResponse(assigneeId = assigneeId, workerId = assigneeId, displayName = displayName, role = role, state = state, assignable = assignable)

private fun ImportAllResult.toResponse(role: String) = ImportAllResponse(
    dryRun = dryRun,
    role = role,
    candidates = candidates,
    added = added,
    alreadyMember = alreadyMember,
    disabled = disabled,
)

private fun BackfillReport.toResponse() = BackfillResponse(
    dryRun = dryRun,
    tables = tables.map { (table, t) -> BackfillTableResponse(table = table, matched = t.matched, updated = t.updated, unmatched = t.unmatched) },
)
private const val DASHBOARD_ACTIVITY = 30

private fun ProjectSpend.toResponse(): ProjectSpendResponse {
    val total = committedMicroYen + reservedMicroYen + lapsedMicroYen + unpricedMicroYen
    return ProjectSpendResponse(
        committedJpy = microYenToJpy(committedMicroYen),
        reservedJpy = microYenToJpy(reservedMicroYen),
        lapsedJpy = microYenToJpy(lapsedMicroYen),
        unpricedJpy = microYenToJpy(unpricedMicroYen),
        totalJpy = microYenToJpy(total),
    )
}

/** Micro-yen (6 decimal places) as decimal yen with no trailing zeros. */
private fun microYenToJpy(micro: Long): String = BigDecimal.valueOf(micro, 6).stripTrailingZeros().toPlainString()

private fun ProjectActivityEntry.toResponse() = ProjectActivityResponse(
    runId = runId,
    occurredAt = occurredAt.toInstant(ZoneOffset.UTC).toString(),
    action = action,
    result = result,
    toState = toState,
    reasonCode = reasonCode,
)

private fun ProjectRow.toResponse() = ProjectResponse(
    projectId = projectId,
    name = name,
    description = description,
    status = status,
    parentId = parentId,
    parentActivityId = parentActivityId,
    currentRevisionId = currentRevisionId,
)

private fun ProjectBudgetStatus.toResponse(): ProjectBudgetResponse {
    val limit = monthlyLimitJpy
    val ratio = softRatio
    return ProjectBudgetResponse(
        projectId = projectId,
        period = period,
        monthlyLimitJpy = limit?.toPlainString(),
        softRatio = ratio?.stripTrailingZeros()?.toPlainString(),
        softLimitJpy = if (limit != null && ratio != null) limit.multiply(ratio).stripTrailingZeros().toPlainString() else null,
        committedJpy = microYenToJpy(committedMicroYen),
        reservedJpy = microYenToJpy(reservedMicroYen),
        remainingJpy = remainingMicroYen?.let { microYenToJpy(it) },
        softExceeded = softExceeded,
    )
}

private val BUDGET_FIELDS = setOf("monthlyLimitJpy", "softRatio")
private val DEFAULT_SOFT_RATIO = BigDecimal("0.8")

private fun logClaudeAccountSetting(principal: String, projectId: String, accountId: String?) {
    projectAdminLog.info(
        "project admin action: action=PROJECT_CLAUDE_ACCOUNT_SET actor={} projectId={} accountId={}",
        operatorTag(principal), projectId, accountId,
    )
}

/**
 * The body of a budget PUT, or null: not an object, an unknown field, a value that is not a JSON number, or a value the store would refuse.
 * Nothing from the body is echoed back. A missing `softRatio` is the default 0.8.
 */
private suspend fun ApplicationCall.parseBudgetRequest(): ProjectBudgetInput? {
    val body = runCatching { receive<JsonObject>() }.getOrNull() ?: return null
    if (body.keys.any { it !in BUDGET_FIELDS }) return null
    val monthly = body["monthlyLimitJpy"]?.jsonNumber() ?: return null
    val ratio = body["softRatio"]?.let { it.jsonNumber() ?: return null } ?: DEFAULT_SOFT_RATIO
    return runCatching { DbBudgetStore.requireProjectBudget(monthly, ratio) }
        .map { ProjectBudgetInput(monthly, ratio) }
        .getOrNull()
}

/** A JSON number (never a string or a boolean), as a decimal, or null. */
private fun JsonElement.jsonNumber(): BigDecimal? =
    (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBigDecimalOrNull()
