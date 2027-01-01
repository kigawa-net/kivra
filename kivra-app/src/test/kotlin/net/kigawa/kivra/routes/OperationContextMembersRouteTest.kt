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
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.AssigneeAccess
import net.kigawa.kivra.auth.AssigneeLookup
import net.kigawa.kivra.auth.PermissionMode
import net.kigawa.kivra.auth.PermissionService
import net.kigawa.kivra.auth.Role
import net.kigawa.kivra.auth.RolesDefault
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
import net.kigawa.kivra.db.AssigneeResult
import net.kigawa.kivra.db.AssigneeRole
import net.kigawa.kivra.db.SelfDevAssigneeRepository
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.hierarchy.InMemoryOperationAuditStore
import net.kigawa.kivra.hierarchy.InMemoryOperationModeGrantStore
import net.kigawa.kivra.hierarchy.InMemoryUserActivityMemberStore

private val membersIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val OPERATOR = "operator@example.com"
private const val VIEWER = "viewer@example.com"
private const val ISSUER = "https://user.kigawa.net/realms/kigawa-net"
private const val SUB = "8f14e45f-ea9d-4c1f-b6a3-2a7b0f5e9d01"

/** ENFORCE: [OPERATOR] is ADMIN (ASSIGNEE_MANAGE), [VIEWER] is VIEWER (no management). */
private fun membersGuard(): PermissionGuard = PermissionGuard(
    PermissionService(
        mode = PermissionMode.ENFORCE,
        default = RolesDefault.NONE,
        aiPrincipal = null,
        rootApprover = null,
        assignees = object : AssigneeLookup {
            override fun accessOf(ownerKey: String): AssigneeAccess? = when (ownerKey) {
                OPERATOR -> AssigneeAccess(Role.ADMIN, active = true, assigneeId = "assignee-admin")
                VIEWER -> AssigneeAccess(Role.VIEWER, active = true, assigneeId = "assignee-viewer")
                else -> null
            }
        },
    ),
)

/**
 * 対応付け API (`POST/DELETE /api/operation-context/activities/{id}/members` と候補一覧) の主体解決。
 * sub 単体の入力は設定済み OIDC issuer から owner key を組み立て (担当の紐付けと同じ規約)、owner key はそのまま使う。
 * 候補一覧の memberRef は担当の紐付けから owner key に戻して使う。組み立てられないときは 503 (fail closed)。
 */
class OperationContextMembersRouteTest {
    private val activities = InMemoryActivityStore()
    private val members = InMemoryUserActivityMemberStore()
    private var adminToken = ""
    private var viewerToken = ""

    private fun privilegedHeaders(principal: String, token: String): Array<Pair<String, String>> = arrayOf(
        "X-Auth-Request-Email" to principal,
        "X-Kivra-Operation-Mode" to "privileged",
        "X-Kivra-Privileged-Token" to token,
    )

    private fun ApplicationTestBuilder.setUp(oidcIssuer: String?, assignees: SelfDevAssigneeRepository? = null) {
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
                configureOperationContextRoutes(operations, membersIdentity, membersGuard(), oidcIssuer = oidcIssuer, assignees = assignees)
            }
        }
        activities.put(
            Activity(
                id = ActivityId("u1"), parentId = null, type = ActivityType.USER, name = "u1", description = "",
                operation = OperationDefinition(kind = "noop"),
                domainBindPerms = emptySet(), scopedBindPerms = emptySet(), revision = 0, status = ActivityStatus.ACTIVE,
            ),
        )
        // 対応付け管理は特権モードのみ。テストは認可済み利用者の短期トークンを使う。
        adminToken = operations.issuePrivileged(OPERATOR).token
        viewerToken = operations.issuePrivileged(VIEWER).token
    }

    private suspend fun HttpResponse.jsonArray() = Json.parseToJsonElement(bodyAsText()).jsonArray

    private suspend fun HttpResponse.memberRefs(): List<String> =
        jsonArray().map { it.jsonObject.getValue("memberRef").jsonPrimitive.content }

    @Test
    fun `a keycloak sub is resolved to its owner key through the configured issuer`() = testApplication {
        setUp(ISSUER)
        val privileged = privilegedHeaders(OPERATOR, adminToken)
        val added = client.post("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"sub":"$SUB"}""")
        }
        assertEquals(HttpStatusCode.Created, added.status)

        val listed = client.get("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertEquals(HttpStatusCode.OK, listed.status)
        val ownerKey = oidcOwnerKey(ISSUER, SUB)!!
        assertEquals(listOf(SelfDevAssigneeRepository.memberRef(ownerKey)), listed.memberRefs())

        // The full owner key is accepted as it is (same member).
        val byOwnerKey = client.post("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"principal":"$ownerKey"}""")
        }
        assertEquals(HttpStatusCode.Created, byOwnerKey.status)
        val listedAgain = client.get("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertEquals(1, listedAgain.memberRefs().size, "the sub and its owner key are the same member")

        // Delete by sub resolves the same owner key.
        val removed = client.delete("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"sub":"$SUB"}""")
        }
        assertEquals(HttpStatusCode.NoContent, removed.status)
        val empty = client.get("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertTrue(empty.memberRefs().isEmpty())
    }

    @Test
    fun `a sub without a configured issuer is refused fail closed`() = testApplication {
        setUp(oidcIssuer = null)
        val privileged = privilegedHeaders(OPERATOR, adminToken)
        val refused = client.post("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"sub":"$SUB"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
        val ownerKey = oidcOwnerKey(ISSUER, SUB)!!
        val listed = client.get("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertTrue(listed.memberRefs().isEmpty(), "nothing is guessed or bound")

        // The owner key itself still works without the issuer (it carries the issuer length and value).
        val byOwnerKey = client.post("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"principal":"$ownerKey"}""")
        }
        assertEquals(HttpStatusCode.Created, byOwnerKey.status)
    }

    @Test
    fun `a candidate is chosen by memberRef from the assignee-bound people`() = TestDb().use { db ->
        val repo = SelfDevAssigneeRepository(db.database)
        val personKey = oidcOwnerKey(ISSUER, SUB)!!
        val assignee = assertIs<AssigneeResult.Moved<net.kigawa.kivra.db.Assignee>>(repo.create("花子", AssigneeRole.OPERATOR, OPERATOR)).value
        assertIs<AssigneeResult.Moved<*>>(repo.bindMember(assignee.assigneeId, personKey, OPERATOR))
        val personRef = SelfDevAssigneeRepository.memberRef(personKey)

        testApplication {
            setUp(ISSUER, assignees = repo)
            val privileged = privilegedHeaders(OPERATOR, adminToken)
            val viewerPrivileged = privilegedHeaders(VIEWER, viewerToken)

            val candidates = client.get("/api/operation-context/member-candidates") {
                privileged.forEach { (k, v) -> header(k, v) }
            }
            assertEquals(HttpStatusCode.OK, candidates.status)
            val rows = candidates.jsonArray().map { it.jsonObject }
            // 要求している本人の候補が常に含まれる (担当に紐付いていなくても「自分」として選べる)。
            val selfRow = rows.single { it.getValue("self").jsonPrimitive.content == "true" }
            assertEquals(SelfDevAssigneeRepository.memberRef(OPERATOR), selfRow.getValue("memberRef").jsonPrimitive.content)
            assertEquals("自分", selfRow.getValue("displayName").jsonPrimitive.content)
            // 担当に紐付く認証ユーザーも従来どおり候補に出る。
            val personRow = rows.single { it.getValue("memberRef").jsonPrimitive.content == personRef }
            assertEquals("花子", personRow.getValue("displayName").jsonPrimitive.content)
            assertEquals("OPERATOR", personRow.getValue("role").jsonPrimitive.content)
            assertEquals("ACTIVE", personRow.getValue("state").jsonPrimitive.content)
            assertEquals("false", personRow.getValue("self").jsonPrimitive.content)
            assertTrue(!candidates.bodyAsText().contains(personKey), "the owner key is never returned")
            assertTrue(!candidates.bodyAsText().contains(OPERATOR), "the principal is never returned")

            // Add and remove through the memberRef.
            val added = client.post("/api/operation-context/activities/u1/members") {
                privileged.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody("""{"memberRef":"$personRef"}""")
            }
            assertEquals(HttpStatusCode.Created, added.status)
            val listed = client.get("/api/operation-context/activities/u1/members") {
                privileged.forEach { (k, v) -> header(k, v) }
            }
            assertEquals(listOf(personRef), listed.memberRefs())

            val removed = client.delete("/api/operation-context/activities/u1/members") {
                privileged.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody("""{"memberRef":"$personRef"}""")
            }
            assertEquals(HttpStatusCode.NoContent, removed.status)

            // A viewer cannot list candidates; an unknown ref or both fields is 400.
            val forbidden = client.get("/api/operation-context/member-candidates") {
                viewerPrivileged.forEach { (k, v) -> header(k, v) }
            }
            assertEquals(HttpStatusCode.Forbidden, forbidden.status)
            val unknownRef = client.post("/api/operation-context/activities/u1/members") {
                privileged.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody("""{"memberRef":"0000000000000000"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, unknownRef.status)
            val both = client.post("/api/operation-context/activities/u1/members") {
                privileged.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"$SUB","memberRef":"$personRef"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, both.status)
        }
    }

    @Test
    fun `memberRef without the assignee store is refused fail closed`() = testApplication {
        setUp(ISSUER, assignees = null)
        val privileged = privilegedHeaders(OPERATOR, adminToken)
        val refused = client.post("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"memberRef":"0000000000000000"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
        // 自分自身の memberRef はストア無しでも自分に解決できる (自分を対応付ける導線)。
        val selfRef = SelfDevAssigneeRepository.memberRef(OPERATOR)
        val selfAdded = client.post("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"memberRef":"$selfRef"}""")
        }
        assertEquals(HttpStatusCode.Created, selfAdded.status)
        val listed = client.get("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertEquals(listOf(selfRef), listed.memberRefs())
    }

    @Test
    fun `invalid input and an unknown activity are refused`() = testApplication {
        setUp(ISSUER)
        val privileged = privilegedHeaders(OPERATOR, adminToken)
        val badShape = client.post("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"sub":"bad sub with spaces"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badShape.status)
        val blank = client.post("/api/operation-context/activities/u1/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"sub":""}""")
        }
        assertEquals(HttpStatusCode.BadRequest, blank.status)
        val unknown = client.post("/api/operation-context/activities/no-such/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"sub":"$SUB"}""")
        }
        assertEquals(HttpStatusCode.NotFound, unknown.status)
        val unauthenticated = client.post("/api/operation-context/activities/u1/members") {
            contentType(ContentType.Application.Json)
            setBody("""{"sub":"$SUB"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthenticated.status)
    }
}
