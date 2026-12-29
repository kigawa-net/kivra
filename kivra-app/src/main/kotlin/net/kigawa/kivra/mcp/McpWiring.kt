package net.kigawa.kivra.mcp

import com.auth0.jwk.JwkProvider
import net.kigawa.kivra.auth.OidcJwtConfig
import net.kigawa.kivra.auth.RefreshingJwkProvider
import net.kigawa.kivra.db.DevelopmentRunRepository
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.SelfDevOperatorRepository
import net.kigawa.kivra.db.TaskRequestRepository
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.routes.PermissionGuard
import net.kigawa.kivra.routes.OperationContextService
import net.kigawa.kivra.routes.legacyPermissionGuard

/**
 * Builds the `/mcp` routes' dependencies. Called only when [McpSettings.enabled] is true. The OIDC settings are the REST ones
 * (`KIVRA_OIDC_*`) with the MCP audience. [jwkProvider] is injectable for tests; production leaves it null.
 *
 * The write tool is registered only when [McpSettings.writeEnabled] (ADR 0013 section 5). [selfDevEnabled] is the self-development kill
 * switch: while it is off, the write tool is not listed, and a call is refused with a fixed reason. [maxActiveSelfDev] is the cap of
 * concurrent self-development runs, the same value the REST submission uses. [guard] is the REST routes' permission guard (ADR 0020 PR 3d). Without
 * it the roles are off: the guard of today's rules, with [aiPrincipal]. [tokenAuth] is the entrance for
 * an assignee's API token (ADR 0020 addendum, T2); null (the default) leaves it off.
 */
fun buildMcpRouteDeps(
    settings: McpSettings,
    env: Map<String, String>,
    runs: DevelopmentRunRepository,
    targetRepo: RepoRef?,
    jwkProvider: JwkProvider? = null,
    selfDevEnabled: Boolean = false,
    maxActiveSelfDev: Int = 1,
    /** The AI principal for the legacy guard (used only without [guard]). */
    aiPrincipal: String? = null,
    /** The tasks of the cycle tree ([McpTaskTools], ADR 0019). Set only while the autopilot is on; registered with the task read flag. */
    tasks: SelfDevOperatorRepository? = null,
    guard: PermissionGuard? = null,
    tokenAuth: McpTokenAuth? = null,
    /** The hierarchy (Activity / Order / Task) tools ([McpHierarchyTools]). Set only while the hierarchy switch is on. */
    hierarchy: McpHierarchyDeps? = null,
    /** The plan tools ([McpPlanTools]). Set only while the plan switch is on. */
    plans: McpPlanDeps? = null,
    /** The projects a write tool may assign a run to (ADR 0022). Required while the MCP write switch is on. */
    projects: ProjectRepository? = null,
    /**
     * The requests of ADR 0025 (`kivra_task_request_submit` and `kivra_task_request_list`). Set only while the Task API answers, the same
     * condition as the REST request routes. The submit follows the write switch; the list is always registered while it is set.
     */
    requests: TaskRequestRepository? = null,
    /**
     * The operation context of docs/design/23. Wired, `/mcp` resolves the operation headers of a request (see [McpRouteDeps.operations]).
     * Null (the default) leaves the MCP entrance as before.
     */
    operations: OperationContextService? = null,
): McpRouteDeps? {
    if (!settings.enabled) return null
    val oidc = OidcJwtConfig.fromEnv(env).copy(audience = checkNotNull(settings.audience))
    // The one guard of the routes (the project check of a creation). Without [guard], the roles are off.
    val permissionGuard = guard ?: legacyPermissionGuard(aiPrincipal)
    val tools = McpRunTools(runs, targetRepo, operations).tools() +
        (if (settings.writeEnabled) {
            McpWriteTools(
                runs, selfDevEnabled, maxActiveSelfDev,
                requireNotNull(projects) { "projects is required when the MCP writes are on" },
                operations = operations,
            ).tools()
        } else {
            emptyList()
        }) +
        // The requeue (ADR 0015 amendment 2026-11-18), and the approve, skip and replan (amendment 2026-11-19) need the write switch and the
        // autopilot, as the REST routes need the autopilot.
        (if (settings.writeEnabled) tasks?.let { McpTaskWriteTools(it, operations).tools() } ?: emptyList() else emptyList()) +
        (if (settings.taskReadEnabled) tasks?.let { McpTaskTools(it, settings.taskTextEnabled, operations).tools() } ?: emptyList() else emptyList()) +
        (hierarchy?.let { McpHierarchyTools(it).tools(settings.writeEnabled) } ?: emptyList()) +
        (plans?.let { McpPlanTools(it).tools(settings.writeEnabled) } ?: emptyList()) +
        // The request tools of ADR 0025. The submit follows the write switch; the list answers while the requests exist.
        (requests?.let { requestRepo ->
            val requestProjects = requireNotNull(projects) { "projects is required with the request tools" }
            val all = McpRequestTools(requestRepo, requestProjects, operations).tools()
            if (settings.writeEnabled) all else all.filterNot { it.write }
        } ?: emptyList())
    return McpRouteDeps(
        settings = settings,
        verifier = McpJwtVerifier(oidc, jwkProvider ?: RefreshingJwkProvider(oidc.jwksUrl), settings.agentRole),
        issuer = oidc.issuer,
        dispatcher = McpDispatcher(tools, McpRateLimiter(settings.writeRatePerMinute), permissionGuard),
        rateLimiter = McpRateLimiter(settings.ratePerMinute),
        tokenAuth = tokenAuth,
        guard = guard,
        operations = operations,
    )
}

/** Registers `/mcp` when [deps] is non-null (that is, when enabled). Called from `appModule`. */
internal fun io.ktor.server.routing.Route.registerMcpRoutes(deps: McpRouteDeps?) {
    if (deps != null) configureMcpRoutes(deps)
}
