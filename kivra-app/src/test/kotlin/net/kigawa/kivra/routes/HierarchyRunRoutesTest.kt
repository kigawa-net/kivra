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
import net.kigawa.kivra.core.hierarchy.RunStopPort
import net.kigawa.kivra.core.hierarchy.StopConfirm
import net.kigawa.kivra.core.hierarchy.StopDispatch
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.core.hierarchy.TaskRun
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbArtifactStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbTaskRunStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.hierarchy.HierarchyRunStopService

private val runIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val RUN_OPERATOR = "operator@example.com"

class HierarchyRunRoutesTest {
    private val clock: Clock = Clock.systemUTC()

    private fun ApplicationTestBuilder.setUp(db: TestDb, stops: HierarchyRunStopService? = null) {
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
                    runIdentity,
                    permissions = net.kigawa.kivra.core.hierarchy.PermissionManager(
                        net.kigawa.kivra.core.hierarchy.InMemoryBindingStore(),
                    ),
                    revocations = net.kigawa.kivra.core.hierarchy.RevocationService(
                        net.kigawa.kivra.core.hierarchy.PermissionManager(
                            net.kigawa.kivra.core.hierarchy.InMemoryBindingStore(),
                        ),
                        activities, orders, tasks,
                    ),
                    grants = net.kigawa.kivra.core.hierarchy.GrantService(
                        activities, orders, tasks,
                        net.kigawa.kivra.core.hierarchy.InMemoryBindingStore(),
                    ),
                    taskRuns = TaskRunManager(tasks, DbTaskRunStore(db.database, clock), DbArtifactStore(db.database)),
                )
                configureHierarchyRunRoutes(
                    tasks,
                    TaskRunManager(tasks, DbTaskRunStore(db.database, clock), DbArtifactStore(db.database)),
                    runIdentity,
                    stops = stops,
                )
            }
        }
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    @Test
    fun `runs start list finish and artifacts attach list`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val a = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"A","type":"AI"}""")
            }
            val activityId = a.json().getValue("id").jsonPrimitive.content
            val o = client.post("/api/hierarchy/orders") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"O","activityId":"$activityId"}""")
            }
            val orderId = o.json().getValue("id").jsonPrimitive.content
            val t = client.post("/api/hierarchy/tasks") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"T","orderId":"$orderId"}""")
            }
            val taskId = t.json().getValue("id").jsonPrimitive.content

            val started = client.post("/api/hierarchy/tasks/$taskId/runs") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
            }
            assertEquals(HttpStatusCode.Created, started.status)
            val runId = started.json().getValue("id").jsonPrimitive.content

            val listed = client.get("/api/hierarchy/tasks/$taskId/runs") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, listed.status)
            assertEquals(1, Json.parseToJsonElement(listed.bodyAsText()).jsonArray.size)

            val finished = client.post("/api/hierarchy/runs/$runId/finish") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"status":"SUCCEEDED"}""")
            }
            assertEquals(HttpStatusCode.OK, finished.status)
            assertEquals("SUCCEEDED", finished.json().getValue("status").jsonPrimitive.content)

            val again = client.post("/api/hierarchy/runs/$runId/finish") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"status":"FAILED"}""")
            }
            assertEquals(HttpStatusCode.Conflict, again.status, "double finish is refused")

            val attached = client.post("/api/hierarchy/runs/$runId/artifacts") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"report.md"}""")
            }
            assertEquals(HttpStatusCode.Created, attached.status)

            val artifacts = client.get("/api/hierarchy/runs/$runId/artifacts") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, artifacts.status)
            val rows = Json.parseToJsonElement(artifacts.bodyAsText()).jsonArray
            assertEquals(1, rows.size)
            assertEquals("report.md", rows[0].jsonObject.getValue("name").jsonPrimitive.content)
        }
    }

    @Test
    fun `unknown task run and bad input are refused`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val missing = client.post("/api/hierarchy/tasks/no-such/runs") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
            }
            assertEquals(HttpStatusCode.NotFound, missing.status)

            val noRun = client.get("/api/hierarchy/runs/no-such/artifacts") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
            }
            assertEquals(HttpStatusCode.NotFound, noRun.status)

            val unauth = client.get("/api/hierarchy/tasks/no-such/runs")
            assertEquals(HttpStatusCode.Unauthorized, unauth.status)
            assertTrue(true)
        }
    }

    /** 実行者への停止要求の送信を数える (exkes 連携の port の代わり)。 */
    private class CountingStopPort : RunStopPort {
        var dispatches = 0
        override suspend fun requestStop(run: TaskRun): StopDispatch {
            dispatches += 1
            return StopDispatch.Accepted
        }

        override suspend fun confirmStop(run: TaskRun): StopConfirm = StopConfirm.Running
    }

    @Test
    fun `stop request transitions and dispatches through the stop service`() = TestDb().use { db ->
        val port = CountingStopPort()
        val stops = HierarchyRunStopService(
            runs = TaskRunManager(DbTaskStore(db.database, clock), DbTaskRunStore(db.database, clock), DbArtifactStore(db.database)),
            port = port,
            sleep = {},
        )
        testApplication {
            setUp(db, stops)
            val a = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"A","type":"AI"}""")
            }
            val activityId = a.json().getValue("id").jsonPrimitive.content
            val o = client.post("/api/hierarchy/orders") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"O","activityId":"$activityId"}""")
            }
            val orderId = o.json().getValue("id").jsonPrimitive.content
            val t = client.post("/api/hierarchy/tasks") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"T","orderId":"$orderId"}""")
            }
            val taskId = t.json().getValue("id").jsonPrimitive.content
            val started = client.post("/api/hierarchy/tasks/$taskId/runs") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
            }
            val runId = started.json().getValue("id").jsonPrimitive.content

            val stopped = client.post("/api/hierarchy/runs/$runId/stop") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, stopped.status)
            assertEquals("CANCELLING", stopped.json().getValue("status").jsonPrimitive.content)
            assertEquals(1, port.dispatches, "the stop request reaches the executor port")

            // 二度目の停止要求は状態遷移できないので送らない。
            val again = client.post("/api/hierarchy/runs/$runId/stop") {
                header("X-Auth-Request-Email", RUN_OPERATOR)
            }
            assertEquals(HttpStatusCode.Conflict, again.status)
            assertEquals(1, port.dispatches)
        }
    }
}
