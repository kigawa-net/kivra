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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.resolveTaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.BudgetManager
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbHierarchyBudgetAllocationStore
import net.kigawa.kivra.db.DbHierarchyBudgetRequestStore
import net.kigawa.kivra.db.DbHierarchyBudgetReservationStore
import net.kigawa.kivra.db.DbHierarchyBudgetRevisionStore
import net.kigawa.kivra.db.DbHierarchyBudgetStore
import net.kigawa.kivra.db.DbHierarchyCostEntryStore
import net.kigawa.kivra.db.TestDb

private val budgetIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val BUDGET_OPERATOR = "operator@example.com"

/** P3 S3: 予算 REST の往復。作成→割当→予約→精算→申請→決定の全工程を通す。 */
class HierarchyBudgetRoutesTest {
    private val clock: Clock = Clock.systemUTC()

    private fun ApplicationTestBuilder.setUp(db: TestDb) {
        val activities = DbActivityStore(db.database, clock)
        application {
            install(ContentNegotiation) { json() }
            routing {
                configureHierarchyBudgetRoutes(
                    BudgetManager(
                        activities,
                        DbHierarchyBudgetStore(db.database, clock),
                        DbHierarchyBudgetAllocationStore(db.database, clock),
                        DbHierarchyBudgetReservationStore(db.database, clock),
                        DbHierarchyCostEntryStore(db.database, clock),
                        DbHierarchyBudgetRequestStore(db.database, clock),
                        DbHierarchyBudgetRevisionStore(db.database, clock),
                    ),
                    budgetIdentity,
                )
            }
        }
        activities.put(
            Activity(
                id = ActivityId("root"), parentId = null, type = ActivityType.SYSTEM, name = "root", description = "",
                operation = OperationDefinition(kind = "noop"),
                domainBindPerms = emptySet(), scopedBindPerms = emptySet(), revision = 0, status = ActivityStatus.ACTIVE,
            ),
        )
        activities.put(
            Activity(
                id = ActivityId("child"), parentId = ActivityId("root"), type = ActivityType.AI, name = "child", description = "",
                operation = OperationDefinition(kind = "noop"),
                domainBindPerms = emptySet(), scopedBindPerms = emptySet(), revision = 0, status = ActivityStatus.ACTIVE,
            ),
        )
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpResponse.jsonArray() = Json.parseToJsonElement(bodyAsText()).jsonArray

    @Test
    fun `budget lifecycle runs end to end`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            // 作成。
            val created = client.post("/api/hierarchy/activities/root/budgets") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"limitMinor":6000,"currency":"JPY","period":"MONTHLY","policy":["HARD_LIMIT","NOTIFY"]}""")
            }
            assertEquals(HttpStatusCode.OK, created.status)
            val budgetId = created.json().getValue("id").jsonPrimitive.content

            // 割当。
            val allocated = client.post("/api/hierarchy/activities/root/allocations") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"childId":"child","amountMinor":3200,"currency":"JPY","period":"MONTHLY"}""")
            }
            assertEquals(HttpStatusCode.OK, allocated.status)
            assertEquals(1, allocated.jsonArray().size)

            // 上限超過の割当は拒否。
            val over = client.post("/api/hierarchy/activities/root/allocations") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"childId":"child","amountMinor":2801,"currency":"JPY","period":"MONTHLY"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, over.status)

            // 予約→精算。
            val reserved = client.post("/api/hierarchy/activities/root/reservations") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"executorKind":"ORDER","executorId":"${"0".repeat(36)}","estimatedMinor":120,"currency":"JPY","expiresAt":"2027-01-01T00:00:00Z"}""",
                )
            }
            assertEquals(HttpStatusCode.OK, reserved.status)
            val reservationId = reserved.jsonArray().single().jsonObject.getValue("id").jsonPrimitive.content
            val settled = client.post("/api/hierarchy/reservations/$reservationId/settle") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"actualMinor":100}""")
            }
            assertEquals(HttpStatusCode.OK, settled.status)

            // コスト一覧。
            val costs = client.get("/api/hierarchy/activities/root/costs") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, costs.status)
            assertEquals(100, costs.jsonArray().single().jsonObject.getValue("amountMinor").jsonPrimitive.int)

            // 申請→決定。承認者は親 (root の自己承認)。
            val requested = client.post("/api/hierarchy/activities/root/budget-requests") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"budgetId":"$budgetId","amountMinor":500,"currency":"JPY","reason":"need more"}""")
            }
            assertEquals(HttpStatusCode.OK, requested.status)
            val requestId = requested.jsonArray().single().jsonObject.getValue("id").jsonPrimitive.content
            val decided = client.post("/api/hierarchy/budget-requests/$requestId/decide") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverId":"root","approved":true}""")
            }
            assertEquals(HttpStatusCode.OK, decided.status)

            // 上限が上がっている。
            val listed = client.get("/api/hierarchy/activities/root/budgets") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, listed.status)
            assertEquals(6500, listed.jsonArray().single().jsonObject.getValue("limitMinor").jsonPrimitive.int)
        }
    }

    @Test
    fun `order and task costs are aggregated per executor`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/hierarchy/activities/root/budgets") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"limitMinor":6000,"currency":"JPY","period":"MONTHLY","policy":["HARD_LIMIT"]}""")
            }
            assertEquals(HttpStatusCode.OK, created.status)

            suspend fun spend(kind: String, id: String, estimate: Long, actual: Long) {
                val reserved = client.post("/api/hierarchy/activities/root/reservations") {
                    header("X-Auth-Request-Email", BUDGET_OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"executorKind":"$kind","executorId":"$id","estimatedMinor":$estimate,"currency":"JPY","expiresAt":"2027-01-01T00:00:00Z"}""",
                    )
                }
                assertEquals(HttpStatusCode.OK, reserved.status)
                val reservationId = reserved.jsonArray().single().jsonObject.getValue("id").jsonPrimitive.content
                val settled = client.post("/api/hierarchy/reservations/$reservationId/settle") {
                    header("X-Auth-Request-Email", BUDGET_OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody("""{"actualMinor":$actual}""")
                }
                assertEquals(HttpStatusCode.OK, settled.status)
            }
            spend("ORDER", "o1", 1000, 900)
            spend("ORDER", "o1", 500, 700)
            spend("TASK", "t1", 300, 250)

            // Order 単位の集計: 上限は持たず、通貨別の合計だけを返す。
            val order = client.get("/api/hierarchy/orders/o1/costs") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, order.status)
            val orderBody = order.json()
            assertEquals("ORDER", orderBody.getValue("executorKind").jsonPrimitive.content)
            assertEquals("o1", orderBody.getValue("executorId").jsonPrimitive.content)
            val orderTotal = orderBody.getValue("totals").jsonArray.single().jsonObject
            assertEquals("JPY", orderTotal.getValue("currency").jsonPrimitive.content)
            assertEquals(1600, orderTotal.getValue("amountMinor").jsonPrimitive.int)
            assertEquals(2, orderTotal.getValue("entries").jsonPrimitive.int)
            assertEquals(2, orderBody.getValue("costs").jsonArray.size)

            // Task 単位の集計。
            val task = client.get("/api/hierarchy/tasks/t1/costs") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, task.status)
            val taskTotal = task.json().getValue("totals").jsonArray.single().jsonObject
            assertEquals(250, taskTotal.getValue("amountMinor").jsonPrimitive.int)
            assertEquals(1, taskTotal.getValue("entries").jsonPrimitive.int)

            // 記録が無い executor は空の集計 (上限は持たない)。
            val none = client.get("/api/hierarchy/orders/none/costs") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, none.status)
            assertEquals(0, none.json().getValue("totals").jsonArray.size)

            // 未認証は 401。
            val unauth = client.get("/api/hierarchy/orders/o1/costs")
            assertEquals(HttpStatusCode.Unauthorized, unauth.status)
        }
    }

    @Test
    fun `overview aggregates budgets and allocations`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/hierarchy/activities/root/budgets") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"limitMinor":6000,"currency":"JPY","period":"MONTHLY","policy":["HARD_LIMIT"]}""")
            }
            assertEquals(HttpStatusCode.OK, created.status)
            val allocated = client.post("/api/hierarchy/activities/root/allocations") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"childId":"child","amountMinor":3200,"currency":"JPY","period":"MONTHLY"}""")
            }
            assertEquals(HttpStatusCode.OK, allocated.status)

            val overview = client.get("/api/hierarchy/budget-overview") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, overview.status)
            val body = Json.parseToJsonElement(overview.bodyAsText()).jsonObject
            val summaries = body.getValue("summaries").jsonArray
            assertEquals(1, summaries.size)
            val summary = summaries.single().jsonObject
            assertEquals(6000, summary.getValue("limitMinor").jsonPrimitive.int)
            assertEquals(3200, summary.getValue("allocatedMinor").jsonPrimitive.int)
            assertEquals(1, body.getValue("allocations").jsonArray.size)
        }
    }

    @Test
    fun `unknown activity is not found`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val missing = "0".repeat(36)
            val listed = client.get("/api/hierarchy/activities/$missing/budgets") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
            }
            // 一覧は空 (404 ではなく空配列。予算が無いだけ)。
            assertEquals(HttpStatusCode.OK, listed.status)
            assertEquals(0, listed.jsonArray().size)

            val created = client.post("/api/hierarchy/activities/$missing/budgets") {
                header("X-Auth-Request-Email", BUDGET_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"limitMinor":100,"currency":"JPY","period":"MONTHLY","policy":["HARD_LIMIT"]}""")
            }
            assertEquals(HttpStatusCode.NotFound, created.status)
        }
    }
}
