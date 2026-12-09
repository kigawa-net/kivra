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
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.TestDb

private val identity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val OPERATOR = "operator@example.com"

class HierarchyRoutesTest {
    private val clock: Clock = Clock.systemUTC()

    private fun ApplicationTestBuilder.setUp(db: TestDb) {
        val activities = DbActivityStore(db.database, clock)
        val orders = DbOrderStore(db.database, clock)
        val tasks = DbTaskStore(db.database, clock)
        application {
            install(ContentNegotiation) { json() }
            routing {
                configureHierarchyRoutes(
                    ActivityManager(activities),
                    OrderManager(activities, orders),
                    TaskManager(orders, tasks),
                    net.kigawa.kivra.core.hierarchy.DependencyService(
                        orders,
                        tasks,
                        net.kigawa.kivra.db.DbOrderDependencyStore(db.database, clock),
                        net.kigawa.kivra.db.DbTaskDependencyStore(db.database, clock),
                    ),
                    identity,
                )
            }
        }
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    @Test
    fun `unauthenticated callers get 401`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val get = client.get("/api/hierarchy/activities")
            assertEquals(HttpStatusCode.Unauthorized, get.status)
            val post = client.post("/api/hierarchy/activities") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"A","type":"AI"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, post.status)
        }
    }

    @Test
    fun `create and get round trip with hierarchy rules enforced`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Root","type":"AI"}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val activityId = created.json().getValue("id").jsonPrimitive.content

            val second = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Root2","type":"AI"}""")
            }
            assertEquals(HttpStatusCode.Conflict, second.status, "a second root is refused")

            val got = client.get("/api/hierarchy/activities/$activityId") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, got.status)
            assertEquals("Root", got.json().getValue("name").jsonPrimitive.content)
            assertTrue(got.json().getValue("operationConfig").jsonObject.isEmpty(), "no config by default")

            val order = client.post("/api/hierarchy/orders") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"O1","activityId":"$activityId","domainBinds":[{"resource":"repo","actions":["read","write"]}]}""")
            }
            assertEquals(HttpStatusCode.Created, order.status)
            val orderId = order.json().getValue("id").jsonPrimitive.content

            val task = client.post("/api/hierarchy/tasks") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"T1","orderId":"$orderId","execPerms":[{"resource":"repo","actions":["delete"]}]}""")
            }
            assertEquals(HttpStatusCode.BadRequest, task.status, "exec beyond the order domain is refused")

            val listed = client.get("/api/hierarchy/orders?activityId=$activityId") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, listed.status)
            val listedArray = Json.parseToJsonElement(listed.bodyAsText()).jsonArray
            assertEquals(1, listedArray.size, "list is the created order")
        }
    }

    @Test
    fun `activity operation config round trips and validates`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Poller","type":"AI","operationKind":"polling","operationConfig":{"intervalSeconds":"300"}}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val activityId = created.json().getValue("id").jsonPrimitive.content

            val got = client.get("/api/hierarchy/activities/$activityId") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, got.status)
            assertEquals("polling", got.json().getValue("operationKind").jsonPrimitive.content)
            assertEquals("300", got.json().getValue("operationConfig").jsonObject.getValue("intervalSeconds").jsonPrimitive.content)

            val badShape = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Bad","type":"AI","operationConfig":{"intervalSeconds":""}}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badShape.status, "blank config values are refused")
        }
    }

    @Test
    fun `order dependencies add list and refuse cycles`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val a = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"A","type":"AI"}""")
            }
            val activityId = a.json().getValue("id").jsonPrimitive.content
            suspend fun createOrder(title: String): String {
                val res = client.post("/api/hierarchy/orders") {
                    header("X-Auth-Request-Email", OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody("""{"title":"$title","activityId":"$activityId"}""")
                }
                assertEquals(HttpStatusCode.Created, res.status)
                return res.json().getValue("id").jsonPrimitive.content
            }
            val o1 = createOrder("O1")
            val o2 = createOrder("O2")

            val dep = client.post("/api/hierarchy/orders/$o1/dependencies") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"dependsOnId":"$o2"}""")
            }
            assertEquals(HttpStatusCode.Created, dep.status)

            val cycle = client.post("/api/hierarchy/orders/$o2/dependencies") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"dependsOnId":"$o1"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, cycle.status)

            val listed = client.get("/api/hierarchy/orders/$o1/dependencies") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, listed.status)
            val listedJson = listed.json()
            assertEquals(listOf(o2), listedJson.getValue("dependsOn").jsonArray.map { it.jsonPrimitive.content })
            assertTrue(listedJson.getValue("dependents").jsonArray.isEmpty())
        }
    }

    @Test
    fun `task dependency endpoints answer`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val missing = client.get("/api/hierarchy/orders/no-such/dependencies") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.NotFound, missing.status)
        }
    }

    @Test
    fun `unknown ids are 404 and bad input is 400`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val missing = client.get("/api/hierarchy/activities/no-such") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.NotFound, missing.status)
            val badType = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"A","type":"BOGUS"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badType.status)
            val badId = client.get("/api/hierarchy/activities/!!!") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.BadRequest, badId.status, "an id outside the shape is 400, not 404")
        }
    }

    @Test
    fun `control characters in text are refused`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val evil = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{\"name\":\"A\\u0001B\",\"type\":\"AI\"}")
            }
            assertEquals(HttpStatusCode.BadRequest, evil.status)
        }
    }
}
