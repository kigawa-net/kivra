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
 * 親→子の直接更新 tools。自己改変は改変フローのまま。
 */
class McpHierarchyDirectUpdateTest {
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

    @Test
    fun `parent updates child activity order and task`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, guard = legacyPermissionGuard(aliceOwner)))
            val root = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val child = callTool(
                "kivra_hierarchy_activity_create", """{"name":"C","type":"AI","parent_id":"$root"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val updated = callTool(
                "kivra_hierarchy_activity_update",
                """{"id":"$child","name":"C2","expected_revision":0}""",
                writeToken,
            )
            assertFalse(updated.isError(), updated.toString())

            val got = callTool("kivra_hierarchy_activity_get", """{"id":"$child"}""", readToken)
            assertEquals("C2", got.structured()["activity"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            assertEquals(1, got.structured()["activity"]!!.jsonObject["revision"]!!.jsonPrimitive.content.toInt())

            val rootDirect = callTool(
                "kivra_hierarchy_activity_update",
                """{"id":"$root","name":"Nope","expected_revision":0}""",
                writeToken,
            )
            assertTrue(rootDirect.isError(), "root has no parent, use the modification flow")

            val order = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O","activity_id":"$root"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val subOrder = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O2","activity_id":"$root","parent_order_id":"$order"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val orderUpdated = callTool(
                "kivra_hierarchy_order_update",
                """{"id":"$subOrder","title":"O3","expected_revision":0}""",
                writeToken,
            )
            assertFalse(orderUpdated.isError(), orderUpdated.toString())

            val topOrderDirect = callTool(
                "kivra_hierarchy_order_update",
                """{"id":"$order","title":"Nope","expected_revision":0}""",
                writeToken,
            )
            assertTrue(topOrderDirect.isError(), "top-level orders use the modification flow")

            val task = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T","order_id":"$order"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val subTask = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T2","order_id":"$order","parent_task_id":"$task"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val taskUpdated = callTool(
                "kivra_hierarchy_task_update",
                """{"id":"$subTask","title":"T3","expected_revision":0}""",
                writeToken,
            )
            assertFalse(taskUpdated.isError(), taskUpdated.toString())

            val stale = callTool(
                "kivra_hierarchy_task_update",
                """{"id":"$subTask","title":"Stale","expected_revision":0}""",
                writeToken,
            )
            assertTrue(stale.isError(), "stale revision is refused")

            val missing = callTool(
                "kivra_hierarchy_task_update",
                """{"id":"$subTask","expected_revision":1}""",
                writeToken,
            )
            assertEquals(-32602, missing["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
        }
    }
}
