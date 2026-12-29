package net.kigawa.kivra.routes

import io.ktor.client.request.delete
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
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.PermissionManager
import net.kigawa.kivra.core.hierarchy.RevocationService
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbArtifactStore
import net.kigawa.kivra.db.DbHierarchyPrincipalStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbTaskRunStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.TestDb

private val directDeleteIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val DIRECT_DELETE_OPERATOR = "operator@example.com"

/**
 * 親→子の直接削除 (DELETE)。自己・トップレベル・参照残存は拒否する。
 */
class HierarchyDirectDeleteRoutesTest {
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
                    directDeleteIdentity,
                    principalStore = DbHierarchyPrincipalStore(db.database, clock),
                    permissions = PermissionManager(bindings),
                    revocations = RevocationService(
                        PermissionManager(bindings),
                        activities, orders, tasks,
                    ),
                    grants = net.kigawa.kivra.core.hierarchy.GrantService(activities, orders, tasks, bindings),
                    taskRuns = net.kigawa.kivra.core.hierarchy.TaskRunManager(
                        tasks,
                        DbTaskRunStore(db.database, clock),
                        DbArtifactStore(db.database),
                    ),
                )
            }
        }
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun ApplicationTestBuilder.createActivity(name: String, parentId: String? = null): String {
        val parentPart = if (parentId == null) "" else ""","parentId":"$parentId""""
        val res = client.post("/api/hierarchy/activities") {
            header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"$name","type":"AI"$parentPart}""")
        }
        assertEquals(HttpStatusCode.Created, res.status)
        return res.json().getValue("id").jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.createOrder(activityId: String, parentOrderId: String? = null): String {
        val parentPart = if (parentOrderId == null) "" else ""","parentOrderId":"$parentOrderId""""
        val res = client.post("/api/hierarchy/orders") {
            header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"T","activityId":"$activityId"$parentPart}""")
        }
        assertEquals(HttpStatusCode.Created, res.status)
        return res.json().getValue("id").jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.createTask(orderId: String, parentTaskId: String? = null): String {
        val parentPart = if (parentTaskId == null) "" else ""","parentTaskId":"$parentTaskId""""
        val res = client.post("/api/hierarchy/tasks") {
            header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"T","orderId":"$orderId"$parentPart}""")
        }
        assertEquals(HttpStatusCode.Created, res.status)
        return res.json().getValue("id").jsonPrimitive.content
    }

    private suspend fun ApplicationTestBuilder.delete(path: String, withAuth: Boolean = true): HttpResponse =
        client.delete(path) {
            if (withAuth) header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
        }

    @Test
    fun `parent deletes leaf activity order and task`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = createActivity("Root")
            val child = createActivity("Child", root)

            val deleted = delete("/api/hierarchy/activities/$child")
            assertEquals(HttpStatusCode.OK, deleted.status)
            assertEquals(child, deleted.json().getValue("id").jsonPrimitive.content)

            val gone = client.get("/api/hierarchy/activities/$child") {
                header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
            }
            assertEquals(HttpStatusCode.NotFound, gone.status)

            val bindings = client.get("/api/hierarchy/activities/$root/bindings") {
                header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, bindings.status)

            val order = createOrder(root)
            val subOrder = createOrder(root, order)
            assertEquals(HttpStatusCode.OK, delete("/api/hierarchy/orders/$subOrder").status)

            val task = createTask(order)
            val subTask = createTask(order, task)
            assertEquals(HttpStatusCode.OK, delete("/api/hierarchy/tasks/$subTask").status)
            val taskGone = client.get("/api/hierarchy/tasks/$subTask") {
                header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
            }
            assertEquals(HttpStatusCode.NotFound, taskGone.status)
        }
    }

    @Test
    fun `referenced entities are not deletable`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = createActivity("Root")
            val mid = createActivity("Mid", root)
            createActivity("Leaf", mid)
            assertEquals(
                HttpStatusCode.BadRequest,
                delete("/api/hierarchy/activities/$mid").status,
                "a child with children stays",
            )

            val order = createOrder(root)
            assertEquals(
                HttpStatusCode.BadRequest,
                delete("/api/hierarchy/activities/$root").status,
                "an activity with orders stays (root itself is never deletable)",
            )

            val subOrder = createOrder(root, order)
            createTask(order)
            assertEquals(
                HttpStatusCode.BadRequest,
                delete("/api/hierarchy/orders/$order").status,
                "an order with tasks stays",
            )

            val o2 = createOrder(root)
            val dep = client.post("/api/hierarchy/orders/$subOrder/dependencies") {
                header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"dependsOnId":"$o2"}""")
            }
            assertEquals(HttpStatusCode.Created, dep.status)
            assertEquals(
                HttpStatusCode.BadRequest,
                delete("/api/hierarchy/orders/$subOrder").status,
                "an order with dependency edges stays",
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                delete("/api/hierarchy/orders/$o2").status,
                "a depended-on order stays",
            )

            val task = createTask(order)
            val subTask = createTask(order, task)
            val runManager = net.kigawa.kivra.core.hierarchy.TaskRunManager(
                DbTaskStore(db.database, clock),
                DbTaskRunStore(db.database, clock),
                DbArtifactStore(db.database),
            )
            assertTrue(runManager.start(net.kigawa.kivra.core.hierarchy.TaskId(subTask)) != null)
            assertEquals(
                HttpStatusCode.BadRequest,
                delete("/api/hierarchy/tasks/$subTask").status,
                "a task with runs stays",
            )

            val t2 = createTask(order)
            val tDep = client.post("/api/hierarchy/tasks/$subTask/dependencies") {
                header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"dependsOnId":"$t2"}""")
            }
            assertEquals(HttpStatusCode.Created, tDep.status)
            // runs still block first; remove the run-guard by deleting nothing: the edge alone also blocks.
            val leaf = createTask(order, task)
            val leafDep = client.post("/api/hierarchy/tasks/$leaf/dependencies") {
                header("X-Auth-Request-Email", DIRECT_DELETE_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"dependsOnId":"$t2"}""")
            }
            assertEquals(HttpStatusCode.Created, leafDep.status)
            assertEquals(
                HttpStatusCode.BadRequest,
                delete("/api/hierarchy/tasks/$leaf").status,
                "a task with dependency edges stays",
            )
        }
    }

    @Test
    fun `root top-level unknown and unauthenticated deletes are refused`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = createActivity("Root")
            assertEquals(HttpStatusCode.BadRequest, delete("/api/hierarchy/activities/$root").status)

            val order = createOrder(root)
            assertEquals(HttpStatusCode.BadRequest, delete("/api/hierarchy/orders/$order").status)

            val task = createTask(order)
            assertEquals(HttpStatusCode.BadRequest, delete("/api/hierarchy/tasks/$task").status)

            assertEquals(HttpStatusCode.NotFound, delete("/api/hierarchy/activities/no-such-id").status)
            assertEquals(HttpStatusCode.Unauthorized, delete("/api/hierarchy/activities/$root", withAuth = false).status)
        }
    }
}
