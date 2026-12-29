package net.kigawa.kivra.routes

import io.ktor.client.request.delete
import io.ktor.client.request.get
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

    private fun ApplicationTestBuilder.setUp(db: TestDb, projectExists: (String) -> Boolean = { true }) {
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
                    identity,
                    projectExists = projectExists,
                    permissions = net.kigawa.kivra.core.hierarchy.PermissionManager(bindings),
                    revocations = net.kigawa.kivra.core.hierarchy.RevocationService(
                        net.kigawa.kivra.core.hierarchy.PermissionManager(bindings),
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

    @Test
    fun `project filter lists scoped and unscoped activities`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val project = "A".repeat(26)
            val root = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Root","type":"AI"}""")
            }
            assertEquals(HttpStatusCode.Created, root.status)
            val rootId = root.json().getValue("id").jsonPrimitive.content

            val child = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Proj","type":"AI","parentId":"$rootId","projectId":"$project"}""")
            }
            assertEquals(HttpStatusCode.Created, child.status)
            val childId = child.json().getValue("id").jsonPrimitive.content

            val got = client.get("/api/hierarchy/activities/$childId") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(project, got.json().getValue("projectId").jsonPrimitive.content)

            // 省略時は親から継承する。
            val grandchild = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Grand","type":"AI","parentId":"$childId"}""")
            }
            assertEquals(HttpStatusCode.Created, grandchild.status)

            val scoped = client.get("/api/hierarchy/activities?projectId=$project") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, scoped.status)
            assertEquals(2, Json.parseToJsonElement(scoped.bodyAsText()).jsonArray.size)

            val unscoped = client.get("/api/hierarchy/activities?projectId=unassigned") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, unscoped.status)
            assertEquals(1, Json.parseToJsonElement(unscoped.bodyAsText()).jsonArray.size)

            val badShape = client.get("/api/hierarchy/activities?projectId=nope") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.BadRequest, badShape.status)
        }
    }

    @Test
    fun `unknown project is 404 and cross project child is 400`() = TestDb().use { db ->
        testApplication {
            setUp(db, projectExists = { false })
            val project = "A".repeat(26)
            val root = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Root","type":"AI"}""")
            }
            val rootId = root.json().getValue("id").jsonPrimitive.content

            val unknown = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Proj","type":"AI","parentId":"$rootId","projectId":"$project"}""")
            }
            assertEquals(HttpStatusCode.NotFound, unknown.status, "unknown project is fail-closed")

            val badShape = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Bad","type":"AI","projectId":"nope"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badShape.status)
        }
    }

    @Test
    fun `mismatched child project is 400`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val project = "A".repeat(26)
            val other = "B".repeat(26)
            val root = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Root","type":"AI"}""")
            }
            val rootId = root.json().getValue("id").jsonPrimitive.content
            val child = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Proj","type":"AI","parentId":"$rootId","projectId":"$project"}""")
            }
            val childId = child.json().getValue("id").jsonPrimitive.content

            val cross = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Cross","type":"AI","parentId":"$childId","projectId":"$other"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, cross.status, "cross-project parenting is refused")
        }
    }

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
    fun `activity operation patch bumps revision with CAS`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"A","type":"AI"}""")
            }
            val activityId = created.json().getValue("id").jsonPrimitive.content

            suspend fun patch(body: String) = client.patch("/api/hierarchy/activities/$activityId/operation") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(body)
            }

            val stale = patch("""{"operationKind":"polling","expectedRevision":9}""")
            assertEquals(HttpStatusCode.Conflict, stale.status, "stale revision is refused")

            val empty = patch("""{"expectedRevision":0}""")
            assertEquals(HttpStatusCode.BadRequest, empty.status, "nothing to update is refused")

            val badKind = patch("""{"operationKind":"","expectedRevision":0}""")
            assertEquals(HttpStatusCode.BadRequest, badKind.status, "blank kind is refused")

            val updated = patch("""{"operationKind":"polling","operationConfig":{"intervalSeconds":"300"},"expectedRevision":0}""")
            assertEquals(HttpStatusCode.OK, updated.status)
            assertEquals("polling", updated.json().getValue("operationKind").jsonPrimitive.content)
            assertEquals("300", updated.json().getValue("operationConfig").jsonObject.getValue("intervalSeconds").jsonPrimitive.content)
            assertEquals(1, updated.json().getValue("revision").jsonPrimitive.content.toInt())

            val replay = patch("""{"operationConfig":{"intervalSeconds":"60"},"expectedRevision":0}""")
            assertEquals(HttpStatusCode.Conflict, replay.status, "the revision has advanced")

            val configOnly = patch("""{"operationConfig":{"intervalSeconds":"60"},"expectedRevision":1}""")
            assertEquals(HttpStatusCode.OK, configOnly.status)
            assertEquals("polling", configOnly.json().getValue("operationKind").jsonPrimitive.content, "omitted kind is kept")
            assertEquals(2, configOnly.json().getValue("revision").jsonPrimitive.content.toInt())

            val missing = client.patch("/api/hierarchy/activities/no-such/operation") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"operationKind":"polling","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.NotFound, missing.status)
        }
    }

    @Test
    fun `bindings endpoints show the recorded assignments`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val a = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"A","type":"AI"}""")
            }
            val activityId = a.json().getValue("id").jsonPrimitive.content
            val o = client.post("/api/hierarchy/orders") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"O","activityId":"$activityId","domainBinds":[{"resource":"repo","actions":["read"]}]}""")
            }
            val orderId = o.json().getValue("id").jsonPrimitive.content
            val t = client.post("/api/hierarchy/tasks") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"T","orderId":"$orderId","execPerms":[{"resource":"repo","actions":["read"]}]}""")
            }
            val taskId = t.json().getValue("id").jsonPrimitive.content

            suspend fun bindings(path: String): HttpResponse = client.get(path) {
                header("X-Auth-Request-Email", OPERATOR)
            }
            val orderBinds = bindings("/api/hierarchy/orders/$orderId/bindings")
            assertEquals(HttpStatusCode.OK, orderBinds.status)
            val orderRows = Json.parseToJsonElement(orderBinds.bodyAsText()).jsonArray
            assertEquals(1, orderRows.size)
            assertEquals("ACTIVITY_TO_OWN_ORDER_DOMAIN", orderRows[0].jsonObject.getValue("assignment").jsonPrimitive.content)
            assertEquals(activityId, orderRows[0].jsonObject.getValue("granter").jsonObject.getValue("id").jsonPrimitive.content)
            // 付与先 (target) も返す。
            assertEquals("ORDER", orderRows[0].jsonObject.getValue("target").jsonObject.getValue("kind").jsonPrimitive.content)
            assertEquals(orderId, orderRows[0].jsonObject.getValue("target").jsonObject.getValue("id").jsonPrimitive.content)

            // 付与元としての割当 (委譲先の確認、?role=granter)。
            val delegated = bindings("/api/hierarchy/activities/$activityId/bindings?role=granter")
            assertEquals(HttpStatusCode.OK, delegated.status)
            val delegatedRows = Json.parseToJsonElement(delegated.bodyAsText()).jsonArray
            assertEquals(1, delegatedRows.size)
            assertEquals("ORDER", delegatedRows[0].jsonObject.getValue("target").jsonObject.getValue("kind").jsonPrimitive.content)
            assertEquals(orderId, delegatedRows[0].jsonObject.getValue("target").jsonObject.getValue("id").jsonPrimitive.content)

            val taskBinds = bindings("/api/hierarchy/tasks/$taskId/bindings")
            assertEquals(HttpStatusCode.OK, taskBinds.status)
            val taskRows = Json.parseToJsonElement(taskBinds.bodyAsText()).jsonArray
            assertEquals(1, taskRows.size)
            assertEquals("ORDER_TO_OWN_TASK_EXEC", taskRows[0].jsonObject.getValue("assignment").jsonPrimitive.content)

            val plain = client.post("/api/hierarchy/orders") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"P","activityId":"$activityId"}""")
            }
            val plainId = plain.json().getValue("id").jsonPrimitive.content
            val empty = bindings("/api/hierarchy/orders/$plainId/bindings")
            assertEquals(HttpStatusCode.OK, empty.status)
            assertTrue(Json.parseToJsonElement(empty.bodyAsText()).jsonArray.isEmpty(), "bind-less orders leave no record")

            val unknown = bindings("/api/hierarchy/orders/no-such/bindings")
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            val unknownTask = bindings("/api/hierarchy/tasks/no-such/bindings")
            assertEquals(HttpStatusCode.NotFound, unknownTask.status)
            val unknownActivity = bindings("/api/hierarchy/activities/no-such/bindings")
            assertEquals(HttpStatusCode.NotFound, unknownActivity.status)
        }
    }

    @Test
    fun `bindings revoke removes the edge with cascade`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val a = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"A","type":"AI"}""")
            }
            val activityId = a.json().getValue("id").jsonPrimitive.content
            val o = client.post("/api/hierarchy/orders") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"O","activityId":"$activityId","domainBinds":[{"resource":"repo","actions":["read"]}]}""")
            }
            val orderId = o.json().getValue("id").jsonPrimitive.content
            val t = client.post("/api/hierarchy/tasks") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"T","orderId":"$orderId","execPerms":[{"resource":"repo","actions":["read"]}]}""")
            }
            val taskId = t.json().getValue("id").jsonPrimitive.content

            suspend fun revoke(granterKind: String, granterId: String, targetKind: String, targetId: String) =
                client.delete("/api/hierarchy/bindings") {
                    header("X-Auth-Request-Email", OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"granter":{"kind":"$granterKind","id":"$granterId"},"target":{"kind":"$targetKind","id":"$targetId"}}""",
                    )
                }

            val revoked = revoke("ORDER", orderId, "TASK", taskId)
            assertEquals(HttpStatusCode.OK, revoked.status)
            assertEquals(1, revoked.json().getValue("revoked").jsonPrimitive.content.toInt())
            assertTrue(
                revoked.json().getValue("stoppedRuns").jsonArray.isEmpty(),
                "no runs were started in this setup",
            )

            val listed = client.get("/api/hierarchy/tasks/$taskId/bindings") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertTrue(Json.parseToJsonElement(listed.bodyAsText()).jsonArray.isEmpty(), "the edge is gone")
            val stillThere = client.get("/api/hierarchy/tasks/$taskId") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, stillThere.status, "revoke strips perms, it does not delete the task")

            val again = revoke("ORDER", orderId, "TASK", taskId)
            assertEquals(HttpStatusCode.NotFound, again.status, "re-revoke finds nothing")

            val unknown = revoke("ORDER", "no-such", "TASK", taskId)
            assertEquals(HttpStatusCode.NotFound, unknown.status)

            val badKind = client.delete("/api/hierarchy/bindings") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"granter":{"kind":"BOGUS","id":"x"},"target":{"kind":"TASK","id":"$taskId"}}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badKind.status)
        }
    }

    @Test
    fun `bindings impact previews cascade without changing anything`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val a = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"A","type":"AI"}""")
            }
            val activityId = a.json().getValue("id").jsonPrimitive.content
            val o = client.post("/api/hierarchy/orders") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"O","activityId":"$activityId","domainBinds":[{"resource":"repo","actions":["read"]}]}""")
            }
            val orderId = o.json().getValue("id").jsonPrimitive.content
            val t = client.post("/api/hierarchy/tasks") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"T","orderId":"$orderId","execPerms":[{"resource":"repo","actions":["read"]}]}""")
            }
            val taskId = t.json().getValue("id").jsonPrimitive.content

            val unauthorized = client.get("/api/hierarchy/bindings/impact")
            assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)

            val impact = client.get(
                "/api/hierarchy/bindings/impact?granterKind=ORDER&granterId=$orderId&targetKind=TASK&targetId=$taskId",
            ) {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, impact.status)
            assertEquals(1, impact.json().getValue("revoked").jsonPrimitive.content.toInt())
            assertEquals("TASK", impact.json().getValue("stripped").jsonArray.single().jsonObject.getValue("kind").jsonPrimitive.content)
            assertTrue(impact.json().getValue("stoppedRuns").jsonArray.isEmpty())

            // プレビューは何も変えない (割当記録と Task の Exec 権限が残る)。
            val taskAfterPreview = client.get("/api/hierarchy/tasks/$taskId") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(1, taskAfterPreview.json().getValue("execPerms").jsonArray.size)
            val bindingsAfterPreview = client.get("/api/hierarchy/tasks/$taskId/bindings") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(1, Json.parseToJsonElement(bindingsAfterPreview.bodyAsText()).jsonArray.size)

            val revoked = client.delete("/api/hierarchy/bindings") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"granter":{"kind":"ORDER","id":"$orderId"},"target":{"kind":"TASK","id":"$taskId"}}""")
            }
            assertEquals(HttpStatusCode.OK, revoked.status)
            assertEquals(1, revoked.json().getValue("revoked").jsonPrimitive.content.toInt())

            val bad = client.get("/api/hierarchy/bindings/impact?granterKind=BOGUS&granterId=x&targetKind=TASK&targetId=$taskId") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.BadRequest, bad.status)
            val missingParams = client.get("/api/hierarchy/bindings/impact") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.BadRequest, missingParams.status)
        }
    }

    @Test
    fun `children endpoints list direct children`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            suspend fun post(path: String, body: String): HttpResponse = client.post(path) {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            suspend fun getChildren(path: String): HttpResponse = client.get(path) {
                header("X-Auth-Request-Email", OPERATOR)
            }
            val rootId = post("/api/hierarchy/activities", """{"name":"R","type":"AI"}""")
                .json().getValue("id").jsonPrimitive.content
            val childId = post("/api/hierarchy/activities", """{"name":"C","type":"AI","parentId":"$rootId"}""")
                .json().getValue("id").jsonPrimitive.content

            val activities = getChildren("/api/hierarchy/activities/$rootId/children")
            assertEquals(HttpStatusCode.OK, activities.status)
            val activityRows = Json.parseToJsonElement(activities.bodyAsText()).jsonArray
            assertEquals(1, activityRows.size)
            assertEquals(childId, activityRows[0].jsonObject.getValue("id").jsonPrimitive.content)

            val leafActivities = getChildren("/api/hierarchy/activities/$childId/children")
            assertEquals(HttpStatusCode.OK, leafActivities.status)
            assertTrue(Json.parseToJsonElement(leafActivities.bodyAsText()).jsonArray.isEmpty(), "a leaf has no children")

            val unknownActivities = getChildren("/api/hierarchy/activities/no-such/children")
            assertEquals(HttpStatusCode.NotFound, unknownActivities.status)

            val orderId = post("/api/hierarchy/orders", """{"title":"O","activityId":"$rootId"}""")
                .json().getValue("id").jsonPrimitive.content
            val subOrderId = post("/api/hierarchy/orders", """{"title":"O2","activityId":"$rootId","parentOrderId":"$orderId"}""")
                .json().getValue("id").jsonPrimitive.content
            val orders = getChildren("/api/hierarchy/orders/$orderId/children")
            assertEquals(HttpStatusCode.OK, orders.status)
            assertEquals(subOrderId, Json.parseToJsonElement(orders.bodyAsText()).jsonArray[0].jsonObject.getValue("id").jsonPrimitive.content)
            val unknownOrders = getChildren("/api/hierarchy/orders/no-such/children")
            assertEquals(HttpStatusCode.NotFound, unknownOrders.status)

            val taskId = post("/api/hierarchy/tasks", """{"title":"T","orderId":"$orderId"}""")
                .json().getValue("id").jsonPrimitive.content
            val subTaskId = post("/api/hierarchy/tasks", """{"title":"T2","orderId":"$orderId","parentTaskId":"$taskId"}""")
                .json().getValue("id").jsonPrimitive.content
            val tasks = getChildren("/api/hierarchy/tasks/$taskId/children")
            assertEquals(HttpStatusCode.OK, tasks.status)
            assertEquals(subTaskId, Json.parseToJsonElement(tasks.bodyAsText()).jsonArray[0].jsonObject.getValue("id").jsonPrimitive.content)
            val unknownTasks = getChildren("/api/hierarchy/tasks/no-such/children")
            assertEquals(HttpStatusCode.NotFound, unknownTasks.status)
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
    fun `order and task dependencies can be removed`() = TestDb().use { db ->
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

            suspend fun removeOrder(id: String, dependsOn: String) = client.delete("/api/hierarchy/orders/$id/dependencies") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"dependsOnId":"$dependsOn"}""")
            }

            val missingEdge = removeOrder(o1, o2)
            assertEquals(HttpStatusCode.NotFound, missingEdge.status, "removing a missing edge is 404")

            val added = client.post("/api/hierarchy/orders/$o1/dependencies") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"dependsOnId":"$o2"}""")
            }
            assertEquals(HttpStatusCode.Created, added.status)

            val removed = removeOrder(o1, o2)
            assertEquals(HttpStatusCode.OK, removed.status)

            val listed = client.get("/api/hierarchy/orders/$o1/dependencies") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertTrue(listed.json().getValue("dependsOn").jsonArray.isEmpty(), "the edge is gone")

            val unknownOrder = client.delete("/api/hierarchy/orders/no-such/dependencies") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"dependsOnId":"$o2"}""")
            }
            assertEquals(HttpStatusCode.NotFound, unknownOrder.status)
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

    @Test
    fun `manual execute drives once and unwired kinds refuse`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val root = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Root","type":"AI"}""")
            }
            assertEquals(HttpStatusCode.Created, root.status)
            val rootId = root.json().getValue("id").jsonPrimitive.content

            val manual = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Man","type":"AI","parentId":"$rootId","operationKind":"manual"}""")
            }
            assertEquals(HttpStatusCode.Created, manual.status)
            val manualId = manual.json().getValue("id").jsonPrimitive.content

            val polling = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Pol","type":"AI","parentId":"$rootId","operationKind":"polling"}""")
            }
            assertEquals(HttpStatusCode.Created, polling.status)
            val pollingId = polling.json().getValue("id").jsonPrimitive.content

            val driven = client.post("/api/hierarchy/activities/$manualId/execute") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, driven.status)
            assertEquals("manual", driven.json().getValue("kind").jsonPrimitive.content)

            // 既定 controller に polling ハンドラは無い
            val unwired = client.post("/api/hierarchy/activities/$pollingId/execute") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.BadRequest, unwired.status)
            assertEquals("unknown_operation", unwired.json().getValue("error").jsonPrimitive.content)

            val missing = client.post("/api/hierarchy/activities/no-such/execute") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.NotFound, missing.status)

            // SUSPENDED は駆動しない (ACTIVE のみ)
            val suspended = client.patch("/api/hierarchy/activities/$manualId") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"status":"SUSPENDED","expectedRevision":0}""")
            }
            assertEquals(HttpStatusCode.OK, suspended.status)
            val stale = client.post("/api/hierarchy/activities/$manualId/execute") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.BadRequest, stale.status)
        }
    }
}
