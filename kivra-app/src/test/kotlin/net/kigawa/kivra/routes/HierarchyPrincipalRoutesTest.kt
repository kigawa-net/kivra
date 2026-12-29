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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.resolveTaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.GrantService
import net.kigawa.kivra.core.hierarchy.InMemoryBindingStore
import net.kigawa.kivra.core.hierarchy.PermissionManager
import net.kigawa.kivra.core.hierarchy.RevocationService
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbArtifactStore
import net.kigawa.kivra.db.DbHierarchyPrincipalStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.DbTaskRunStore
import net.kigawa.kivra.db.TestDb

private val principalIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val OPERATOR = "operator@example.com"

/**
 * The caller identity binding API (V86): bind / list / unbind of which authenticated principal may act
 * as which hierarchy entity. The comms routes enforce the message sender and the modification approver
 * from these rows (see HierarchyCommsRoutesTest).
 */
class HierarchyPrincipalRoutesTest {
    private val clock: Clock = Clock.systemUTC()

    private fun ApplicationTestBuilder.setUp(db: TestDb): DbHierarchyPrincipalStore {
        val activities = DbActivityStore(db.database, clock)
        val orders = DbOrderStore(db.database, clock)
        val tasks = DbTaskStore(db.database, clock)
        val principals = DbHierarchyPrincipalStore(db.database, clock)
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
                    principalIdentity,
                    principals,
                    permissions = PermissionManager(InMemoryBindingStore()),
                    revocations = RevocationService(PermissionManager(InMemoryBindingStore()), activities, orders, tasks),
                    grants = GrantService(activities, orders, tasks, InMemoryBindingStore()),
                    taskRuns = TaskRunManager(tasks, DbTaskRunStore(db.database, clock), DbArtifactStore(db.database)),
                )
            }
        }
        activities.put(
            Activity(
                id = ActivityId("root"), parentId = null, type = ActivityType.AI, name = "root", description = "",
                operation = OperationDefinition(kind = "noop"),
                domainBindPerms = emptySet(), scopedBindPerms = emptySet(), revision = 0, status = ActivityStatus.ACTIVE,
            ),
        )
        return principals
    }

    private suspend fun HttpResponse.jsonArray() = Json.parseToJsonElement(bodyAsText()).jsonArray

    private suspend fun HttpResponse.jsonObject() = Json.parseToJsonElement(bodyAsText()).jsonObject

    @Test
    fun `bind list and unbind round trip idempotently`() = TestDb().use { db ->
        testApplication {
            val principals = setUp(db)

            val bound = client.post("/api/hierarchy/principals") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"entityKind":"ACTIVITY","entityId":"root","principal":"$OPERATOR"}""")
            }
            assertEquals(HttpStatusCode.Created, bound.status)
            assertEquals(OPERATOR, bound.jsonObject().getValue("principal").jsonPrimitive.content)

            // Idempotent: a re-bind of the same pair stays 201 and does not duplicate.
            val rebound = client.post("/api/hierarchy/principals") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"entityKind":"ACTIVITY","entityId":"root","principal":"$OPERATOR"}""")
            }
            assertEquals(HttpStatusCode.Created, rebound.status)

            val byEntity = client.get("/api/hierarchy/principals?entityKind=ACTIVITY&entityId=root") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, byEntity.status)
            assertEquals(1, byEntity.jsonArray().size)

            val byPrincipal = client.get("/api/hierarchy/principals?principal=$OPERATOR") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, byPrincipal.status)
            val rows = byPrincipal.jsonArray()
            assertEquals(1, rows.size)
            assertEquals("root", rows[0].jsonObject.getValue("entityId").jsonPrimitive.content)

            val unbound = client.delete("/api/hierarchy/principals?entityKind=ACTIVITY&entityId=root&principal=$OPERATOR") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, unbound.status)
            assertTrue(principals.principalsOf(net.kigawa.kivra.core.hierarchy.EntityRef.Activity(ActivityId("root"))).isEmpty())

            val unboundAgain = client.delete("/api/hierarchy/principals?entityKind=ACTIVITY&entityId=root&principal=$OPERATOR") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, unboundAgain.status, "unbind is idempotent")
        }
    }

    @Test
    fun `bind validates the principal shape and the entity existence`() = TestDb().use { db ->
        testApplication {
            setUp(db)

            // A control character is not a usable principal (the same rule as the Task API auth).
            val controlChar = client.post("/api/hierarchy/principals") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{\"entityKind\":\"ACTIVITY\",\"entityId\":\"root\",\"principal\":\"a\\u0000b\"}")
            }
            assertEquals(HttpStatusCode.BadRequest, controlChar.status)

            // No binding to an entity that does not exist: it would be silently unusable.
            val unknownEntity = client.post("/api/hierarchy/principals") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"entityKind":"ACTIVITY","entityId":"no-such","principal":"$OPERATOR"}""")
            }
            assertEquals(HttpStatusCode.NotFound, unknownEntity.status)

            val unknownKind = client.post("/api/hierarchy/principals") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"entityKind":"WORKER","entityId":"root","principal":"$OPERATOR"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, unknownKind.status)

            val missingQuery = client.get("/api/hierarchy/principals") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.BadRequest, missingQuery.status)

            val missingDeleteParam = client.delete("/api/hierarchy/principals?entityKind=ACTIVITY&entityId=root") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.BadRequest, missingDeleteParam.status)
        }
    }

    @Test
    fun `unauthenticated calls are refused`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val unbound = client.post("/api/hierarchy/principals") {
                contentType(ContentType.Application.Json)
                setBody("""{"entityKind":"ACTIVITY","entityId":"root","principal":"$OPERATOR"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, unbound.status)

            val listed = client.get("/api/hierarchy/principals?principal=$OPERATOR")
            assertEquals(HttpStatusCode.Unauthorized, listed.status)
        }
    }
}
