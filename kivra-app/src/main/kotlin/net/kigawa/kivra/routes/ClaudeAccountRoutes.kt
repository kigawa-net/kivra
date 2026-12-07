package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.config.CLAUDE_ACCOUNT_ID_PATTERN
import net.kigawa.kivra.db.ClaudeAccountCatalog
import net.kigawa.kivra.db.ClaudeAccountRepository

private const val MAX_LABEL = 100
private const val MAX_WIF_ID = 200

/**
 * The operator's registry of named Claude accounts (V68, ADR 0010 追補 9). The WIF ids are not secret: the credentials stay in the proxy.
 * The ids are the same shape the agent and the proxy accept, so a value stored here cannot be used for injection.
 */
@Serializable
internal data class ClaudeAccountEntry(
    val id: String,
    val label: String,
    val federationRuleId: String?,
    val organizationId: String?,
    val serviceAccountId: String?,
    val workspaceId: String?,
    /** False for the environment seed (`KIVRA_CLAUDE_ACCOUNTS`), which is read-only here. */
    val registered: Boolean,
)

@Serializable
internal data class ClaudeAccountListResponse(val accounts: List<ClaudeAccountEntry>)

@Serializable
private data class ClaudeAccountError(val error: String)

internal fun Route.configureClaudeAccountRoutes(
    repo: ClaudeAccountRepository,
    catalog: ClaudeAccountCatalog,
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
) {
    suspend fun ApplicationCall.principalOr401(): String? {
        val principal = identity.principal(request.headers)
        if (principal == null) respond(HttpStatusCode.Unauthorized, ClaudeAccountError("unauthorized"))
        return principal
    }

    // The permission is named in each handler (the roles coverage test reads the registration's body for its first `Permission.X` and
    // compares it with the row of ROUTE_PERMISSIONS); this only answers the refusal.
    suspend fun ApplicationCall.refuse() {
        respond(HttpStatusCode.Forbidden, ClaudeAccountError("forbidden"))
    }

    // The paths are written in full: the roles coverage test reads a registration's own path, so a nested route() would hide it.
    get("/api/claude-accounts") {
        val principal = call.principalOr401() ?: return@get
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "claude_accounts_get")) return@get call.refuse()
        val registered = repo.list().map {
            ClaudeAccountEntry(
                it.accountId, it.label, it.federationRuleId, it.organizationId, it.serviceAccountId, it.workspaceId, true,
            )
        }
        val registeredIds = registered.map { it.id }.toSet()
        val seed = catalog.available().filter { it.id !in registeredIds }.map {
            ClaudeAccountEntry(it.id, it.label, null, null, null, null, false)
        }
        call.respond(ClaudeAccountListResponse((registered + seed).sortedBy { it.id }))
    }

    put("/api/claude-accounts/{accountId}") {
        val principal = call.principalOr401() ?: return@put
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "claude_accounts_put")) return@put call.refuse()
        if (!call.requireJsonSameOrigin()) return@put
        val accountId = call.pathParam("accountId") ?: return@put call.respond(HttpStatusCode.NotFound)
        val body = runCatching { call.receive<JsonObject>() }.getOrNull()
            ?: return@put call.respond(HttpStatusCode.BadRequest, ClaudeAccountError("invalid_body"))
        if (!CLAUDE_ACCOUNT_ID_PATTERN.matches(accountId) || accountId.contains("sk-ant-")) {
            return@put call.respond(HttpStatusCode.BadRequest, ClaudeAccountError("invalid_account_id"))
        }
        val label = body.stringField("label") ?: return@put call.respond(HttpStatusCode.BadRequest, ClaudeAccountError("invalid_label"))
        if (label.isBlank() || label.length > MAX_LABEL) {
            return@put call.respond(HttpStatusCode.BadRequest, ClaudeAccountError("invalid_label"))
        }
        val federation = body.wifField("federation_rule_id")
            ?: return@put call.respond(HttpStatusCode.BadRequest, ClaudeAccountError("invalid_federation_rule_id"))
        val organization = body.wifField("organization_id")
            ?: return@put call.respond(HttpStatusCode.BadRequest, ClaudeAccountError("invalid_organization_id"))
        val serviceAccount = body.wifField("service_account_id")
            ?: return@put call.respond(HttpStatusCode.BadRequest, ClaudeAccountError("invalid_service_account_id"))
        val workspace = body.wifField("workspace_id")
            ?: return@put call.respond(HttpStatusCode.BadRequest, ClaudeAccountError("invalid_workspace_id"))
        repo.put(accountId, label, federation, organization, serviceAccount, workspace)
        call.respond(HttpStatusCode.NoContent)
    }

    delete("/api/claude-accounts/{accountId}") {
        val principal = call.principalOr401() ?: return@delete
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "claude_accounts_delete")) return@delete call.refuse()
        if (!call.requireJsonSameOrigin()) return@delete
        val accountId = call.pathParam("accountId") ?: return@delete call.respond(HttpStatusCode.NotFound)
        if (catalog.available().any { it.id == accountId } && repo.get(accountId) == null) {
            // The environment seed is read-only here: it is removed from the deployment, not from the screen.
            return@delete call.respond(HttpStatusCode.Conflict, ClaudeAccountError("seed_account"))
        }
        if (!repo.delete(accountId)) return@delete call.respond(HttpStatusCode.NotFound)
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun JsonObject.stringField(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

/** A WIF id: a non-empty, single-line value with no surrounding spaces. */
private fun JsonObject.wifField(name: String): String? {
    val v = stringField(name) ?: return null
    if (v.isEmpty() || v.length > MAX_WIF_ID) return null
    if (v.trim() != v) return null
    if (v.any { it.isWhitespace() || it.isISOControl() }) return null
    return v
}
