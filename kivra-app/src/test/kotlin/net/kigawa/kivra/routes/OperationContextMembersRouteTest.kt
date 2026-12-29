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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.oidcOwnerKey
import net.kigawa.kivra.auth.resolveTaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.InMemoryActivityStore
import net.kigawa.kivra.core.hierarchy.InMemoryOrderStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskStore
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.db.SelfDevAssigneeRepository
import net.kigawa.kivra.hierarchy.InMemoryOperationAuditStore
import net.kigawa.kivra.hierarchy.InMemoryOperationModeGrantStore
import net.kigawa.kivra.hierarchy.InMemoryUserActivityMemberStore

private val membersIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val OPERATOR = "operator@example.com"
private const val ISSUER = "https://user.kigawa.net/realms/kigawa-net"
private const val SUB = "8f14e45f-ea9d-4c1f-b6a3-2a7b0f5e9d01"

/**
 * 対応付け API (`POST/DELETE /api/operation-context/activities/{id}/members`) の主体解決。
 * sub 単体の入力は設定済み OIDC issuer から owner key を組み立て (担当の紐付けと同じ規約)、owner key はそのまま使う。
 * issuer 未設定で sub だけでは組み立てられないときは 503 (fail closed)。
 */
class OperationContextMembersRouteTest {
    private val activities = InMemoryActivityStore()
    private val members = InMemoryUserActivityMemberStore()

    private fun ApplicationTestBuilder.setUp(oidcIssuer: String?) {
        val operations = OperationContextService(
            activities,
            InMemoryOrderStore(),
            InMemoryTaskStore(),
            members,
            InMemoryOperationModeGrantStore(),
            InMemoryOperationAuditStore(),
        )
        application {
            install(ContentNegotiation) { json() }
            routing {
                configureOperationContextRoutes(operations, membersIdentity, oidcIssuer = oidcIssuer)
            }
        }
        activities.put(
            Activity(
                id = ActivityId("u1"), parentId = null, type = ActivityType.USER, name = "u1", description = "",
                operation = OperationDefinition(kind = "noop"),
                domainBindPerms = emptySet(), scopedBindPerms = emptySet(), revision = 0, status = ActivityStatus.ACTIVE,
            ),
        )
    }

    private suspend fun HttpResponse.jsonArray() = Json.parseToJsonElement(bodyAsText()).jsonArray

    private suspend fun HttpResponse.memberRefs(): List<String> =
        jsonArray().map { it.jsonObject.getValue("memberRef").jsonPrimitive.content }

    @Test
    fun `a keycloak sub is resolved to its owner key through the configured issuer`() = testApplication {
            setUp(ISSUER)
            val added = client.post("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"$SUB"}""")
            }
            assertEquals(HttpStatusCode.Created, added.status)

            val listed = client.get("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, listed.status)
            val ownerKey = oidcOwnerKey(ISSUER, SUB)!!
            assertEquals(listOf(SelfDevAssigneeRepository.memberRef(ownerKey)), listed.memberRefs())

            // The full owner key is accepted as it is (same member).
            val byOwnerKey = client.post("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"$ownerKey"}""")
            }
            assertEquals(HttpStatusCode.Created, byOwnerKey.status)
            val listedAgain = client.get("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(1, listedAgain.memberRefs().size, "the sub and its owner key are the same member")

            // Delete by sub resolves the same owner key.
            val removed = client.delete("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"$SUB"}""")
            }
            assertEquals(HttpStatusCode.NoContent, removed.status)
            val empty = client.get("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertTrue(empty.memberRefs().isEmpty())
        }

    @Test
    fun `a sub without a configured issuer is refused fail closed`() = testApplication {
            setUp(oidcIssuer = null)
            val refused = client.post("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"$SUB"}""")
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
            val ownerKey = oidcOwnerKey(ISSUER, SUB)!!
            val listed = client.get("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertTrue(listed.memberRefs().isEmpty(), "nothing is guessed or bound")

            // The owner key itself still works without the issuer (it carries the issuer length and value).
            val byOwnerKey = client.post("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"$ownerKey"}""")
            }
            assertEquals(HttpStatusCode.Created, byOwnerKey.status)
        }

    @Test
    fun `invalid input and an unknown activity are refused`() = testApplication {
            setUp(ISSUER)
            val badShape = client.post("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"bad sub with spaces"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badShape.status)
            val blank = client.post("/api/operation-context/activities/u1/members") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"principal":""}""")
            }
            assertEquals(HttpStatusCode.BadRequest, blank.status)
            val unknown = client.post("/api/operation-context/activities/no-such/members") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"$SUB"}""")
            }
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            val unauthenticated = client.post("/api/operation-context/activities/u1/members") {
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"$SUB"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, unauthenticated.status)
        }
}
