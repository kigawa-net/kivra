package net.kigawa.kivra.routes

import io.ktor.client.request.header
import io.ktor.client.request.patch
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.resolveTaskApiIdentity
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.PermissionManager
import net.kigawa.kivra.core.hierarchy.RevocationService
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.TestDb

private val directUpdateIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val DIRECT_UPDATE_OPERATOR = "operator@example.com"

/**
 * 親→子の直接更新 (PATCH)。自己改変は改変フローのまま。
 */
class HierarchyDirectUpdateRoutesTest {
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
                    directUpdateIdentity,
                    principalStore = net.kigawa.kivra.db.DbHierarchyPrincipalStore(db.database, clock),
                    permissions = PermissionManager(bindings),
                    revocations = RevocationService(
                        PermissionManager(bindings),
                        activities, orders, tasks,
                    ),
                    grants = net.kigawa.kivra.core.hierarchy.GrantService(activities, orders, tasks, bindings),
                    taskRuns = net.kigawa.kivra.core.hierarchy.TaskRunManager(
                        tasks,
                        net.kigawa.kivra.db.DbTaskRunStore(db.database, clock),
                        net.kigawa.kivra.db.DbArtifactStore(db.database),
                    ),
                )
            }
        }
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun ApplicationTestBuilder.createActivity(name: String, parentId: String? = null): String {
        val parentPart = if (parentId == null) "" else ""","parentId":"$parentId""""
        val res = client.post("/api/hierarchy/activities") {
            header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"$name","type":"AI"$parentPart}""")
        }
        assertEquals(HttpStatusCode.Created, res.status)
        return res.json().getValue("id").jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.createOrder(activityId: String, parentOrderId: String? = null): String {
        val parentPart = if (parentOrderId == null) "" else ""","parentOrderId":"$parentOrderId""""
        val res = client.post("/api/hierarchy/orders") {
            header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"T","activityId":"$activityId"$parentPart}""")
        }
        assertEquals(HttpStatusCode.Created, res.status)
        return res.json().getValue("id").jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.createTask(orderId: String, parentTaskId: String? = null): String {
        val parentPart = if (parentTaskId == null) "" else ""","parentTaskId":"$parentTaskId""""
        val res = client.post("/api/hierarchy/tasks") {
            header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"T","orderId":"$orderId"$parentPart}""")
        }
        assertEquals(HttpStatusCode.Created, res.status)
        return res.json().getValue("id").jsonPrimitive.content
    }

    @Test
    fun `parent updates child activity and revision advances`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = createActivity("Root")
            val child = createActivity("Child", root)

            val patched = client.patch("/api/hierarchy/activities/$child") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Renamed","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.OK, patched.status)
            val body = patched.json()
            assertEquals("Renamed", body.getValue("name").jsonPrimitive.content)
            assertEquals(1, body.getValue("revision").jsonPrimitive.content.toInt())

            val stale = client.patch("/api/hierarchy/activities/$child") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Again","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.Conflict, stale.status)
        }
    }

    @Test
    fun `root activity and top-level order and task need the modification flow`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = createActivity("Root")
            val rootPatch = client.patch("/api/hierarchy/activities/$root") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Nope","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, rootPatch.status)

            val order = createOrder(root)
            val orderPatch = client.patch("/api/hierarchy/orders/$order") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Nope","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, orderPatch.status)

            val task = createTask(order)
            val taskPatch = client.patch("/api/hierarchy/tasks/$task") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Nope","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, taskPatch.status)
        }
    }

    @Test
    fun `parent updates child order and child task`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = createActivity("Root")
            val parentOrder = createOrder(root)
            val childOrder = createOrder(root, parentOrder)
            val orderPatched = client.patch("/api/hierarchy/orders/$childOrder") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Child2","description":"d","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.OK, orderPatched.status)
            assertEquals("Child2", orderPatched.json().getValue("title").jsonPrimitive.content)

            val parentTask = createTask(parentOrder)
            val childTask = createTask(parentOrder, parentTask)
            val taskPatched = client.patch("/api/hierarchy/tasks/$childTask") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Sub2","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.OK, taskPatched.status)
            assertEquals("Sub2", taskPatched.json().getValue("title").jsonPrimitive.content)
        }
    }

    @Test
    fun `invalid input is 400 and unknown is 404`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = createActivity("Root")
            val child = createActivity("Child", root)

            val nothing = client.patch("/api/hierarchy/activities/$child") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, nothing.status)

            val badStatus = client.patch("/api/hierarchy/activities/$child") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"status":"BOGUS","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badStatus.status)

            val missingRev = client.patch("/api/hierarchy/activities/$child") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"X"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, missingRev.status)

            val unknown = client.patch("/api/hierarchy/activities/does-not-exist-1") {
                header("X-Auth-Request-Email", DIRECT_UPDATE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"X","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.NotFound, unknown.status)

            val noAuth = client.patch("/api/hierarchy/activities/$child") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"X","expectedRevision":1}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, noAuth.status)
            assertTrue(noAuth.bodyAsText().isNotBlank())
        }
    }
}
