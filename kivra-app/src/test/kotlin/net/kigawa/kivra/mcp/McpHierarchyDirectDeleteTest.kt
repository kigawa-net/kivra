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
 * 親→子の直接削除 tools。leaf のみ、参照が残れば拒否する。
 */
class McpHierarchyDirectDeleteTest {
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
    fun `parent deletes leaf activity order and task`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, guard = legacyPermissionGuard(aliceOwner)))
            val root = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val child = callTool(
                "kivra_hierarchy_activity_create", """{"name":"C","type":"AI","parent_id":"$root"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val deleted = callTool("kivra_hierarchy_activity_delete", """{"id":"$child"}""", writeToken)
            assertFalse(deleted.isError(), deleted.toString())

            val gone = callTool("kivra_hierarchy_activity_get", """{"id":"$child"}""", readToken)
            assertTrue(gone.isError())
            assertEquals("NOT_FOUND", gone.errorCode())

            val rootDelete = callTool("kivra_hierarchy_activity_delete", """{"id":"$root"}""", writeToken)
            assertTrue(rootDelete.isError(), "root has no delete path")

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
            assertFalse(
                callTool("kivra_hierarchy_order_delete", """{"id":"$subOrder"}""", writeToken).isError(),
            )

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
            val run = callTool("kivra_hierarchy_run_start", """{"task_id":"$subTask"}""", writeToken)
            assertFalse(run.isError(), run.toString())
            val taskWithRun = callTool("kivra_hierarchy_task_delete", """{"id":"$subTask"}""", writeToken)
            assertTrue(taskWithRun.isError(), "a task with runs stays")

            val topTaskDelete = callTool("kivra_hierarchy_task_delete", """{"id":"$task"}""", writeToken)
            assertTrue(topTaskDelete.isError(), "top-level tasks use no delete path")

            val missing = callTool("kivra_hierarchy_task_delete", """{"id":"no-such"}""", writeToken)
            assertTrue(missing.isError())
            assertEquals("NOT_FOUND", missing.errorCode())
        }
    }
}
