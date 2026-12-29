package net.kigawa.kivra.mcp

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.serialization.kotlinx.json.json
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
import net.kigawa.kivra.auth.OidcTestTokens
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.TaskRequestRepository
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.hierarchy.InMemoryOperationAuditStore
import net.kigawa.kivra.hierarchy.InMemoryOperationModeGrantStore
import net.kigawa.kivra.hierarchy.InMemoryUserActivityMemberStore
import net.kigawa.kivra.routes.OperationContextService

/**
 * The request tools of ADR 0025 on `/mcp`, through the production wiring ([buildMcpRouteDeps]) on H2 with the real repositories and the
 * real JWT verifier. No network, no model.
 */
class McpRequestToolsTest {
    private val repo = RepoRef("kigawa-net", "kivra")
    private val requestScope = "${McpTestTokens.READ_SCOPE} $SCOPE_SELFDEV_REQUEST"

    private fun env(writeRate: Int = 1000): Map<String, String> = mapOf(
        "KIVRA_AUTH_MODE" to "oidc-jwt",
        "KIVRA_OIDC_ISSUER" to OidcTestTokens.ISSUER,
        "KIVRA_OIDC_AUDIENCE" to OidcTestTokens.AUDIENCE,
        "KIVRA_OIDC_REQUIRED_ROLE" to OidcTestTokens.REQUIRED_ROLE,
        McpSettings.ENV_ENABLED to "true",
        McpSettings.ENV_AUDIENCE to McpTestTokens.MCP_AUDIENCE,
        McpSettings.ENV_ALLOWED_HOSTS to McpTestTokens.HOST,
        McpSettings.ENV_ALLOWED_ORIGINS to McpTestTokens.ORIGIN,
        McpSettings.ENV_WRITE_ENABLED to "true",
        McpSettings.ENV_WRITE_RATE_PER_MINUTE to writeRate.toString(),
    )

    private fun deps(
        db: TestDb,
        writeEnabled: Boolean = true,
        requests: TaskRequestRepository = TaskRequestRepository(db.database),
    ): McpRouteDeps {
        val e = env().toMutableMap().apply { this[McpSettings.ENV_WRITE_ENABLED] = writeEnabled.toString() }.toMap()
        val settings = McpSettings.fromEnv(e)
        val projects = ProjectRepository(db.database, Clock.systemUTC())
        return buildMcpRouteDeps(
            settings, e, db.runs, repo,
            jwkProvider = OidcTestTokens.jwks(), selfDevEnabled = true, maxActiveSelfDev = 1,
            projects = projects, requests = requests,
        )!!
    }

    /** The project of the submissions in the current test; set by [newProject] for the database it is given. */
    private fun newProject(db: TestDb): String = ProjectRepository(db.database, Clock.systemUTC()).create("MCP project", null).projectId

    private fun ApplicationTestBuilder.setUp(deps: McpRouteDeps) {
        application {
            install(ContentNegotiation) { json() }
            routing { configureMcpRoutes(deps) }
        }
    }

    private suspend fun ApplicationTestBuilder.rpc(body: String, token: String = McpTestTokens.token(scope = requestScope)): HttpResponse =
        client.post("/mcp") {
            header(HttpHeaders.Host, McpTestTokens.HOST)
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun call(name: String, args: String, id: Int = 1) =
        """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$name","arguments":$args}}"""

    private fun submitArgs(projectId: String, title: String, key: String): String =
        """{"title":"${jsonEscape(title)}","project_id":"$projectId","idempotency_key":"${jsonEscape(key)}"}"""

    private fun listArgs(projectId: String): String = """{"project_id":"$projectId"}"""

    private fun jsonEscape(s: String): String =
        Json.encodeToString(kotlinx.serialization.serializer<String>(), s).let { it.substring(1, it.length - 1) }

    private suspend fun ApplicationTestBuilder.submitCall(
        args: String,
        token: String = McpTestTokens.token(scope = requestScope),
    ): HttpResponse = rpc(call("kivra_task_request_submit", args), token)

    private suspend fun ApplicationTestBuilder.listCall(
        projectId: String,
        token: String = McpTestTokens.token(scope = requestScope),
    ): HttpResponse = rpc(call("kivra_task_request_list", listArgs(projectId)), token)

    private fun JsonObject.result(): JsonObject = this["result"]!!.jsonObject
    private fun JsonObject.structured(): JsonObject = result()["structuredContent"]!!.jsonObject
    private fun JsonObject.code(): String = structured()["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
    private fun JsonObject.rpcCode(): Int = this["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt()

    private fun <T> withTestDb(block: (TestDb) -> T): T = TestDb().use(block)

    // ---- registration ------------------------------------------------------------------------------

    @Test
    fun `a caller with too many pending requests is refused without creating anything`() = withTestDb { db ->
        val projectId = newProject(db)
        val limited = TaskRequestRepository(db.database, maxPendingPerRequester = 1)
        testApplication {
            setUp(deps(db, requests = limited))
            assertEquals("PENDING", submitCall(submitArgs(projectId, "First", "k1")).json().structured()["state"]!!.jsonPrimitive.content)
            val refused = submitCall(submitArgs(projectId, "Second", "k2")).json()
            assertEquals(true, refused.result()["isError"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("TOO_MANY_PENDING", refused.code())
            assertEquals(1, limited.list(projectId, McpTestTokens.aliceOwner, decidable = false, limit = 10).size)
        }
    }

    @Test
    fun `both tools are listed, and the write switch hides only the submit`() = withTestDb { db ->
        testApplication {
            setUp(deps(db, writeEnabled = true))
            val listed = rpc("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").json().names()
            assertTrue("kivra_task_request_submit" in listed)
            assertTrue("kivra_task_request_list" in listed)
        }
        testApplication {
            setUp(deps(db, writeEnabled = false))
            val listed = rpc("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").json().names()
            assertFalse("kivra_task_request_submit" in listed)
            // The list is a read: it answers while the write switch is off.
            assertTrue("kivra_task_request_list" in listed)
        }
    }

    @Test
    fun `without the request scope, both tools are refused with insufficient_scope`() = withTestDb { db ->
        val projectId = newProject(db)
        testApplication {
            setUp(deps(db))
            val readOnly = submitCall(submitArgs(projectId, "README を直す", "scope-1"), token = McpTestTokens.token())
            assertEquals(HttpStatusCode.Forbidden, readOnly.status)
            assertEquals(-32003, readOnly.json().rpcCode())
            val listOnly = listCall(projectId, token = McpTestTokens.token())
            assertEquals(HttpStatusCode.Forbidden, listOnly.status)
            assertEquals(-32003, listOnly.json().rpcCode())
        }
        val requests = TaskRequestRepository(db.database)
        assertTrue(requests.list(projectId, McpTestTokens.aliceOwner, decidable = false, limit = 10).isEmpty())
    }

    // ---- submit ------------------------------------------------------------------------------------

    @Test
    fun `a submit creates a pending request, the same key replays it, another title conflicts`() = withTestDb { db ->
        val projectId = newProject(db)
        testApplication {
            setUp(deps(db))
            val created = submitCall(submitArgs(projectId, "README を直す", "k1"))
            assertEquals(HttpStatusCode.OK, created.status)
            assertEquals("PENDING", created.json().structured()["state"]!!.jsonPrimitive.content)
            assertEquals(false, created.json().structured()["replayed"]!!.jsonPrimitive.content.toBoolean())
            val requestId = created.json().structured()["request_id"]!!.jsonPrimitive.content
            assertEquals(26, requestId.length)

            // The same key with the same title is the same request (200, no second row).
            val replayed = submitCall(submitArgs(projectId, "README を直す", "k1")).json()
            assertEquals(requestId, replayed.structured()["request_id"]!!.jsonPrimitive.content)
            assertEquals(true, replayed.structured()["replayed"]!!.jsonPrimitive.content.toBoolean())

            // The same key with another title is refused, and creates nothing.
            val conflict = submitCall(submitArgs(projectId, "README を書き直す", "k1")).json()
            assertEquals(true, conflict.result()["isError"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("IDEMPOTENCY_CONFLICT", conflict.code())
        }
        val requests = TaskRequestRepository(db.database)
        assertEquals(1, requests.list(projectId, McpTestTokens.aliceOwner, decidable = false, limit = 10).size)
    }

    @Test
    fun `an unknown project is refused without creating anything, and a bad title is an invalid param`() = withTestDb { db ->
        val missing = "01J0000000000000000000MISS"
        testApplication {
            setUp(deps(db))
            val refused = submitCall(submitArgs(missing, "README を直す", "k1")).json()
            assertEquals("PROJECT_NOT_FOUND", refused.code())
            // A bad argument is a JSON-RPC -32602 in the body: the HTTP status stays 200 (the route's rule).
            val badTitle = submitCall(submitArgs(newProject(db), "", "k2")).json()
            assertEquals(-32602, badTitle.rpcCode())
        }
    }

    // ---- list --------------------------------------------------------------------------------------

    @Test
    fun `the list returns only the caller's own requests of one project`() = withTestDb { db ->
        val projectId = newProject(db)
        val bob = McpTestTokens.token(subject = "sub-bob", scope = requestScope)
        testApplication {
            setUp(deps(db))
            val mine = submitCall(submitArgs(projectId, "README を直す", "k1")).json()
            assertEquals("PENDING", mine.structured()["state"]!!.jsonPrimitive.content)
            submitCall(submitArgs(projectId, "設定を直す", "k2"), token = bob)

            val listed = listCall(projectId).json()
            val rows = listed.structured()["requests"]!!.jsonArray
            assertEquals(1, rows.size)
            val row = rows.first().jsonObject
            assertEquals("PENDING", row["state"]!!.jsonPrimitive.content)
            assertEquals("README を直す", row["title"]!!.jsonPrimitive.content)
            assertEquals(true, listed.structured()["untrusted"]!!.jsonPrimitive.content.toBoolean())

            // Another project's list is empty for the same caller, and an unknown project is refused.
            val other = newProject(db)
            assertEquals(0, listCall(other).json().structured()["requests"]!!.jsonArray.size)
            assertEquals("PROJECT_NOT_FOUND", listCall("01J0000000000000000000MISS").json().code())
        }
    }

    private fun JsonObject.names(): List<String> =
        this["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
    @Test
    fun `request tools follow the operation context project scope when the headers are present`() = withTestDb { db ->
        val clock = Clock.systemUTC()
        val projectRepository = ProjectRepository(db.database, clock)
        val projectIn = projectRepository.create("in-scope", null).projectId
        val projectOut = projectRepository.create("out-of-scope", null).projectId
        val activities = DbActivityStore(db.database, clock)
        activities.put(
            Activity(
                id = ActivityId("act-user"), parentId = null, type = ActivityType.USER, name = "U", description = "",
                operation = OperationDefinition(kind = "noop"), domainBindPerms = emptySet(), scopedBindPerms = emptySet(),
                revision = 0, status = ActivityStatus.ACTIVE, projectId = projectIn,
            ),
        )
        val members = InMemoryUserActivityMemberStore()
        val operations = OperationContextService(
            activities, DbOrderStore(db.database, clock), DbTaskStore(db.database, clock),
            members, InMemoryOperationModeGrantStore(), InMemoryOperationAuditStore(),
        )
        operations.addUserMember(ActivityId("act-user"), McpTestTokens.aliceOwner)
        val e = env()
        val settings = McpSettings.fromEnv(e)
        testApplication {
            setUp(
                buildMcpRouteDeps(
                    settings, e, db.runs, repo,
                    jwkProvider = OidcTestTokens.jwks(), selfDevEnabled = true, maxActiveSelfDev = 1,
                    projects = projectRepository, requests = TaskRequestRepository(db.database),
                    operations = operations,
                )!!,
            )
            val token = McpTestTokens.token(scope = requestScope)
            val normal = mapOf("X-Kivra-Operation-Mode" to "normal", "X-Acting-Activity" to "act-user")
            // ヘッダ無しは従来どおり範囲外の Project にも提出できる。
            assertEquals("PENDING", submitCall(submitArgs(projectOut, "legacy", "k-legacy")).json().structured()["state"]!!.jsonPrimitive.content)
            // 通常モードは選択中 User Activity の Project の外を拒否する。
            val denied = client.post("/mcp") {
                header(HttpHeaders.Host, McpTestTokens.HOST)
                header(HttpHeaders.Authorization, "Bearer $token")
                normal.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody(call("kivra_task_request_submit", submitArgs(projectOut, "denied", "k-denied")))
            }.json()
            assertEquals("FORBIDDEN_SCOPE", denied.code())
            val listedDenied = client.post("/mcp") {
                header(HttpHeaders.Host, McpTestTokens.HOST)
                header(HttpHeaders.Authorization, "Bearer $token")
                normal.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody(call("kivra_task_request_list", listArgs(projectOut)))
            }.json()
            assertEquals("FORBIDDEN_SCOPE", listedDenied.code())
            val allowed = client.post("/mcp") {
                header(HttpHeaders.Host, McpTestTokens.HOST)
                header(HttpHeaders.Authorization, "Bearer $token")
                normal.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody(call("kivra_task_request_submit", submitArgs(projectIn, "allowed", "k-allowed")))
            }.json()
            assertEquals("PENDING", allowed.structured()["state"]!!.jsonPrimitive.content)
        }
    }

}
