package net.kigawa.kivra.mcp

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.oidcOwnerKey
import net.kigawa.kivra.auth.OidcTestTokens
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.routes.PermissionGuard
import net.kigawa.kivra.routes.legacyPermissionGuard

/**
 * Standalone 付与 tool。割り当て表に従い、範囲内で対象へ書き戻す。
 */
class McpHierarchyBindingGrantTest {
    private val clock: Clock = Clock.systemUTC()
    private val repo = RepoRef("kigawa-net", "kivra")
    private val aliceOwner = oidcOwnerKey(OidcTestTokens.ISSUER, "sub-alice")!!

    private val readToken get() = McpTestTokens.token(subject = "sub-bob", scope = "${McpTestTokens.READ_SCOPE} $SCOPE_HIERARCHY_READ")
    private val writeToken
        get() = McpTestTokens.token(
            subject = "sub-bob",
            scope = "${McpTestTokens.READ_SCOPE} $SCOPE_HIERARCHY_READ $SCOPE_HIERARCHY_WRITE",
        )

    private fun env(): Map<String, String> = mapOf(
        "KIVRA_AUTH_MODE" to "oidc-jwt",
        "KIVRA_OIDC_ISSUER" to OidcTestTokens.ISSUER,
        "KIVRA_OIDC_AUDIENCE" to OidcTestTokens.AUDIENCE,
        "KIVRA_OIDC_REQUIRED_ROLE" to OidcTestTokens.REQUIRED_ROLE,
        McpSettings.ENV_ENABLED to "true",
        McpSettings.ENV_AUDIENCE to McpTestTokens.MCP_AUDIENCE,
        McpSettings.ENV_ALLOWED_HOSTS to McpTestTokens.HOST,
        McpSettings.ENV_HIERARCHY_ENABLED to "true",
        McpSettings.ENV_HIERARCHY_TEXT_ENABLED to "true",
        McpSettings.ENV_WRITE_ENABLED to "true",
        McpSettings.ENV_WRITE_RATE_PER_MINUTE to "1000",
    )

    private fun hierarchyDeps(db: TestDb): McpHierarchyDeps {
        val activities = DbActivityStore(db.database, clock)
        val orders = DbOrderStore(db.database, clock)
        val tasks = DbTaskStore(db.database, clock)
        val bindings = net.kigawa.kivra.core.hierarchy.InMemoryBindingStore()
        val modifications = net.kigawa.kivra.core.hierarchy.ModificationManager(
            net.kigawa.kivra.db.DbModificationStore(db.database, clock),
            net.kigawa.kivra.db.DbModificationRevisionStore(db.database, clock),
        )
        val runManager = net.kigawa.kivra.core.hierarchy.TaskRunManager(
            tasks,
            net.kigawa.kivra.db.DbTaskRunStore(db.database, clock),
            net.kigawa.kivra.db.DbArtifactStore(db.database),
        )
        return McpHierarchyDeps(
            ActivityManager(activities, bindings),
            OrderManager(activities, orders, bindings),
            TaskManager(orders, tasks, bindings),
            net.kigawa.kivra.core.hierarchy.MessageService(
                net.kigawa.kivra.db.DbMessageStore(db.database, clock),
                net.kigawa.kivra.db.DbMessageDeliveryStore(db.database, clock),
            ),
            modifications,
            activities,
            orders,
            tasks,
            net.kigawa.kivra.core.hierarchy.DependencyService(
                orders,
                tasks,
                net.kigawa.kivra.db.DbOrderDependencyStore(db.database, clock),
                net.kigawa.kivra.db.DbTaskDependencyStore(db.database, clock),
            ),
            net.kigawa.kivra.core.hierarchy.ModificationApplier(activities, orders, modifications, tasks),
            runManager,
            net.kigawa.kivra.core.hierarchy.PermissionManager(bindings),
            net.kigawa.kivra.core.hierarchy.RevocationService(
                net.kigawa.kivra.core.hierarchy.PermissionManager(bindings),
                activities, orders, tasks,
            ),
            net.kigawa.kivra.core.hierarchy.GrantService(activities, orders, tasks, bindings),
            textEnabled = true,
        )
    }

    private fun deps(db: TestDb, guard: PermissionGuard? = null): McpRouteDeps {
        val e = env()
        return buildMcpRouteDeps(
            McpSettings.fromEnv(e), e, db.runs, repo,
            jwkProvider = OidcTestTokens.jwks(), guard = guard,
            projects = ProjectRepository(db.database, clock),
            hierarchy = hierarchyDeps(db),
        )!!
    }

    private fun ApplicationTestBuilder.setUp(deps: McpRouteDeps) {
        application {
            install(ContentNegotiation) { json() }
            routing { configureMcpRoutes(deps) }
        }
    }

    private suspend fun ApplicationTestBuilder.rpc(body: String, token: String): HttpResponse =
        client.post("/mcp") {
            header(HttpHeaders.Host, McpTestTokens.HOST)
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun call(name: String, args: String, id: Int = 1) =
        """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$name","arguments":$args}}"""

    private suspend fun ApplicationTestBuilder.callTool(name: String, args: String, token: String): JsonObject =
        rpc(call(name, args), token).json()

    private fun JsonObject.result(): JsonObject = this["result"]!!.jsonObject
    private fun JsonObject.isError(): Boolean = result()["isError"]!!.jsonPrimitive.content.toBoolean()
    private fun JsonObject.structured(): JsonObject = result()["structuredContent"]!!.jsonObject
    private fun JsonObject.errorCode(): String = structured()["reason_code"]!!.jsonPrimitive.content

    private fun execPerms(vararg actions: String): String =
        actions.joinToString(",", "[", "]") { """{"resource":"repo","actions":["$it"],"constraints":[]}""" }

    @Test
    fun `order grants exec to its own task`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, guard = legacyPermissionGuard(aliceOwner)))
            val activity = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val order = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O","activity_id":"$activity","domain_binds":${execPerms("read")}}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val task = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T","order_id":"$order"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val granted = callTool(
                "kivra_hierarchy_binding_grant",
                """{"granter":{"kind":"ORDER","id":"$order"},"target":{"kind":"TASK","id":"$task"},"assignment":"ORDER_TO_OWN_TASK_EXEC","exec_perms":${execPerms("read")},"expected_revision":0}""",
                writeToken,
            )
            assertFalse(granted.isError(), granted.toString())
            assertTrue(granted.structured()["id"]!!.jsonPrimitive.content.isNotBlank())

            val bindings = callTool("kivra_hierarchy_task_binding_list", """{"id":"$task"}""", readToken)
            assertFalse(bindings.isError())
            assertTrue(
                bindings.structured()["bindings"]!!.jsonArray.any {
                    it.jsonObject["assignment"]!!.jsonPrimitive.content == "ORDER_TO_OWN_TASK_EXEC"
                },
            )

            val over = callTool(
                "kivra_hierarchy_binding_grant",
                """{"granter":{"kind":"ORDER","id":"$order"},"target":{"kind":"TASK","id":"$task"},"assignment":"ORDER_TO_OWN_TASK_EXEC","exec_perms":${execPerms("admin")},"expected_revision":1}""",
                writeToken,
            )
            assertTrue(over.isError(), "beyond the held range")

            val stale = callTool(
                "kivra_hierarchy_binding_grant",
                """{"granter":{"kind":"ORDER","id":"$order"},"target":{"kind":"TASK","id":"$task"},"assignment":"ORDER_TO_OWN_TASK_EXEC","exec_perms":${execPerms("read")},"expected_revision":0}""",
                writeToken,
            )
            assertTrue(stale.isError(), "a stale revision is refused")
        }
    }
}
