package net.kigawa.kivra.auth

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The whole-server architecture test of the roles (ADR 0020, PR 3d). A new route, a new MCP tool or a new authentication call must be
 * placed in the permission table on purpose, or the build fails:
 *
 *  - no identity rule of its own in `routes/` and `mcp/` (no comparison with the AI principal, no `requireHuman(`);
 *  - every route registration is in [ROUTE_PERMISSIONS] (the permission it needs) or in [OPEN_ROUTES] (open on purpose, with the reason);
 *  - every `kivra_` MCP tool is in [MCP_TOOL_PERMISSIONS] and passes the same permission to `McpTool(permission = ...)`;
 *  - the authentication entrances that exist today are fixed in [AUTH_CALLS]. PR 3e replaces them with `authenticateMember` and updates it.
 *
 * It reads the source, like [PermissionsArchitectureTest]; it runs from the kivra-app directory.
 */
class RolesCoverageArchitectureTest {
    private val main = File("src/main/kotlin")
    private val base = File(main, "net/kigawa/kivra")

    private fun kotlinFiles(dir: String): List<File> {
        val root = File(base, dir)
        assertTrue(root.isDirectory, "run from the kivra-app directory: $root")
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()
    }

    private fun File.rel(): String = relativeTo(base).invariantSeparatorsPath

    // ---- (a) no identity rule of its own ---------------------------------------------------------------------------------

    /**
     * Files that may name the AI principal or the human-only rule. PermissionGuard.kt is the one entrance that applies the rules. The roles'
     * settings (selfdev/RolesSettings.kt) and the Application.kt wiring are outside routes/ and mcp/, so they are not
     * scanned at all. Nothing in routes/ or mcp/ is allowed today.
     */
    private val IDENTITY_RULE_ALLOWED = setOf("routes/PermissionGuard.kt")

    private val identityRules = listOf(
        Regex("\\baiPrincipal\\s*[!=]="),
        Regex("[!=]=\\s*(?:\\w+\\.)*aiPrincipal\\b"),
        Regex("\\.equals\\([^)]*aiPrincipal"),
        Regex("\\brequireHuman\\("),
    )

    @Test
    fun `routes and mcp keep no identity rule of their own`() {
        val offenders = (kotlinFiles("routes") + kotlinFiles("mcp")).filter { it.rel() !in IDENTITY_RULE_ALLOWED }.flatMap { file ->
            file.readLines().withIndex().flatMap { (i, line) ->
                identityRules.filter { it.containsMatchIn(line) }.map { "${file.rel()}:${i + 1}: ${line.trim()}" }
            }
        }
        assertEquals(emptyList(), offenders, "use PermissionGuard (a Permission), not a comparison with the AI principal")
    }

    // ---- (b) every route has a permission --------------------------------------------------------------------------------

    /** The permission each registered route needs. A route here must also name that permission in its handler (or its shared gate). */
    private val ROUTE_PERMISSIONS: Map<String, Permission> = mapOf(
        "POST /api/tasks" to Permission.SPEND_START,
        "POST /api/runs/{id}/comments" to Permission.SPEND_START,
        "GET /api/runs/{id}" to Permission.READ,
        "GET /api/runs" to Permission.READ,
        "GET /api/runs/{id}/operations" to Permission.READ,
        "POST /api/selfdev/tasks" to Permission.SPEND_START,
        "GET /api/selfdev/runs/{id}" to Permission.READ,
        "GET /api/selfdev/runs" to Permission.READ,
        // "POST /api/selfdev/runs/{id}/merge" to Permission.SPEND_START,
        "GET /api/selfdev/status" to Permission.READ,
        "GET /api/admin/runs" to Permission.READ,
        "GET /api/admin/runs/{id}" to Permission.READ,
        "GET /api/admin/runs/{runId}/execution" to Permission.READ,
        "GET /api/admin/runs/{runId}/execution/events" to Permission.READ,
        "GET /api/admin/runs/{runId}/execution/stream" to Permission.READ,
        "GET /api/admin/budget/status" to Permission.READ,
        // Claude アカウントの登録 (V68, ADR 0010 追補 9): the settings screen adds and removes the named accounts the proxy routes.
        "GET /api/claude-accounts" to Permission.ORDER_MANAGE,
        "PUT /api/claude-accounts/{accountId}" to Permission.ORDER_MANAGE,
        "DELETE /api/claude-accounts/{accountId}" to Permission.ORDER_MANAGE,
        "GET /api/admin/budget/fx" to Permission.READ,
        "POST /api/admin/budget/acknowledge" to Permission.BUDGET_OVERRIDE,
        "PUT /api/admin/budget/daily" to Permission.BUDGET_OVERRIDE,
        "DELETE /api/admin/budget/daily" to Permission.BUDGET_OVERRIDE,
        "POST /api/admin/selfdev/runs/{id}/release" to Permission.BUDGET_OVERRIDE,
        "POST /api/admin/selfdev/runs/{id}/release-unbound-pr" to Permission.BUDGET_OVERRIDE,
        "POST /api/admin/selfdev/runs/{id}/release-stuck-developing" to Permission.BUDGET_OVERRIDE,
        // P4c: the current order loop is deleted (hierarchy one-way). The project-scoped aliases below run the same
        // handlers as the remaining routes, so they need the same permission.
        "GET /api/projects/{projectId}/tasks" to Permission.READ,
        "POST /api/projects/{projectId}/tasks" to Permission.GOAL_WRITE,
        "GET /api/projects/{projectId}/memory" to Permission.READ_TEXT,
        "GET /api/projects/{projectId}/assignees" to Permission.ASSIGNEE_MANAGE,
        // The Run aliases (ADR 0022 PR-I): the same handlers as the old Run routes above (the list and the submission).
        "GET /api/projects/{projectId}/runs" to Permission.READ,
        "POST /api/projects/{projectId}/runs" to Permission.SPEND_START,
        // The autopilot and task routes: SelfDevAutopilotRoutes.kt, on the V40 Task model.
        "GET /api/selfdev/autopilot" to Permission.READ,
        "GET /api/selfdev/autopilot/promotion" to Permission.READ,
        "POST /api/selfdev/autopilot/pause" to Permission.ORDER_MANAGE,
        "POST /api/selfdev/autopilot/resume" to Permission.ORDER_MANAGE,
        "POST /api/selfdev/autopilot/auto-merge/pause" to Permission.ORDER_MANAGE,
        "POST /api/selfdev/autopilot/auto-merge/resume" to Permission.ORDER_MANAGE,
        "POST /api/selfdev/autopilot/reset-breaker" to Permission.ORDER_MANAGE,
        "GET /api/selfdev/tasks/{id}" to Permission.READ,
        "POST /api/selfdev/tasks/{id}/approve" to Permission.GOAL_WRITE,
        "POST /api/selfdev/tasks/{id}/reject" to Permission.GOAL_WRITE,
        "POST /api/selfdev/tasks/{id}/requeue" to Permission.GOAL_WRITE,
        "GET /api/selfdev/memory" to Permission.READ_TEXT,
        "POST /api/selfdev/memory/{id}/delete" to Permission.GOAL_WRITE,
        "POST /api/selfdev/memory/delete-by-condition" to Permission.GOAL_WRITE,
        // The assignee admin API (PR T3): ASSIGNEE_MANAGE, judged by the effective access in SHADOW too, and 503 with the roles off.
        "GET /api/selfdev/assignees" to Permission.ASSIGNEE_MANAGE,
        "POST /api/selfdev/assignees" to Permission.ASSIGNEE_MANAGE,
        "GET /api/selfdev/assignees/{id}/members" to Permission.ASSIGNEE_MANAGE,
        "POST /api/selfdev/assignees/{id}/role" to Permission.ASSIGNEE_MANAGE,
        "POST /api/selfdev/assignees/{id}/disable" to Permission.ASSIGNEE_MANAGE,
        "POST /api/selfdev/assignees/{id}/enable" to Permission.ASSIGNEE_MANAGE,
        "POST /api/selfdev/assignees/{id}/members" to Permission.ASSIGNEE_MANAGE,
        "DELETE /api/selfdev/assignees/{id}/members/{memberRef}" to Permission.ASSIGNEE_MANAGE,
        "POST /api/selfdev/assignees/{id}/tokens" to Permission.ASSIGNEE_MANAGE,
        "GET /api/selfdev/assignees/{id}/tokens" to Permission.ASSIGNEE_MANAGE,
        "POST /api/selfdev/assignees/{id}/tokens/{tokenRef}/revoke" to Permission.ASSIGNEE_MANAGE,
        // The approval requests for a Task (ADR 0025): submit and cancel by the requester, decide by an approver who is not the requester.
        "POST /api/projects/{projectId}/requests" to Permission.REQUEST_SUBMIT,
        "GET /api/projects/{projectId}/requests" to Permission.READ,
        "GET /api/projects/{projectId}/requests/{id}" to Permission.READ,
        "POST /api/projects/{projectId}/requests/{id}/approve" to Permission.REQUEST_DECIDE,
        "POST /api/projects/{projectId}/requests/{id}/reject" to Permission.REQUEST_DECIDE,
        "POST /api/projects/{projectId}/requests/{id}/cancel" to Permission.REQUEST_SUBMIT,
        // The hierarchy (Activity / Order / Task) reads and creations: reads are READ, creations are operator-only (ORDER_MANAGE).
        "GET /api/hierarchy/events" to Permission.READ,
        "GET /api/hierarchy/activities" to Permission.READ,
        "POST /api/hierarchy/activities" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/activities/{id}" to Permission.READ,
        "GET /api/hierarchy/activities/{id}/children" to Permission.READ,
        "PATCH /api/hierarchy/activities/{id}/operation" to Permission.ORDER_MANAGE,
        "PATCH /api/hierarchy/activities/{id}" to Permission.ORDER_MANAGE,
        "DELETE /api/hierarchy/activities/{id}" to Permission.ORDER_MANAGE,
        "PATCH /api/hierarchy/orders/{id}" to Permission.ORDER_MANAGE,
        "DELETE /api/hierarchy/orders/{id}" to Permission.ORDER_MANAGE,
        "PATCH /api/hierarchy/tasks/{id}" to Permission.ORDER_MANAGE,
        "DELETE /api/hierarchy/tasks/{id}" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/orders" to Permission.READ,
        "POST /api/hierarchy/orders" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/orders/{id}" to Permission.READ,
        "GET /api/hierarchy/orders/{id}/children" to Permission.READ,
        "GET /api/hierarchy/tasks" to Permission.READ,
        "POST /api/hierarchy/tasks" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/tasks/{id}" to Permission.READ,
        "GET /api/hierarchy/tasks/{id}/children" to Permission.READ,
        "GET /api/hierarchy/activities/{id}/bindings" to Permission.READ,
        "GET /api/hierarchy/orders/{id}/bindings" to Permission.READ,
        "GET /api/hierarchy/tasks/{id}/bindings" to Permission.READ,
        "GET /api/hierarchy/bindings/impact" to Permission.READ,
        "DELETE /api/hierarchy/bindings" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/activities/{id}/budgets" to Permission.READ,
        "POST /api/hierarchy/activities/{id}/budgets" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/activities/{id}/allocations" to Permission.READ,
        "POST /api/hierarchy/activities/{id}/allocations" to Permission.ORDER_MANAGE,
        "DELETE /api/hierarchy/activities/{id}/allocations" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/activities/{id}/reservations" to Permission.READ,
        "POST /api/hierarchy/activities/{id}/reservations" to Permission.ORDER_MANAGE,
        "DELETE /api/hierarchy/reservations/{id}" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/reservations/{id}/settle" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/activities/{id}/costs" to Permission.READ,
        "GET /api/hierarchy/orders/{id}/costs" to Permission.READ,
        "GET /api/hierarchy/tasks/{id}/costs" to Permission.READ,
        "GET /api/hierarchy/activities/{id}/budget-requests" to Permission.READ,
        "POST /api/hierarchy/activities/{id}/budget-requests" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/budget-requests/{id}/decide" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/budget-overview" to Permission.READ,
        "POST /api/hierarchy/bindings" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/orders/{id}/dependencies" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/orders/{id}/dependencies" to Permission.READ,
        "DELETE /api/hierarchy/orders/{id}/dependencies" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/tasks/{id}/dependencies" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/tasks/{id}/dependencies" to Permission.READ,
        "DELETE /api/hierarchy/tasks/{id}/dependencies" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/messages" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/messages" to Permission.READ,
        "POST /api/hierarchy/messages/{id}/acknowledge" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/messages/pending" to Permission.READ,
        "POST /api/hierarchy/messages/{id}/redeliver" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/activities/{id}/execute" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/modifications" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/modifications" to Permission.READ,
        "GET /api/hierarchy/modifications/{id}" to Permission.READ,
        "POST /api/hierarchy/modifications/{id}/decide" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/modifications/{id}/apply" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/modifications/{id}/revisions" to Permission.READ,
        "POST /api/hierarchy/tasks/{id}/runs" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/tasks/{id}/runs" to Permission.READ,
        "POST /api/hierarchy/runs/{id}/stop" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/runs/{id}/finish" to Permission.ORDER_MANAGE,
        "POST /api/hierarchy/runs/{id}/artifacts" to Permission.ORDER_MANAGE,
        "GET /api/hierarchy/runs/{id}/artifacts" to Permission.READ,
        // 操作コンテキスト (V87): 通常モードの User Activity 選択、特権モードの開始、User Activity への対応付け。
        "GET /api/operation-context/user-activities" to Permission.READ,
        "GET /api/operation-context/member-candidates" to Permission.ASSIGNEE_MANAGE,
        "GET /api/operation-context/keycloak-users" to Permission.ASSIGNEE_MANAGE,
        "GET /api/operation-context/activities/{id}/members" to Permission.ASSIGNEE_MANAGE,
        "POST /api/operation-context/activities/{id}/members" to Permission.ASSIGNEE_MANAGE,
        "DELETE /api/operation-context/activities/{id}/members" to Permission.ASSIGNEE_MANAGE,
        "DELETE /api/operation-context/activities/{id}/members/{memberRef}" to Permission.ASSIGNEE_MANAGE,
        "POST /api/operation-context/privileged/start" to Permission.PRIVILEGED_MODE,
        // Plan / Planner / Project (V84, docs/design/20-plan-project.md). Plan の確定と適用は別の操作 (§12)。
        "POST /api/plans" to Permission.ORDER_MANAGE,
        "GET /api/plans" to Permission.READ,
        "GET /api/plans/{id}" to Permission.READ,
        "POST /api/plans/{id}/invitations" to Permission.ORDER_MANAGE,
        "GET /api/plans/{id}/invitations" to Permission.READ,
        "GET /api/invitations/{invitationId}" to Permission.READ,
        "GET /api/invitations" to Permission.READ,
        "GET /api/plans/{id}/planners" to Permission.READ,
        "POST /api/plans/{id}/invitations/{invitationId}/accept" to Permission.ORDER_MANAGE,
        "POST /api/plans/{id}/invitations/{invitationId}/decline" to Permission.ORDER_MANAGE,
        "POST /api/plans/{id}/invitations/{invitationId}/revoke" to Permission.ORDER_MANAGE,
        "POST /api/plans/{id}/planners/{plannerId}/leave" to Permission.ORDER_MANAGE,
        "POST /api/plans/{id}/planners/{plannerId}/remove" to Permission.ORDER_MANAGE,
        "POST /api/plans/{id}/revisions" to Permission.ORDER_MANAGE,
        "GET /api/plans/{id}/planners/{plannerId}/context" to Permission.READ,
        "GET /api/plans/{id}/planners/{plannerId}/memory" to Permission.READ,
        "POST /api/plans/{id}/planners/{plannerId}/memory" to Permission.ORDER_MANAGE,
        "GET /api/plans/{id}/revisions/{revisionId}/judgements" to Permission.READ,
        "POST /api/plans/{id}/revisions/{revisionId}/judgements" to Permission.ORDER_MANAGE,
        "GET /api/plans/{id}/costs" to Permission.READ,
        "POST /api/plans/{id}/planners/{plannerId}/costs" to Permission.ORDER_MANAGE,
        "GET /api/plans/{id}/audit" to Permission.READ,
        "GET /api/plans/{id}/revisions" to Permission.READ,
        "GET /api/plans/{id}/messages" to Permission.READ,
        "POST /api/plans/{id}/messages" to Permission.ORDER_MANAGE,
        "POST /api/plans/{id}/review" to Permission.ORDER_MANAGE,
        "POST /api/plans/{id}/finalize" to Permission.ORDER_MANAGE,
        "POST /api/plans/{id}/apply" to Permission.ORDER_MANAGE,
        "POST /api/plans/{id}/status" to Permission.ORDER_MANAGE,
        "GET /api/plan-projects/{id}" to Permission.READ,
        "GET /api/plan-projects/{id}/children" to Permission.READ,
        "GET /api/plan-projects/{id}/audit" to Permission.READ,
        "GET /api/plan-projects/{id}/revisions" to Permission.READ,
        "POST /api/plan-projects/{id}/status" to Permission.ORDER_MANAGE,
    )

    /** Routes that need no permission, on purpose: public pages and probes, the agent's own API (its own token), and the dev-only routes. */
    private val OPEN_ROUTES: Map<String, String> = buildMap {
        // The public landing page at / and its same-origin assets under /lp/ (static HTML/CSS, no API). /ui and /ui/ only
        // redirect to /ui/compose (the legacy vanilla UI assets /ui/app.js and /ui/app.css were removed).
        for (r in listOf("GET /health", "GET /ready", "GET /metrics", "GET /", "GET /lp", "GET /lp/", "GET /lp/{file}",
            "GET /ui", "GET /ui/",
            "GET /ui/compose", "GET /ui/compose/", "GET /ui/compose/kivra-web.js",
            "GET /ui/compose/favicon.svg", "GET /favicon.ico",
            "GET /ui/compose/{wasmFile}")) put(r, "PUBLIC")
        for (r in listOf(
            "POST /api/agent/v1/claim",
            "POST /api/agent/v1/attempts/{attemptId}/heartbeat",
            "POST /api/agent/v1/attempts/{attemptId}/fail",
            "POST /api/agent/v1/attempts/{attemptId}/result",
            "POST /api/agent/v1/attempts/{attemptId}/events",
            "GET /api/agent/v1/attempts/{attemptId}/status",
            // ADR 0010 追補 9: the proxy reads the named Claude accounts, authenticated by the agent token like the other agent routes.
            "GET /api/agent/v1/claude-accounts",
            // The agent's allowlist refresh (ADR 0010 追補 9): the ids only, same token, same rules.
            "GET /api/agent/v1/claude-account-ids",
        )) put(r, "AGENT")
        // /me tells every authenticated operator what the UI may show (role and permissions, no identifier). It must answer with no role too.
        put("GET /api/selfdev/me", "ME")
        // 特権モードの終了は本人の認証だけで行える (権限を失った後でも自分の付与を失効できる)。
        put("POST /api/operation-context/privileged/stop", "OPERATION CONTEXT STOP")
        // OIDC session routes (login, callback, logout, and /me) are handled by cookie-based session auth, not role permissions.
        for (r in listOf("GET /api/auth/login", "GET /api/auth/callback", "POST /api/auth/logout", "GET /api/auth/me")) put(r, "OIDC SESSION")
        // The ai-scheduler callback authenticates with its own shared secret, not member auth (no auth in ai-scheduler Phase 1).
        put("POST /api/scheduler/callback", "SCHEDULER CALLBACK")
        for (r in listOf("GET /api/dev/tasks", "GET /api/dev/runs/preview", "POST /api/dev/tasks", "GET /api/dev/runs/{id}")) put(r, "DEV")
    }

    private class Registration(val file: File, val key: String, val body: String)

    private val registration = Regex("(?m)^\\s*(get|post|patch|put|delete)\\(\"(/[^\"]*)\"")

    private fun registrations(): List<Registration> = kotlinFiles("routes").flatMap { file ->
        val text = file.readText()
        val found = registration.findAll(text).toList()
        found.mapIndexed { i, m ->
            val end = found.getOrNull(i + 1)?.range?.first ?: text.length
            val body = text.substring(m.range.first, end).substringBefore("\n}")
            Registration(file, "${m.groupValues[1].uppercase()} ${m.groupValues[2]}", body)
        }
    }

    /**
     * The registration's text, followed by the same file's handlers (`name(deps, call)`) and shared permission gates
     * (`call.name(identity, guard)`) it invokes.
     */
    private fun Registration.withHandlers(): String {
        val text = file.readText()
        val handlerCall = Regex("\\b(?:call\\.)?([a-z][A-Za-z]+)\\((?:deps, call|identity, guard)\\)")
        val called = handlerCall.findAll(body).map { it.groupValues[1] }.toSet()
        return body + called.joinToString("") { name -> functionText(text, name) }
    }

    /** The top-level private suspend function in [text], optionally on ApplicationCall, through its closing brace in column 0. */
    private fun functionText(text: String, name: String): String {
        val start = Regex("(?m)^private suspend fun (?:ApplicationCall\\.)?$name\\(").find(text)?.range?.first ?: return ""
        val end = Regex("(?m)^}$").find(text, start)?.range?.last ?: text.length - 1
        return text.substring(start, end + 1)
    }

    @Test
    fun `every route registration is in the permission table or the open list`() {
        val found = registrations()
        assertTrue(found.size > 50, "the scan found only ${found.size} registrations")
        val unlisted = found.map { it.key }.filter { it !in ROUTE_PERMISSIONS && it !in OPEN_ROUTES }
        assertEquals(emptyList(), unlisted, "a new route needs a row in ROUTE_PERMISSIONS (or OPEN_ROUTES, with its reason)")
        val both = ROUTE_PERMISSIONS.keys.intersect(OPEN_ROUTES.keys)
        assertEquals(emptySet(), both)
        // A row that no route registers is a stale row.
        val registered = found.map { it.key }.toSet()
        assertEquals(emptySet(), (ROUTE_PERMISSIONS.keys + OPEN_ROUTES.keys) - registered, "a row without a route")
    }

    /**
     * Routes whose permission depends on a value of the request's row (ADR 0023): the handler resolves it per code,
     * so the first-permission rule does not apply to them. Empty since P4c removed the chat confirm/dismiss routes;
     * kept for the next per-code route.
     */
    private val PER_CODE_PERMISSION_ROUTES = emptySet<String>()

    @Test
    fun `a route's handler names the permission its row says`() {
        val permissionName = Regex("Permission\\.([A-Z_]+)")
        // The execution routes check READ in one shared gate (RunExecutionRoutes.kt), not in each handler.
        val sharedGate = setOf("routes/RunExecutionRoutes.kt")
        for (r in registrations()) {
            val expected = ROUTE_PERMISSIONS[r.key] ?: continue
            if (r.key in PER_CODE_PERMISSION_ROUTES) {
                assertTrue(r.file.readText().contains("permissionOfChatAction("), "${r.key}: the permission must come from the action's code")
                continue
            }
            val named = permissionName.find(r.withHandlers())?.groupValues?.get(1)
            if (r.file.rel() in sharedGate) {
                assertTrue(r.file.readText().contains("Permission.${expected.name}"), "${r.key}: ${r.file.rel()} must check ${expected.name}")
            } else {
                assertEquals(expected.name, named, "${r.key} (${r.file.rel()}): the handler's first permission is not the row's")
            }
        }
        // The open routes name no permission at all.
        for (r in registrations().filter { it.key in OPEN_ROUTES }) {
            assertTrue(!r.body.contains("guard.permit") && !r.body.contains("Permission."), "${r.key} is open on purpose but checks a permission")
        }
    }

    // ---- (c) every MCP tool has a permission -----------------------------------------------------------------------------

    private val MCP_TOOL_PERMISSIONS: Map<String, Permission> = mapOf(
        "kivra_run_list" to Permission.READ,
        "kivra_run_get" to Permission.READ,
        "kivra_task_list" to Permission.READ,
        // "kivra_goal_list" to Permission.READ,
        // "kivra_goal_get" to Permission.READ,
        // "kivra_goal_get_titles" to Permission.READ_TEXT,
        "kivra_selfdev_start" to Permission.SPEND_START,
        "kivra_task_request_submit" to Permission.REQUEST_SUBMIT,
        "kivra_task_request_list" to Permission.READ,
        "kivra_task_requeue" to Permission.GOAL_WRITE,
        "kivra_task_approve" to Permission.GOAL_WRITE,
        "kivra_task_skip" to Permission.GOAL_WRITE,
        "kivra_task_replan" to Permission.GOAL_WRITE,
        "kivra_hierarchy_activity_get" to Permission.READ,
        "kivra_hierarchy_order_get" to Permission.READ,
        "kivra_hierarchy_task_get" to Permission.READ,
        "kivra_hierarchy_activity_create" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_order_create" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_task_create" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_message_send" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_message_list" to Permission.READ,
        "kivra_hierarchy_modification_get" to Permission.READ,
        "kivra_hierarchy_modification_list" to Permission.READ,
        "kivra_hierarchy_activity_binding_list" to Permission.READ,
        "kivra_hierarchy_order_binding_list" to Permission.READ,
        "kivra_hierarchy_task_binding_list" to Permission.READ,
        "kivra_hierarchy_binding_revoke" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_binding_grant" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_modification_request" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_modification_decide" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_modification_apply" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_run_start" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_run_stop" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_run_list" to Permission.READ,
        "kivra_hierarchy_run_finish" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_artifact_attach" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_artifact_list" to Permission.READ,
        "kivra_hierarchy_activity_operation_update" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_activity_update" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_order_update" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_task_update" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_activity_delete" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_order_delete" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_task_delete" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_order_dependency_remove" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_task_dependency_remove" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_activity_children" to Permission.READ,
        "kivra_hierarchy_order_children" to Permission.READ,
        "kivra_hierarchy_task_children" to Permission.READ,
        "kivra_hierarchy_order_dependency_add" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_order_dependency_list" to Permission.READ,
        "kivra_hierarchy_task_dependency_add" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_task_dependency_list" to Permission.READ,
        "kivra_hierarchy_modification_revisions" to Permission.READ,
        "kivra_hierarchy_message_acknowledge" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_message_pending" to Permission.READ,
        "kivra_hierarchy_message_redeliver" to Permission.ORDER_MANAGE,
        "kivra_hierarchy_activity_execute" to Permission.ORDER_MANAGE,
        "kivra_plan_list" to Permission.READ,
        "kivra_plan_get" to Permission.READ,
        "kivra_plan_planners" to Permission.READ,
        "kivra_plan_invitations" to Permission.READ,
        "kivra_plan_revisions" to Permission.READ,
        "kivra_plan_audit" to Permission.READ,
        "kivra_plan_costs" to Permission.READ,
        "kivra_plan_context" to Permission.READ,
        "kivra_plan_judgements" to Permission.READ,
        "kivra_plan_create" to Permission.ORDER_MANAGE,
        "kivra_plan_invite" to Permission.ORDER_MANAGE,
        "kivra_plan_invitation_accept" to Permission.ORDER_MANAGE,
        "kivra_plan_invitation_decline" to Permission.ORDER_MANAGE,
        "kivra_plan_invitation_revoke" to Permission.ORDER_MANAGE,
        "kivra_plan_planner_leave" to Permission.ORDER_MANAGE,
        "kivra_plan_planner_remove" to Permission.ORDER_MANAGE,
        "kivra_plan_revision_add" to Permission.ORDER_MANAGE,
        "kivra_plan_review" to Permission.ORDER_MANAGE,
        "kivra_plan_finalize" to Permission.ORDER_MANAGE,
        "kivra_plan_apply" to Permission.ORDER_MANAGE,
        "kivra_plan_status" to Permission.ORDER_MANAGE,
        "kivra_plan_cost_add" to Permission.ORDER_MANAGE,
        "kivra_plan_memory_add" to Permission.ORDER_MANAGE,
        "kivra_plan_judge" to Permission.ORDER_MANAGE,
        // "kivra_goal_stop" to Permission.GOAL_STOP,
        // "kivra_goal_submit" to Permission.GOAL_WRITE,
    )

    @Test
    fun `every MCP tool is in the permission table and passes the same permission to McpTool`() {
        val constructor = Regex("=\\s*McpTool\\(")
        val found = mutableMapOf<String, String?>()
        for (file in kotlinFiles("mcp")) {
            val text = file.readText()
            val starts = constructor.findAll(text).toList()
            starts.forEachIndexed { i, m ->
                val end = starts.getOrNull(i + 1)?.range?.first ?: text.length
                val body = text.substring(m.range.first, end)
                val permission = Regex("\\bpermission\\s*=\\s*Permission\\.([A-Z_]+)").find(body)?.groupValues?.get(1)
                // Every McpTool( names its permission (no allow-list), whether or not it is a kivra_ tool.
                assertTrue(permission != null, "${file.rel()}: a McpTool( without an explicit permission = Permission.X")
                val name = Regex("name\\s*=\\s*\"(kivra_[a-z_]+)\"").find(body)?.groupValues?.get(1)
                assertTrue(name != null, "${file.rel()}: a McpTool without a kivra_ name")
                found[name!!] = permission
            }
        }
        assertEquals(MCP_TOOL_PERMISSIONS.keys, found.keys, "a tool needs a row in MCP_TOOL_PERMISSIONS, and a row needs a tool")
        for ((name, permission) in found) {
            assertEquals(MCP_TOOL_PERMISSIONS.getValue(name).name, permission, "$name: McpTool(permission = ...) must be the row's permission")
        }
    }

    // ---- (d) the authentication entrances are fixed ----------------------------------------------------------------------

    /**
     * Each file and how many direct calls of an authentication entrance it makes today. These are the entrances PR 3e replaces with
     * `authenticateMember`; it updates this table. A new file, or a new call, fails the test until it is added here on purpose. Nothing
     * outside routes/ and mcp/ may make such a call (the implementations are the entrances themselves).
     *
     * Authentication call types:
     *  - `operators.authenticate(` — Roles-based authentication (SelfDevAutopilotRoutes, SelfDevMemoryRoutes, SelfDevAssigneeRoutes)
     *  - `identity.principal(` — Task API identity resolution (TaskApiRoutes, OperationApiRoutes, RunViewRoutes, SelfDevRoutes, SelfDevAdminRoutes,
     *    BudgetAdminRoutes, ProjectRoutes, RunExecutionRoutes)
     *  - `identity.authenticate(` — Agent API's own identity (AgentApiRoutes, not a member)
     *  - `verifier.authenticate(` + `tokenAuth?.authenticate(` — MCP token and assignee API token (McpRoutes, count = 2 for both entrances)
     *
     * MetricsRoutes makes none: it has no member authentication.
     */
    private val AUTH_CALLS: Map<String, Int> = mapOf(
        "routes/SelfDevAutopilotRoutes.kt" to 1,

        "routes/SelfDevMemoryRoutes.kt" to 1,
        // PR T3: the assignee admin API and /me share one `operators.authenticate(` (the roles' routes, then `guard.resolve`).
        "routes/SelfDevAssigneeRoutes.kt" to 1,
        "routes/TaskApiRoutes.kt" to 4,
        // ADR 0025: the six approval-request handlers each resolve the Task API identity once.
        "routes/TaskRequestRoutes.kt" to 6,
        // The eleven hierarchy communication handlers each resolve the Task API identity once.
        "routes/HierarchyCommsRoutes.kt" to 11,
        // The thirty-two hierarchy handlers each resolve the Task API identity once.
        "routes/HierarchyRoutes.kt" to 32,
        // Hierarchy の変更通知 (SSE) は接続時に 1 回だけ認証する。
        "routes/HierarchyEventRoutes.kt" to 1,
        // Operation context (V87): nine handlers each resolve the Task API identity once (member candidates + Keycloak user search).
        "routes/OperationContextRoutes.kt" to 9,
        // The five run/artifact handlers each resolve the Task API identity once.
        "routes/HierarchyRunRoutes.kt" to 6,
        // The thirteen budget handlers each resolve the Task API identity once.
        "routes/HierarchyBudgetRoutes.kt" to 16,
        "routes/OperationApiRoutes.kt" to 1,
        // Issue #387: the Project API now resolves the caller's Task API identity once per handler.
        "routes/ProjectRoutes.kt" to 1,
        // Plan / Planner / Project: one shared gate (`authorized`) resolves the Task API identity.
        "routes/PlanRoutes.kt" to 1,
        "routes/RunViewRoutes.kt" to 3,
        "routes/SelfDevRoutes.kt" to 3,
        "routes/SelfDevAdminRoutes.kt" to 3,
        // ADR 0010 追補 9: the Claude account registry resolves the Task API identity once per handler.
        "routes/ClaudeAccountRoutes.kt" to 1,
        "routes/BudgetAdminRoutes.kt" to 4,
        "routes/RunExecutionRoutes.kt" to 1,
        "routes/AgentApiRoutes.kt" to 1,
        "mcp/McpRoutes.kt" to 2,
    )

    private val authCall = Regex("\\b(?:operators|identity|verifier|tokenAuth\\?)\\.(?:authenticate|principal)\\(")

    @Test
    fun `the direct authentication calls are exactly the fixed list`() {
        val actual = main.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(base).invariantSeparatorsPath to authCall.findAll(it.readText()).count() }
            .filter { it.second > 0 }
            .sortedBy { it.first }
            .toMap()
        assertEquals(AUTH_CALLS.toSortedMap(), actual.toSortedMap(), "update AUTH_CALLS only with the change that moves an entrance (PR 3e)")
    }
}
