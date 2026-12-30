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
import net.kigawa.kivra.hierarchy.InMemoryOperationAuditStore
import net.kigawa.kivra.hierarchy.InMemoryOperationModeGrantStore
import net.kigawa.kivra.hierarchy.InMemoryUserActivityMemberStore
import net.kigawa.kivra.routes.OperationContextService
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.TaskId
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
 * The hierarchy tools on `/mcp`, through the production wiring on H2 with the real repositories and the real
 * JWT verifier. The human operator is `sub-bob`; the AI principal is the owner key of `sub-alice`.
 */
class McpHierarchyToolsTest {
    private val clock: Clock = Clock.systemUTC()
    private val repo = RepoRef("kigawa-net", "kivra")
    private val aliceOwner = oidcOwnerKey(OidcTestTokens.ISSUER, "sub-alice")!!

    private val readToken get() = McpTestTokens.token(subject = "sub-bob", scope = "${McpTestTokens.READ_SCOPE} $SCOPE_HIERARCHY_READ")
    private val aiToken get() = McpTestTokens.token(subject = "sub-alice", scope = "${McpTestTokens.READ_SCOPE} $SCOPE_HIERARCHY_READ")
    private val writeToken
        get() = McpTestTokens.token(
            subject = "sub-bob",
            scope = "${McpTestTokens.READ_SCOPE} $SCOPE_HIERARCHY_READ $SCOPE_HIERARCHY_WRITE",
        )

    private fun env(hierarchy: Boolean, text: Boolean, writeEnabled: Boolean = false): Map<String, String> = mapOf(
        "KIVRA_AUTH_MODE" to "oidc-jwt",
        "KIVRA_OIDC_ISSUER" to OidcTestTokens.ISSUER,
        "KIVRA_OIDC_AUDIENCE" to OidcTestTokens.AUDIENCE,
        "KIVRA_OIDC_REQUIRED_ROLE" to OidcTestTokens.REQUIRED_ROLE,
        McpSettings.ENV_ENABLED to "true",
        McpSettings.ENV_AUDIENCE to McpTestTokens.MCP_AUDIENCE,
        McpSettings.ENV_ALLOWED_HOSTS to McpTestTokens.HOST,
        McpSettings.ENV_HIERARCHY_ENABLED to hierarchy.toString(),
        McpSettings.ENV_HIERARCHY_TEXT_ENABLED to text.toString(),
        McpSettings.ENV_WRITE_ENABLED to writeEnabled.toString(),
        McpSettings.ENV_WRITE_RATE_PER_MINUTE to "1000",
    )

    private fun hierarchyDeps(db: TestDb, textEnabled: Boolean, operations: OperationContextService? = null): McpHierarchyDeps {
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
        val dependencies = net.kigawa.kivra.core.hierarchy.DependencyService(
            orders,
            tasks,
            net.kigawa.kivra.db.DbOrderDependencyStore(db.database, clock),
            net.kigawa.kivra.db.DbTaskDependencyStore(db.database, clock),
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
            dependencies,
            net.kigawa.kivra.core.hierarchy.ModificationApplier(
                activities, orders, modifications, tasks,
                bindings = bindings,
                runManager = runManager,
                dependencies = dependencies,
            ),
            runManager,
            net.kigawa.kivra.core.hierarchy.PermissionManager(bindings),
            net.kigawa.kivra.core.hierarchy.RevocationService(
                net.kigawa.kivra.core.hierarchy.PermissionManager(bindings),
                activities, orders, tasks,
            ),
            net.kigawa.kivra.core.hierarchy.GrantService(activities, orders, tasks, bindings),
            textEnabled = textEnabled,
            operations = operations,
        )
    }

    private fun deps(
        db: TestDb,
        hierarchy: Boolean = true,
        text: Boolean = false,
        guard: PermissionGuard? = null,
        operations: OperationContextService? = null,
        writeEnabled: Boolean = false,
    ): McpRouteDeps {
        val e = env(hierarchy, text, writeEnabled)
        return buildMcpRouteDeps(
            McpSettings.fromEnv(e), e, db.runs, repo,
            jwkProvider = OidcTestTokens.jwks(), guard = guard,
            projects = ProjectRepository(db.database, clock),
            hierarchy = hierarchyDeps(db, text, operations).takeIf { hierarchy },
            operations = operations,
        )!!
    }

    private fun ApplicationTestBuilder.setUp(deps: McpRouteDeps) {
        application {
            install(ContentNegotiation) { json() }
            routing { configureMcpRoutes(deps) }
        }
    }

    private suspend fun ApplicationTestBuilder.rpc(body: String, token: String, extraHeaders: Map<String, String> = emptyMap()): HttpResponse =
        client.post("/mcp") {
            header(HttpHeaders.Host, McpTestTokens.HOST)
            header(HttpHeaders.Authorization, "Bearer $token")
            extraHeaders.forEach { (name, value) -> header(name, value) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun call(name: String, args: String, id: Int = 1) =
        """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$name","arguments":$args}}"""

    private suspend fun ApplicationTestBuilder.callTool(name: String, args: String, token: String): JsonObject =
        rpc(call(name, args), token).json()

    /** 通常モード (docs/design/23): 選択中 User Activity として操作するヘッダ。 */
    private fun normalMode(actingActivityId: String) = mapOf("X-Kivra-Operation-Mode" to "normal", "X-Acting-Activity" to actingActivityId)

    private fun JsonObject.errorMessage(): String = this["error"]!!.jsonObject["message"]!!.jsonPrimitive.content

    private suspend fun ApplicationTestBuilder.listed(token: String): List<String> =
        rpc("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", token).json()["result"]!!.jsonObject["tools"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }

    private fun JsonObject.result(): JsonObject = this["result"]!!.jsonObject
    private fun JsonObject.isError(): Boolean = result()["isError"]!!.jsonPrimitive.content.toBoolean()
    private fun JsonObject.structured(): JsonObject = result()["structuredContent"]!!.jsonObject
    private fun JsonObject.errorCode(): String = structured()["reason_code"]!!.jsonPrimitive.content

    private suspend fun ApplicationTestBuilder.normalCall(name: String, args: String, token: String, acting: String): JsonObject =
        rpc(call(name, args), token, normalMode(acting)).json()

    @Test
    fun `message send and list follow the topology`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            // Root は全体で 1 つ (§2)。A2 は A1 の子として作る。
            val a1 = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"A1","type":"AI"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val a2 = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"A2","type":"AI","parent_id":"$a1"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val sent = callTool(
                "kivra_hierarchy_message_send",
                """{"sender":{"kind":"ACTIVITY","id":"$a1"},"recipient":{"kind":"ACTIVITY","id":"$a2"},"type":"REPORT","content":"hello"}""",
                writeToken,
            )
            assertFalse(sent.isError(), sent.toString())
            assertTrue(sent.structured()["id"]!!.jsonPrimitive.content.isNotBlank())

            val listed = callTool(
                "kivra_hierarchy_message_list",
                """{"recipient":{"kind":"ACTIVITY","id":"$a2"}}""",
                readToken,
            )
            assertFalse(listed.isError(), listed.toString())
            val messages = listed.structured()["messages"]!!.jsonArray
            assertEquals(1, messages.size)
            assertEquals("hello", messages[0].jsonObject["content"]!!.jsonPrimitive.content)

            val forbidden = callTool(
                "kivra_hierarchy_message_send",
                """{"sender":{"kind":"TASK","id":"t1"},"recipient":{"kind":"ACTIVITY","id":"$a1"},"type":"REPORT","content":"hi"}""",
                writeToken,
            )
            assertTrue(forbidden.isError())

            // 存在しない送信者・受信者は方向に関係なく拒否する (fail-closed)。
            val ghostSender = callTool(
                "kivra_hierarchy_message_send",
                """{"sender":{"kind":"ACTIVITY","id":"ghost"},"recipient":{"kind":"ACTIVITY","id":"$a1"},"type":"REPORT","content":"hi"}""",
                writeToken,
            )
            assertTrue(ghostSender.isError())
            assertEquals("NOT_FOUND", ghostSender.errorCode())
            val ghostRecipient = callTool(
                "kivra_hierarchy_message_send",
                """{"sender":{"kind":"ACTIVITY","id":"$a1"},"recipient":{"kind":"ACTIVITY","id":"ghost"},"type":"REPORT","content":"hi"}""",
                writeToken,
            )
            assertTrue(ghostRecipient.isError())
            assertEquals("NOT_FOUND", ghostRecipient.errorCode())
        }
    }

    @Test
    fun `message send and decide follow the operation context of the request`() = TestDb().use { db ->
        testApplication {
            // 操作コンテキスト (docs/design/23)。sub-bob は USER Activity "u" に対応付けられた運用者。
            val activities = DbActivityStore(db.database, clock)
            val members = InMemoryUserActivityMemberStore()
            val operations = OperationContextService(
                activities, DbOrderStore(db.database, clock), DbTaskStore(db.database, clock),
                members, InMemoryOperationModeGrantStore(), InMemoryOperationAuditStore(),
            )
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true, operations = operations))
            // Root は全体で 1 つ (§2)。U は Root の子、C は U の子、R は Root の子 (U の配下外)。
            val rootId = callTool("kivra_hierarchy_activity_create", """{"name":"Root","type":"AI"}""", writeToken)
                .structured()["id"]!!.jsonPrimitive.content
            val user = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"U","type":"USER","parent_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val child = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"C","type":"AI","parent_id":"$user"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val outsider = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"R","type":"AI","parent_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            // USER Activity の作成者は自動対応付けされる (REST / MCP 共通)。members.add は呼ばない。

            // ヘッダの無い呼び出しは主体を名れない (fail closed)。従来の読み取りは変わらない。
            val noContext = rpc(
                call(
                    "kivra_hierarchy_message_send",
                    """{"sender":{"kind":"ACTIVITY","id":"$child"},"recipient":{"kind":"ACTIVITY","id":"$user"},"type":"REPORT","content":"hi"}""",
                ),
                writeToken,
            ).json()
            assertTrue(noContext.result()["isError"]!!.jsonPrimitive.content.toBoolean(), noContext.toString())
            assertEquals("OPERATION_CONTEXT_REQUIRED", noContext.structured()["reason_code"]!!.jsonPrimitive.content)

            // 通常モード: 選択中 User Activity の配下だけを送受信者にできる。
            val inScope = rpc(
                call(
                    "kivra_hierarchy_message_send",
                    """{"sender":{"kind":"ACTIVITY","id":"$child"},"recipient":{"kind":"ACTIVITY","id":"$user"},"type":"REPORT","content":"hi"}""",
                ),
                writeToken,
                normalMode(user),
            ).json()
            assertFalse(inScope.isError(), inScope.toString())
            val outOfScope = rpc(
                call(
                    "kivra_hierarchy_message_send",
                    """{"sender":{"kind":"ACTIVITY","id":"$outsider"},"recipient":{"kind":"ACTIVITY","id":"$user"},"type":"REPORT","content":"hi"}""",
                ),
                writeToken,
                normalMode(user),
            ).json()
            assertTrue(outOfScope.isError(), "a sender outside the selected User Activity is refused")
            assertEquals("FORBIDDEN_SCOPE", outOfScope.structured()["reason_code"]!!.jsonPrimitive.content)

            // 決定も同じく、承認者 (ここでは選択中 User Activity 自身) が配下に限る。範囲外の承認者は拒否。
            val requested = rpc(
                call(
                    "kivra_hierarchy_modification_request",
                    """{"target":{"kind":"ACTIVITY","id":"$child"},"expected_revision":0,"target_path":"description","new_value":"updated","reason":"clarify"}""",
                ),
                writeToken,
                normalMode(user),
            ).json()
            assertFalse(requested.isError(), requested.toString())
            assertEquals(user, requested.structured()["approver"]!!.jsonObject["id"]!!.jsonPrimitive.content)
            val requestId = requested.structured()["id"]!!.jsonPrimitive.content
            val wrongApprover = rpc(
                call(
                    "kivra_hierarchy_modification_decide",
                    """{"id":"$requestId","approver":{"kind":"ACTIVITY","id":"$outsider"},"approved":true}""",
                ),
                writeToken,
                normalMode(user),
            ).json()
            assertTrue(wrongApprover.isError(), "an approver outside the selected User Activity is refused")
            assertEquals("FORBIDDEN_SCOPE", wrongApprover.structured()["reason_code"]!!.jsonPrimitive.content)
            val decided = rpc(
                call(
                    "kivra_hierarchy_modification_decide",
                    """{"id":"$requestId","approver":{"kind":"ACTIVITY","id":"$user"},"approved":true}""",
                ),
                writeToken,
                normalMode(user),
            ).json()
            assertFalse(decided.isError(), decided.toString())

            // 対応付けの無い Activity を名乗る要求は入口で拒否される (REST と同じ 403 acting_forbidden)。
            val impostor = client.post("/mcp") {
                header(HttpHeaders.Host, McpTestTokens.HOST)
                header(HttpHeaders.Authorization, "Bearer $writeToken")
                header("X-Kivra-Operation-Mode", "normal")
                header("X-Acting-Activity", outsider)
                contentType(ContentType.Application.Json)
                setBody(call("kivra_hierarchy_activity_get", """{"id":"$user"}"""))
            }
            assertEquals(HttpStatusCode.Forbidden, impostor.status)
            assertEquals("acting_forbidden", impostor.json().errorMessage())
        }
    }

    @Test
    fun `hierarchy tools follow the operation context when the headers are present`() = TestDb().use { db ->
        testApplication {
            val activities = DbActivityStore(db.database, clock)
            val members = InMemoryUserActivityMemberStore()
            val operations = OperationContextService(
                activities, DbOrderStore(db.database, clock), DbTaskStore(db.database, clock),
                members, InMemoryOperationModeGrantStore(), InMemoryOperationAuditStore(),
            )
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true, operations = operations))
            // 作成はヘッダ無し (LEGACY) で行い、通常モードの検査だけを見る。
            val rootId = callTool("kivra_hierarchy_activity_create", """{"name":"Root","type":"AI"}""", writeToken)
                .structured()["id"]!!.jsonPrimitive.content
            val user = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"U","type":"USER","parent_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val child = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"C","type":"AI","parent_id":"$user"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val outsider = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"R","type":"AI","parent_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val orderOut = callTool(
                "kivra_hierarchy_order_create", """{"title":"O-out","activity_id":"$outsider"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val taskOut = callTool(
                "kivra_hierarchy_task_create", """{"title":"T-out","order_id":"$orderOut"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            // ヘッダの無い呼び出しは従来どおり (AI の API トークン経路を壊さない)。
            val legacyGet = callTool("kivra_hierarchy_activity_get", """{"id":"$outsider"}""", writeToken)
            assertFalse(legacyGet.isError(), legacyGet.toString())

            // 通常モードでも Activity の閲覧 (詳細・子・割当) は全 Activity に許す。操作範囲は部分木のまま。
            assertFalse(normalCall("kivra_hierarchy_activity_get", """{"id":"$outsider"}""", writeToken, user).isError())
            assertFalse(normalCall("kivra_hierarchy_activity_get", """{"id":"$child"}""", writeToken, user).isError())
            assertFalse(normalCall("kivra_hierarchy_activity_children", """{"id":"$outsider"}""", writeToken, user).isError())
            assertFalse(normalCall("kivra_hierarchy_activity_binding_list", """{"id":"$outsider"}""", writeToken, user).isError())
            // Activity 以外 (Order/Task) の読み取り・範囲外の作成・実行は従来どおり拒否。
            assertEquals("FORBIDDEN_SCOPE", normalCall("kivra_hierarchy_order_get", """{"id":"$orderOut"}""", writeToken, user).errorCode())
            assertEquals(
                "FORBIDDEN_SCOPE",
                normalCall("kivra_hierarchy_order_create", """{"title":"x","activity_id":"$outsider"}""", writeToken, user).errorCode(),
            )
            assertEquals(
                "FORBIDDEN_SCOPE",
                normalCall("kivra_hierarchy_task_create", """{"title":"x","order_id":"$orderOut"}""", writeToken, user).errorCode(),
            )
            assertEquals("FORBIDDEN_SCOPE", normalCall("kivra_hierarchy_run_start", """{"task_id":"$taskOut"}""", writeToken, user).errorCode())
            val createdOrder = normalCall("kivra_hierarchy_order_create", """{"title":"O-in","activity_id":"$child"}""", writeToken, user)
            assertFalse(createdOrder.isError(), createdOrder.toString())
            val orderIn = createdOrder.structured()["id"]!!.jsonPrimitive.content
            val createdTask = normalCall("kivra_hierarchy_task_create", """{"title":"T-in","order_id":"$orderIn"}""", writeToken, user)
            assertFalse(createdTask.isError(), createdTask.toString())
            val taskIn = createdTask.structured()["id"]!!.jsonPrimitive.content
            assertFalse(normalCall("kivra_hierarchy_run_start", """{"task_id":"$taskIn"}""", writeToken, user).isError())
            assertEquals(
                "FORBIDDEN_SCOPE",
                normalCall(
                    "kivra_hierarchy_modification_request",
                    """{"target":{"kind":"ACTIVITY","id":"$outsider"},"expected_revision":0,"target_path":"description","new_value":"x","reason":"r"}""",
                    writeToken, user,
                ).errorCode(),
            )
            assertEquals(
                "FORBIDDEN_SCOPE",
                normalCall(
                    "kivra_hierarchy_binding_grant",
                    """{"granter":{"kind":"ACTIVITY","id":"$child"},"target":{"kind":"ACTIVITY","id":"$outsider"},"assignment":"ACTIVITY_TO_CHILD_SCOPED","exec_perms":[],"expected_revision":0}""",
                    writeToken, user,
                ).errorCode(),
            )
        }
    }

    @Test
    fun `modification request and decide close the loop`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val rootId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"A","type":"AI"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val childId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"B","type":"AI","parent_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val requested = callTool(
                "kivra_hierarchy_modification_request",
                """{"target":{"kind":"ACTIVITY","id":"$childId"},"expected_revision":0,"target_path":"description","new_value":"updated","reason":"clarify"}""",
                writeToken,
            )
            assertFalse(requested.isError(), requested.toString())
            val requestId = requested.structured()["id"]!!.jsonPrimitive.content
            assertEquals(rootId, requested.structured()["approver"]!!.jsonObject["id"]!!.jsonPrimitive.content)

            val wrongApprover = callTool(
                "kivra_hierarchy_modification_decide",
                """{"id":"$requestId","approver":{"kind":"ACTIVITY","id":"$childId"},"approved":true}""",
                writeToken,
            )
            assertTrue(wrongApprover.isError(), "only the resolved approver may decide")

            val decided = callTool(
                "kivra_hierarchy_modification_decide",
                """{"id":"$requestId","approver":{"kind":"ACTIVITY","id":"$rootId"},"approved":true}""",
                writeToken,
            )
            assertFalse(decided.isError(), decided.toString())

            val missing = callTool(
                "kivra_hierarchy_modification_request",
                """{"target":{"kind":"ACTIVITY","id":"no-such-activity"},"expected_revision":0,"reason":"fix"}""",
                writeToken,
            )
            assertTrue(missing.isError(), "a missing target has no approver")
        }
    }

    @Test
    fun `task modification request resolves the parent task as approver`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val activityId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"A","type":"AI"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val orderId = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O","activity_id":"$activityId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val parentId = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"P","order_id":"$orderId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val childId = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"C","order_id":"$orderId","parent_task_id":"$parentId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val requested = callTool(
                "kivra_hierarchy_modification_request",
                """{"target":{"kind":"TASK","id":"$childId"},"expected_revision":0,"target_path":"title","new_value":"C2","reason":"clarify"}""",
                writeToken,
            )
            assertFalse(requested.isError(), requested.toString())
            val requestId = requested.structured()["id"]!!.jsonPrimitive.content
            assertEquals("TASK", requested.structured()["approver"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
            assertEquals(parentId, requested.structured()["approver"]!!.jsonObject["id"]!!.jsonPrimitive.content)

            val decided = callTool(
                "kivra_hierarchy_modification_decide",
                """{"id":"$requestId","approver":{"kind":"TASK","id":"$parentId"},"approved":true}""",
                writeToken,
            )
            assertFalse(decided.isError(), decided.toString())

            val applied = callTool("kivra_hierarchy_modification_apply", """{"id":"$requestId"}""", writeToken)
            assertFalse(applied.isError(), applied.toString())

            val got = callTool("kivra_hierarchy_task_get", """{"id":"$childId"}""", readToken)
            assertEquals("C2", got.structured()["task"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `delete modification removes a leaf task and refuses the order with tasks`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val activityId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"A","type":"AI"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val orderId = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O","activity_id":"$activityId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val taskId = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T","order_id":"$orderId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val requested = callTool(
                "kivra_hierarchy_modification_request",
                """{"target":{"kind":"TASK","id":"$taskId"},"expected_revision":0,"modification_kind":"DELETE","reason":"drop"}""",
                writeToken,
            )
            assertFalse(requested.isError(), requested.toString())
            val requestId = requested.structured()["id"]!!.jsonPrimitive.content
            assertEquals(orderId, requested.structured()["approver"]!!.jsonObject["id"]!!.jsonPrimitive.content)

            val decided = callTool(
                "kivra_hierarchy_modification_decide",
                """{"id":"$requestId","approver":{"kind":"ORDER","id":"$orderId"},"approved":true}""",
                writeToken,
            )
            assertFalse(decided.isError(), decided.toString())

            val applied = callTool("kivra_hierarchy_modification_apply", """{"id":"$requestId"}""", writeToken)
            assertFalse(applied.isError(), applied.toString())

            val gone = callTool("kivra_hierarchy_task_get", """{"id":"$taskId"}""", readToken)
            assertTrue(gone.isError(), "the task is gone")

            val orderDelete = callTool(
                "kivra_hierarchy_modification_request",
                """{"target":{"kind":"ORDER","id":"$orderId"},"expected_revision":0,"modification_kind":"DELETE","reason":"drop"}""",
                writeToken,
            )
            assertFalse(orderDelete.isError(), orderDelete.toString())
            val orderRequestId = orderDelete.structured()["id"]!!.jsonPrimitive.content
            val orderDecided = callTool(
                "kivra_hierarchy_modification_decide",
                """{"id":"$orderRequestId","approver":{"kind":"ACTIVITY","id":"$activityId"},"approved":true}""",
                writeToken,
            )
            assertFalse(orderDecided.isError(), orderDecided.toString())
            // The order is now a leaf (its only task was deleted), so this applies. The activity still has
            // the order: deleting it is refused instead.
            val orderApplied = callTool("kivra_hierarchy_modification_apply", """{"id":"$orderRequestId"}""", writeToken)
            assertFalse(orderApplied.isError(), orderApplied.toString())

            val activityDelete = callTool(
                "kivra_hierarchy_modification_request",
                """{"target":{"kind":"ACTIVITY","id":"$activityId"},"expected_revision":0,"modification_kind":"DELETE","reason":"drop"}""",
                writeToken,
            )
            assertTrue(activityDelete.isError(), "the root has no approver, so it cannot even be requested")
        }
    }

    @Test
    fun `hierarchy tools are listed only with the hierarchy switch`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true))
            val names = listed(readToken)
            assertEquals(names.size, names.toSet().size, "no tool is registered twice")
            assertTrue("kivra_hierarchy_activity_get" in names)
            assertTrue("kivra_hierarchy_order_get" in names)
            assertTrue("kivra_hierarchy_task_get" in names)
            assertTrue("kivra_hierarchy_message_list" in names)
            assertTrue("kivra_hierarchy_run_list" in names)
            assertTrue("kivra_hierarchy_artifact_list" in names)
            assertTrue("kivra_hierarchy_activity_children" in names)
            assertTrue("kivra_hierarchy_order_children" in names)
            assertTrue("kivra_hierarchy_task_children" in names)
            assertTrue("kivra_hierarchy_modification_get" in names)
            assertTrue("kivra_hierarchy_modification_list" in names)
            assertTrue("kivra_hierarchy_activity_binding_list" in names)
            assertTrue("kivra_hierarchy_order_binding_list" in names)
            assertTrue("kivra_hierarchy_task_binding_list" in names)
            assertFalse("kivra_hierarchy_activity_create" in names, "creates need the write switch")
            assertFalse("kivra_hierarchy_message_send" in names, "sends need the write switch")
            assertFalse("kivra_hierarchy_modification_request" in names, "requests need the write switch")
        }
        testApplication {
            setUp(deps(db, hierarchy = false))
            assertFalse("kivra_hierarchy_activity_get" in listed(readToken))
        }
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true))
            val names = listed(writeToken)
            assertEquals(names.size, names.toSet().size, "no tool is registered twice")
            assertTrue("kivra_hierarchy_activity_create" in names)
            assertTrue("kivra_hierarchy_message_send" in names)
            assertTrue("kivra_hierarchy_modification_request" in names)
            assertTrue("kivra_hierarchy_modification_decide" in names)
            assertTrue("kivra_hierarchy_modification_apply" in names)
            assertTrue("kivra_hierarchy_run_start" in names)
            assertTrue("kivra_hierarchy_run_finish" in names)
            assertTrue("kivra_hierarchy_artifact_attach" in names)
            assertTrue("kivra_hierarchy_order_dependency_remove" in names)
            assertTrue("kivra_hierarchy_task_dependency_remove" in names)
            assertTrue("kivra_hierarchy_binding_revoke" in names)
        }
    }

    @Test
    fun `create and get round trip, unknown ids are not found`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val created = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"Dev Mgmt","description":"manages dev","type":"USER"}""",
                writeToken,
            )
            assertFalse(created.isError(), created.toString())
            val id = created.structured()["id"]!!.jsonPrimitive.content

            val got = callTool("kivra_hierarchy_activity_get", """{"id":"$id"}""", readToken)
            assertFalse(got.isError(), got.toString())
            val activity = got.structured()["activity"]!!.jsonObject
            assertEquals("USER", activity["type"]!!.jsonPrimitive.content)
            assertEquals("Dev Mgmt", activity["name"]!!.jsonPrimitive.content)

            val missing = callTool("kivra_hierarchy_activity_get", """{"id":"no-such-id"}""", readToken)
            assertTrue(missing.isError())
            assertEquals("NOT_FOUND", missing.errorCode())
        }
    }

    @Test
    fun `texts are hidden without the text switch and from the ai principal`() {
        TestDb().use { db ->
            testApplication {
                setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = false))
                val created = callTool(
                    "kivra_hierarchy_activity_create",
                    """{"name":"Secret Name","type":"AI"}""",
                    writeToken,
                )
                val id = created.structured()["id"]!!.jsonPrimitive.content
                val got = callTool("kivra_hierarchy_activity_get", """{"id":"$id"}""", readToken)
                assertFalse("name" in got.structured()["activity"]!!.jsonObject)
            }
        }
        TestDb().use { db ->
            testApplication {
                setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
                val created = callTool(
                    "kivra_hierarchy_activity_create",
                    """{"name":"Shown Name","type":"AI"}""",
                    writeToken,
                )
                val id = created.structured()["id"]!!.jsonPrimitive.content
                val human = callTool("kivra_hierarchy_activity_get", """{"id":"$id"}""", readToken)
                assertEquals("Shown Name", human.structured()["activity"]!!.jsonObject["name"]!!.jsonPrimitive.content)
                val ai = callTool("kivra_hierarchy_activity_get", """{"id":"$id"}""", aiToken)
                assertFalse("name" in ai.structured()["activity"]!!.jsonObject, "the AI principal never gets operator text")
            }
        }
    }

    @Test
    fun `activity project stays in the parent project`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val project = "A".repeat(26)
            val rootId = callTool(
                "kivra_hierarchy_activity_create", """{"name":"R","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val childId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"C","type":"AI","parent_id":"$rootId","project_id":"$project"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val got = callTool("kivra_hierarchy_activity_get", """{"id":"$childId"}""", readToken)
            assertEquals(project, got.structured()["activity"]!!.jsonObject["project_id"]!!.jsonPrimitive.content)
            val cross = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"X","type":"AI","parent_id":"$childId","project_id":"${"B".repeat(26)}"}""",
                writeToken,
            )
            assertTrue(cross.isError(), "cross-project parenting is refused")
        }
    }

    @Test
    fun `dependencies revisions and acknowledge round trip`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val activityId = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val o1 = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O1","activity_id":"$activityId","domain_binds":[{"resource":"repo","actions":["read"]}]}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val o2 = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O2","activity_id":"$activityId","domain_binds":[{"resource":"repo","actions":["read"]}]}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val added = callTool(
                "kivra_hierarchy_order_dependency_add",
                """{"id":"$o1","depends_on_id":"$o2"}""",
                writeToken,
            )
            assertFalse(added.isError(), added.toString())
            val cycle = callTool(
                "kivra_hierarchy_order_dependency_add",
                """{"id":"$o2","depends_on_id":"$o1"}""",
                writeToken,
            )
            assertTrue(cycle.isError(), "cycles are refused")
            val listed = callTool("kivra_hierarchy_order_dependency_list", """{"id":"$o1"}""", readToken)
            assertFalse(listed.isError(), listed.toString())
            assertEquals(o2, listed.structured()["depends_on"]!!.jsonArray[0].jsonPrimitive.content)

            val activityId2 = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"B","type":"AI","parent_id":"$activityId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val sent = callTool(
                "kivra_hierarchy_message_send",
                """{"sender":{"kind":"ACTIVITY","id":"$activityId"},"recipient":{"kind":"ACTIVITY","id":"$activityId2"},"type":"REPORT","content":"hi"}""",
                writeToken,
            )
            assertFalse(sent.isError(), sent.toString())
            val messageId = sent.structured()["id"]!!.jsonPrimitive.content
            val acked = callTool("kivra_hierarchy_message_acknowledge", """{"id":"$messageId"}""", writeToken)
            assertFalse(acked.isError(), acked.toString())
            val reAcked = callTool("kivra_hierarchy_message_acknowledge", """{"id":"$messageId"}""", writeToken)
            assertFalse(reAcked.isError(), "re-acknowledge is idempotent")
            val unknownAck = callTool("kivra_hierarchy_message_acknowledge", """{"id":"no-such"}""", writeToken)
            assertTrue(unknownAck.isError())
        }
    }

    @Test
    fun `modification revisions are listed`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val rootId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"R","type":"AI"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val childId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"C","type":"AI","parent_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val requestId = callTool(
                "kivra_hierarchy_modification_request",
                """{"target":{"kind":"ACTIVITY","id":"$childId"},"expected_revision":0,"reason":"fix"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            callTool(
                "kivra_hierarchy_modification_decide",
                """{"id":"$requestId","approver":{"kind":"ACTIVITY","id":"$rootId"},"approved":true}""",
                writeToken,
            )
            val revisions = callTool("kivra_hierarchy_modification_revisions", """{"id":"$requestId"}""", readToken)
            assertFalse(revisions.isError(), revisions.toString())
            val rows = revisions.structured()["revisions"]!!.jsonArray
            assertEquals(1, rows.size)
            assertEquals("APPROVED", rows[0].jsonObject["to_status"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `modification apply updates the target through the tool`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val rootId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"R","type":"AI"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val childId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"C","type":"AI","parent_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val requestId = callTool(
                "kivra_hierarchy_modification_request",
                """{"target":{"kind":"ACTIVITY","id":"$childId"},"expected_revision":0,"target_path":"description","new_value":"updated","reason":"clarify"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val early = callTool("kivra_hierarchy_modification_apply", """{"id":"$requestId"}""", writeToken)
            assertTrue(early.isError(), "apply before approval is refused")
            callTool(
                "kivra_hierarchy_modification_decide",
                """{"id":"$requestId","approver":{"kind":"ACTIVITY","id":"$rootId"},"approved":true}""",
                writeToken,
            )
            val applied = callTool("kivra_hierarchy_modification_apply", """{"id":"$requestId"}""", writeToken)
            assertFalse(applied.isError(), applied.toString())
            val got = callTool("kivra_hierarchy_activity_get", """{"id":"$childId"}""", readToken)
            assertEquals("updated", got.structured()["activity"]!!.jsonObject["description"]!!.jsonPrimitive.content)
            val again = callTool("kivra_hierarchy_modification_apply", """{"id":"$requestId"}""", writeToken)
            assertTrue(again.isError(), "double apply is refused")
            val unknown = callTool("kivra_hierarchy_modification_apply", """{"id":"no-such"}""", writeToken)
            assertTrue(unknown.isError())
        }
    }

    @Test
    fun `runs start list finish and artifacts attach list`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val activityId = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val orderId = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O","activity_id":"$activityId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val taskId = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T","order_id":"$orderId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val missing = callTool("kivra_hierarchy_run_start", """{"task_id":"no-such"}""", writeToken)
            assertTrue(missing.isError())
            assertEquals("NOT_FOUND", missing.errorCode())

            val runId = callTool(
                "kivra_hierarchy_run_start", """{"task_id":"$taskId"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val listed = callTool("kivra_hierarchy_run_list", """{"task_id":"$taskId"}""", readToken)
            assertFalse(listed.isError(), listed.toString())
            assertEquals(1, listed.structured()["runs"]!!.jsonArray.size)

            val badStatus = callTool(
                "kivra_hierarchy_run_finish", """{"id":"$runId","status":"RUNNING"}""", writeToken,
            )
            assertEquals(-32602, badStatus["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt(), "only terminal statuses close a run")
            val finished = callTool(
                "kivra_hierarchy_run_finish", """{"id":"$runId","status":"SUCCEEDED"}""", writeToken,
            )
            assertFalse(finished.isError(), finished.toString())
            val again = callTool(
                "kivra_hierarchy_run_finish", """{"id":"$runId","status":"FAILED"}""", writeToken,
            )
            assertTrue(again.isError(), "double finish is refused")

            val artifactId = callTool(
                "kivra_hierarchy_artifact_attach", """{"run_id":"$runId","name":"report.md"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            assertTrue(artifactId.isNotBlank())
            val artifacts = callTool("kivra_hierarchy_artifact_list", """{"run_id":"$runId"}""", readToken)
            assertFalse(artifacts.isError(), artifacts.toString())
            val rows = artifacts.structured()["artifacts"]!!.jsonArray
            assertEquals(1, rows.size)
            assertEquals("report.md", rows[0].jsonObject["name"]!!.jsonPrimitive.content)

            val aiView = callTool("kivra_hierarchy_artifact_list", """{"run_id":"$runId"}""", aiToken)
            assertFalse("name" in aiView.structured()["artifacts"]!!.jsonArray[0].jsonObject, "the AI principal never gets operator text")

            val noRun = callTool("kivra_hierarchy_artifact_attach", """{"run_id":"no-such","name":"x"}""", writeToken)
            assertTrue(noRun.isError())
        }
    }

    @Test
    fun `activity operation config round trips`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val created = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"Poller","type":"AI","operation_kind":"polling","operation_config":{"intervalSeconds":"300"}}""",
                writeToken,
            )
            assertFalse(created.isError(), created.toString())
            val id = created.structured()["id"]!!.jsonPrimitive.content

            val got = callTool("kivra_hierarchy_activity_get", """{"id":"$id"}""", readToken)
            assertFalse(got.isError(), got.toString())
            val activity = got.structured()["activity"]!!.jsonObject
            assertEquals("polling", activity["operation_kind"]!!.jsonPrimitive.content)
            assertEquals("300", activity["operation_config"]!!.jsonObject["intervalSeconds"]!!.jsonPrimitive.content)

            val badConfig = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"Bad","type":"AI","operation_config":{"intervalSeconds":[]}}""",
                writeToken,
            )
            assertEquals(-32602, badConfig["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt(), "non-string config values are refused")
        }
    }

    @Test
    fun `children tools list direct children and refuse unknown parents`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val rootId = callTool(
                "kivra_hierarchy_activity_create", """{"name":"R","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val childId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"C","type":"AI","parent_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val children = callTool("kivra_hierarchy_activity_children", """{"id":"$rootId"}""", readToken)
            assertFalse(children.isError(), children.toString())
            val rows = children.structured()["children"]!!.jsonArray
            assertEquals(1, rows.size)
            assertEquals(childId, rows[0].jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals("C", rows[0].jsonObject["name"]!!.jsonPrimitive.content)

            val leaf = callTool("kivra_hierarchy_activity_children", """{"id":"$childId"}""", readToken)
            assertFalse(leaf.isError(), leaf.toString())
            assertTrue(leaf.structured()["children"]!!.jsonArray.isEmpty(), "a leaf has no children")

            val aiView = callTool("kivra_hierarchy_activity_children", """{"id":"$rootId"}""", aiToken)
            assertFalse("name" in aiView.structured()["children"]!!.jsonArray[0].jsonObject, "the AI principal never gets operator text")

            val unknown = callTool("kivra_hierarchy_activity_children", """{"id":"no-such"}""", readToken)
            assertTrue(unknown.isError())
            assertEquals("NOT_FOUND", unknown.errorCode())

            val orderId = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O","activity_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val subOrderId = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O2","activity_id":"$rootId","parent_order_id":"$orderId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val orderChildren = callTool("kivra_hierarchy_order_children", """{"id":"$orderId"}""", readToken)
            assertFalse(orderChildren.isError(), orderChildren.toString())
            assertEquals(subOrderId, orderChildren.structured()["children"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)

            val taskId = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T","order_id":"$orderId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val subTaskId = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T2","order_id":"$orderId","parent_task_id":"$taskId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val taskChildren = callTool("kivra_hierarchy_task_children", """{"id":"$taskId"}""", readToken)
            assertFalse(taskChildren.isError(), taskChildren.toString())
            assertEquals(subTaskId, taskChildren.structured()["children"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)

            val noTask = callTool("kivra_hierarchy_task_children", """{"id":"no-such"}""", readToken)
            assertTrue(noTask.isError())
            assertEquals("NOT_FOUND", noTask.errorCode())
        }
    }

    @Test
    fun `activity operation update bumps revision with CAS`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val id = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val empty = callTool(
                "kivra_hierarchy_activity_operation_update", """{"id":"$id","expected_revision":0}""", writeToken,
            )
            assertEquals(-32602, empty["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt(), "nothing to update is refused")

            val stale = callTool(
                "kivra_hierarchy_activity_operation_update",
                """{"id":"$id","operation_kind":"polling","expected_revision":9}""",
                writeToken,
            )
            assertTrue(stale.isError(), "stale revision is refused")

            val updated = callTool(
                "kivra_hierarchy_activity_operation_update",
                """{"id":"$id","operation_kind":"polling","operation_config":{"intervalSeconds":"300"},"expected_revision":0}""",
                writeToken,
            )
            assertFalse(updated.isError(), updated.toString())

            val got = callTool("kivra_hierarchy_activity_get", """{"id":"$id"}""", readToken)
            assertEquals("polling", got.structured()["activity"]!!.jsonObject["operation_kind"]!!.jsonPrimitive.content)
            assertEquals("300", got.structured()["activity"]!!.jsonObject["operation_config"]!!.jsonObject["intervalSeconds"]!!.jsonPrimitive.content)
            assertEquals(1, got.structured()["activity"]!!.jsonObject["revision"]!!.jsonPrimitive.content.toInt())

            val unknown = callTool(
                "kivra_hierarchy_activity_operation_update",
                """{"id":"no-such","operation_kind":"polling","expected_revision":0}""",
                writeToken,
            )
            assertTrue(unknown.isError())
            assertEquals("NOT_FOUND", unknown.errorCode())
        }
    }

    @Test
    fun `dependency remove drops the edge and refuses missing edges`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val activityId = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val o1 = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O1","activity_id":"$activityId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val o2 = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O2","activity_id":"$activityId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val missingEdge = callTool(
                "kivra_hierarchy_order_dependency_remove",
                """{"id":"$o1","depends_on_id":"$o2"}""",
                writeToken,
            )
            assertTrue(missingEdge.isError())
            assertEquals("NOT_FOUND", missingEdge.errorCode())

            val added = callTool(
                "kivra_hierarchy_order_dependency_add",
                """{"id":"$o1","depends_on_id":"$o2"}""",
                writeToken,
            )
            assertFalse(added.isError(), added.toString())
            val removed = callTool(
                "kivra_hierarchy_order_dependency_remove",
                """{"id":"$o1","depends_on_id":"$o2"}""",
                writeToken,
            )
            assertFalse(removed.isError(), removed.toString())
            val listed = callTool("kivra_hierarchy_order_dependency_list", """{"id":"$o1"}""", readToken)
            assertTrue(listed.structured()["depends_on"]!!.jsonArray.isEmpty(), "the edge is gone")

            val unknownOrder = callTool(
                "kivra_hierarchy_order_dependency_remove",
                """{"id":"no-such","depends_on_id":"$o2"}""",
                writeToken,
            )
            assertTrue(unknownOrder.isError())
            assertEquals("NOT_FOUND", unknownOrder.errorCode())

            val taskId = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T","order_id":"$o1"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val noTask = callTool(
                "kivra_hierarchy_task_dependency_remove",
                """{"id":"no-such","depends_on_id":"$taskId"}""",
                writeToken,
            )
            assertTrue(noTask.isError())
            assertEquals("NOT_FOUND", noTask.errorCode())
        }
    }

    @Test
    fun `modification get and list discover requests`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val rootId = callTool(
                "kivra_hierarchy_activity_create", """{"name":"R","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val childId = callTool(
                "kivra_hierarchy_activity_create",
                """{"name":"C","type":"AI","parent_id":"$rootId"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val requestId = callTool(
                "kivra_hierarchy_modification_request",
                """{"target":{"kind":"ACTIVITY","id":"$childId"},"expected_revision":0,"reason":"clarify"}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val got = callTool("kivra_hierarchy_modification_get", """{"id":"$requestId"}""", readToken)
            assertFalse(got.isError(), got.toString())
            val request = got.structured()["modification"]!!.jsonObject
            assertEquals("REQUESTED", request["status"]!!.jsonPrimitive.content)
            assertEquals("clarify", request["reason"]!!.jsonPrimitive.content)
            assertEquals(rootId, request["approver"]!!.jsonObject["id"]!!.jsonPrimitive.content)

            val aiView = callTool("kivra_hierarchy_modification_get", """{"id":"$requestId"}""", aiToken)
            assertFalse("reason" in aiView.structured()["modification"]!!.jsonObject, "the AI principal never gets operator text")

            val listed = callTool(
                "kivra_hierarchy_modification_list",
                """{"target":{"kind":"ACTIVITY","id":"$childId"}}""",
                readToken,
            )
            assertFalse(listed.isError(), listed.toString())
            assertEquals(requestId, listed.structured()["modifications"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)

            val empty = callTool(
                "kivra_hierarchy_modification_list",
                """{"target":{"kind":"ACTIVITY","id":"$rootId"}}""",
                readToken,
            )
            assertTrue(empty.structured()["modifications"]!!.jsonArray.isEmpty(), "no requests target the root")

            val unknown = callTool("kivra_hierarchy_modification_get", """{"id":"no-such"}""", readToken)
            assertTrue(unknown.isError())
            assertEquals("NOT_FOUND", unknown.errorCode())
        }
    }

    @Test
    fun `binding lists show the recorded assignments`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val activityId = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val orderId = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O","activity_id":"$activityId","domain_binds":[{"resource":"repo","actions":["read"]}]}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val taskId = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T","order_id":"$orderId","exec_perms":[{"resource":"repo","actions":["read"]}]}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val orderBinds = callTool("kivra_hierarchy_order_binding_list", """{"id":"$orderId"}""", readToken)
            assertFalse(orderBinds.isError(), orderBinds.toString())
            val orderRows = orderBinds.structured()["bindings"]!!.jsonArray
            assertEquals(1, orderRows.size)
            assertEquals("ACTIVITY_TO_OWN_ORDER_DOMAIN", orderRows[0].jsonObject["assignment"]!!.jsonPrimitive.content)

            val taskBinds = callTool("kivra_hierarchy_task_binding_list", """{"id":"$taskId"}""", readToken)
            assertFalse(taskBinds.isError(), taskBinds.toString())
            assertEquals("ORDER_TO_OWN_TASK_EXEC", taskBinds.structured()["bindings"]!!.jsonArray[0].jsonObject["assignment"]!!.jsonPrimitive.content)

            val activityBinds = callTool("kivra_hierarchy_activity_binding_list", """{"id":"$activityId"}""", readToken)
            assertFalse(activityBinds.isError(), activityBinds.toString())
            assertTrue(activityBinds.structured()["bindings"]!!.jsonArray.isEmpty(), "the root has no granter")

            val unknown = callTool("kivra_hierarchy_order_binding_list", """{"id":"no-such"}""", readToken)
            assertTrue(unknown.isError())
            assertEquals("NOT_FOUND", unknown.errorCode())
        }
    }

    @Test
    fun `binding revoke removes the edge and refuses missing edges`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val activityId = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val orderId = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O","activity_id":"$activityId","domain_binds":[{"resource":"repo","actions":["read"]}]}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val taskId = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T","order_id":"$orderId","exec_perms":[{"resource":"repo","actions":["read"]}]}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content

            val revoked = callTool(
                "kivra_hierarchy_binding_revoke",
                """{"granter":{"kind":"ORDER","id":"$orderId"},"target":{"kind":"TASK","id":"$taskId"}}""",
                writeToken,
            )
            assertFalse(revoked.isError(), revoked.toString())
            assertEquals(1, revoked.structured()["revoked"]!!.jsonPrimitive.content.toInt())
            assertEquals(0, revoked.structured()["stopped_runs"]!!.jsonPrimitive.content.toInt())

            val listed = callTool("kivra_hierarchy_task_binding_list", """{"id":"$taskId"}""", readToken)
            assertTrue(listed.structured()["bindings"]!!.jsonArray.isEmpty(), "the edge is gone")

            val again = callTool(
                "kivra_hierarchy_binding_revoke",
                """{"granter":{"kind":"ORDER","id":"$orderId"},"target":{"kind":"TASK","id":"$taskId"}}""",
                writeToken,
            )
            assertTrue(again.isError())
            assertEquals("NOT_FOUND", again.errorCode())
        }
    }

    @Test
    fun `order and task creation follow the hierarchy rules`() = TestDb().use { db ->
        testApplication {
            setUp(deps(db, hierarchy = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), text = true))
            val activityId = callTool(
                "kivra_hierarchy_activity_create", """{"name":"A","type":"AI"}""", writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val orderId = callTool(
                "kivra_hierarchy_order_create",
                """{"title":"O1","activity_id":"$activityId","domain_binds":[{"resource":"repo","actions":["read","write"]}]}""",
                writeToken,
            ).structured()["id"]!!.jsonPrimitive.content
            val task = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T1","order_id":"$orderId","exec_perms":[{"resource":"repo","actions":["read"]}]}""",
                writeToken,
            )
            assertFalse(task.isError(), task.toString())
            val taskId = task.structured()["id"]!!.jsonPrimitive.content
            val got = callTool("kivra_hierarchy_task_get", """{"id":"$taskId"}""", readToken)
            assertEquals("T1", got.structured()["task"]!!.jsonObject["title"]!!.jsonPrimitive.content)

            val overPerm = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T9","order_id":"$orderId","exec_perms":[{"resource":"repo","actions":["delete"]}]}""",
                writeToken,
            )
            assertTrue(overPerm.isError())
            assertEquals("REFUSED", overPerm.errorCode())

            val badOrder = callTool(
                "kivra_hierarchy_task_create",
                """{"title":"T2","order_id":"no-such-order"}""",
                writeToken,
            )
            assertTrue(badOrder.isError())
            assertEquals("NOT_FOUND", badOrder.errorCode())
        }
    }
}
