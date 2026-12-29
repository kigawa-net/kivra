package net.kigawa.kivra.routes

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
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
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.resolveTaskApiIdentity
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.GrantService
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.PermissionManager
import net.kigawa.kivra.core.hierarchy.RevocationService
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbArtifactStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbTaskRunStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.TestDb

private val grantIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val GRANT_OPERATOR = "operator@example.com"

/**
 * Standalone 付与 (POST /api/hierarchy/bindings)。割り当て表に従い、範囲内で
 * 対象の権限集合へ書き戻す。
 */
class HierarchyGrantRoutesTest {
    private val clock: Clock = Clock.systemUTC()

    private fun ApplicationTestBuilder.setUp(db: TestDb) {
        val activities = DbActivityStore(db.database, clock)
        val orders = DbOrderStore(db.database, clock)
        val tasks = DbTaskStore(db.database, clock)
        val bindings = net.kigawa.kivra.core.hierarchy.InMemoryBindingStore()
        application {
            install(ContentNegotiation) { json() }
            routing {
                configureHierarchyRoutes(
                    ActivityManager(activities, bindings),
                    OrderManager(activities, orders, bindings),
                    TaskManager(orders, tasks, bindings),
                    net.kigawa.kivra.core.hierarchy.DependencyService(
                        orders,
                        tasks,
                        net.kigawa.kivra.db.DbOrderDependencyStore(db.database, clock),
                        net.kigawa.kivra.db.DbTaskDependencyStore(db.database, clock),
                    ),
                    grantIdentity,
                    principalStore = net.kigawa.kivra.db.DbHierarchyPrincipalStore(db.database, clock),
                    permissions = PermissionManager(bindings),
                    revocations = RevocationService(
                        PermissionManager(bindings),
                        activities, orders, tasks,
                    ),
                    grants = GrantService(activities, orders, tasks, bindings),
                    taskRuns = TaskRunManager(
                        tasks,
                        DbTaskRunStore(db.database, clock),
                        DbArtifactStore(db.database),
                    ),
                )
            }
        }
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun ApplicationTestBuilder.createActivity(
        name: String,
        parentId: String? = null,
        withBinds: Boolean = false,
    ): String {
        val parentPart = if (parentId == null) "" else ""","parentId":"$parentId""""
        val bindsPart = if (!withBinds) "" else
            ""","domainBinds":[{"resource":"repo","actions":["read"],"constraints":[]}],"scopedBinds":[{"resource":"repo","actions":["read"],"constraints":[]}]"""
        val res = client.post("/api/hierarchy/activities") {
            header("X-Auth-Request-Email", GRANT_OPERATOR)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"$name","type":"AI"$parentPart$bindsPart}""")
        }
        assertEquals(HttpStatusCode.Created, res.status, res.bodyAsText())
        return res.json().getValue("id").jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.createOrder(activityId: String): String {
        val res = client.post("/api/hierarchy/orders") {
            header("X-Auth-Request-Email", GRANT_OPERATOR)
            contentType(ContentType.Application.Json)
            setBody(
                """{"title":"T","activityId":"$activityId","domainBinds":[{"resource":"repo","actions":["read"],"constraints":[]}]}""",
            )
        }
        assertEquals(HttpStatusCode.Created, res.status, res.bodyAsText())
        return res.json().getValue("id").jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.createTask(orderId: String): String {
        val res = client.post("/api/hierarchy/tasks") {
            header("X-Auth-Request-Email", GRANT_OPERATOR)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"T","orderId":"$orderId"}""")
        }
        assertEquals(HttpStatusCode.Created, res.status)
        return res.json().getValue("id").jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.grant(
        granterKind: String,
        granterId: String,
        targetKind: String,
        targetId: String,
        assignment: String?,
        perms: String,
        expectedRevision: Long?,
        withAuth: Boolean = true,
    ): HttpResponse = client.post("/api/hierarchy/bindings") {
        if (withAuth) header("X-Auth-Request-Email", GRANT_OPERATOR)
        contentType(ContentType.Application.Json)
        val assignmentPart = if (assignment == null) "" else ""","assignment":"$assignment""""
        val revisionPart = if (expectedRevision == null) "" else ""","expectedRevision":$expectedRevision"""
        setBody(
            """{"granter":{"kind":"$granterKind","id":"$granterId"},"target":{"kind":"$targetKind","id":"$targetId"}$assignmentPart,"execPerms":[$perms]$revisionPart}""",
        )
    }

    @Test
    fun `order grants exec to its own task and the task reflects it`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = createActivity("Root")
            val order = createOrder(root)
            val task = createTask(order)

            val granted = grant(
                "ORDER", order, "TASK", task,
                "ORDER_TO_OWN_TASK_EXEC",
                """{"resource":"repo","actions":["read"],"constraints":[]}""",
                0,
            )
            assertEquals(HttpStatusCode.Created, granted.status)
            assertTrue(granted.json().getValue("id").jsonPrimitive.content.isNotBlank())

            val got = client.get("/api/hierarchy/tasks/$task") {
                header("X-Auth-Request-Email", GRANT_OPERATOR)
            }
            val perms = got.json().getValue("execPerms").jsonArray
            assertTrue(perms.any { it.jsonObject.getValue("resource").jsonPrimitive.content == "repo" })

            val bindings = client.get("/api/hierarchy/tasks/$task/bindings") {
                header("X-Auth-Request-Email", GRANT_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, bindings.status)
            val edges = Json.parseToJsonElement(bindings.bodyAsText()).jsonArray
            assertTrue(
                edges.any {
                    val row = it.jsonObject
                    row.getValue("assignment").jsonPrimitive.content == "ORDER_TO_OWN_TASK_EXEC" &&
                        row.getValue("granter").jsonObject.getValue("id").jsonPrimitive.content == order
                },
                bindings.bodyAsText(),
            )
        }
    }

    @Test
    fun `out of range stale and unrelated grants are refused`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = createActivity("Root")
            val child = createActivity("Child", root)
            val outsider = createActivity("Outsider", root, withBinds = true)
            val order = createOrder(root)
            val task = createTask(order)

            val over = grant(
                "ACTIVITY", root, "ACTIVITY", child,
                "ACTIVITY_TO_CHILD_DOMAIN",
                """{"resource":"repo","actions":["admin"],"constraints":[]}""",
                0,
            )
            assertEquals(HttpStatusCode.BadRequest, over.status, "beyond the held range")

            val stale = grant(
                "ORDER", order, "TASK", task,
                "ORDER_TO_OWN_TASK_EXEC",
                """{"resource":"repo","actions":["read"],"constraints":[]}""",
                9,
            )
            assertEquals(HttpStatusCode.Conflict, stale.status)

            val unrelated = grant(
                "ACTIVITY", outsider, "ORDER", order,
                "ACTIVITY_TO_OWN_ORDER_DOMAIN",
                """{"resource":"repo","actions":["read"],"constraints":[]}""",
                0,
            )
            assertEquals(HttpStatusCode.BadRequest, unrelated.status, "a non-owning activity cannot grant")

            val delegation = grant(
                "TASK", task, "TASK", task,
                "TASK_TO_CHILD_EXEC",
                """{"resource":"repo","actions":["read"],"constraints":[]}""",
                0,
            )
            assertEquals(HttpStatusCode.BadRequest, delegation.status, "task delegation stays creation-only")

            val unknown = grant(
                "ORDER", order, "TASK", "no-such-task",
                "ORDER_TO_OWN_TASK_EXEC",
                """{"resource":"repo","actions":["read"],"constraints":[]}""",
                0,
            )
            assertEquals(HttpStatusCode.NotFound, unknown.status)

            val badAssignment = grant(
                "ORDER", order, "TASK", task,
                "BOGUS",
                """{"resource":"repo","actions":["read"],"constraints":[]}""",
                0,
            )
            assertEquals(HttpStatusCode.BadRequest, badAssignment.status)

            val noPerms = grant(
                "ORDER", order, "TASK", task,
                "ORDER_TO_OWN_TASK_EXEC",
                "",
                0,
            )
            assertEquals(HttpStatusCode.BadRequest, noPerms.status)

            val noAuth = grant(
                "ORDER", order, "TASK", task,
                "ORDER_TO_OWN_TASK_EXEC",
                """{"resource":"repo","actions":["read"],"constraints":[]}""",
                0,
                withAuth = false,
            )
            assertEquals(HttpStatusCode.Unauthorized, noAuth.status)
        }
    }
}
