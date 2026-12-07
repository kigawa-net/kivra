package net.kigawa.kivra.routes

import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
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
import net.kigawa.kivra.auth.AssigneeAccess
import net.kigawa.kivra.auth.AssigneeLookup
import net.kigawa.kivra.auth.PermissionMode
import net.kigawa.kivra.auth.PermissionService
import net.kigawa.kivra.auth.Role
import net.kigawa.kivra.auth.RolesDefault
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.config.ClaudeAccountOption
import net.kigawa.kivra.db.ClaudeAccountCatalog
import net.kigawa.kivra.db.ClaudeAccountRepository
import net.kigawa.kivra.db.TestDb

class ClaudeAccountRoutesTest {
    private val clock = Clock.systemUTC()
    private val seed = listOf(ClaudeAccountOption("seed-a", "Seed A"))

    private val validBody =
        """{"label":"Demo","federation_rule_id":"fdrl_A","organization_id":"org-a","service_account_id":"svac_A","workspace_id":"wrkspc_A"}"""

    private fun ApplicationTestBuilder.setUp(db: TestDb) {
        val roles = object : AssigneeLookup {
            override fun accessOf(ownerKey: String): AssigneeAccess? = when (ownerKey) {
                "operator" -> AssigneeAccess(Role.ADMIN, true)
                "viewer" -> AssigneeAccess(Role.VIEWER, true)
                else -> null
            }
        }
        val guard = PermissionGuard(PermissionService(PermissionMode.ENFORCE, RolesDefault.NONE, "1:i:ai", "1:i:root", roles))
        val repo = ClaudeAccountRepository(db.database, clock)
        application {
            install(ContentNegotiation) { json() }
            routing {
                configureClaudeAccountRoutes(repo, ClaudeAccountCatalog(repo, seed), TaskApiIdentity { it["X-Test-Principal"] }, guard)
            }
        }
    }

    private suspend fun ApplicationTestBuilder.call(
        method: HttpMethod,
        path: String,
        body: String = "{}",
        principal: String = "operator",
    ) = client.request(path) {
        this.method = method
        header("X-Test-Principal", principal)
        if (method != HttpMethod.Get) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
    }

    @Test
    fun `a non-operator cannot read or write the registry`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            assertEquals(HttpStatusCode.Forbidden, call(HttpMethod.Get, "/api/claude-accounts", principal = "viewer").status)
            assertEquals(HttpStatusCode.Forbidden, call(HttpMethod.Put, "/api/claude-accounts/demo-a", validBody, principal = "viewer").status)
            assertEquals(HttpStatusCode.Forbidden, call(HttpMethod.Delete, "/api/claude-accounts/demo-a", principal = "viewer").status)
        }
    }

    @Test
    fun `the operator registers an account and it appears in the list`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            assertEquals(HttpStatusCode.NoContent, call(HttpMethod.Put, "/api/claude-accounts/demo-a", validBody).status)
            val accounts = Json.parseToJsonElement(call(HttpMethod.Get, "/api/claude-accounts").bodyAsText())
                .jsonObject["accounts"]!!.jsonArray
            val demo = accounts.first { it.jsonObject["id"]!!.jsonPrimitive.content == "demo-a" }.jsonObject
            assertEquals("Demo", demo["label"]!!.jsonPrimitive.content)
            assertEquals("fdrl_A", demo["federationRuleId"]!!.jsonPrimitive.content)
            assertTrue(demo["registered"]!!.jsonPrimitive.content == "true")
            val seeded = accounts.first { it.jsonObject["id"]!!.jsonPrimitive.content == "seed-a" }.jsonObject
            assertTrue(seeded["registered"]!!.jsonPrimitive.content == "false")
        }
    }

    @Test
    fun `bad ids and missing WIF ids are refused`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            assertEquals(HttpStatusCode.BadRequest, call(HttpMethod.Put, "/api/claude-accounts/Bad_Id", validBody).status)
            for (field in listOf("federation_rule_id", "organization_id", "service_account_id", "workspace_id")) {
                val body = validBody.replace(Regex("\"$field\":\"[^\"]*\""), "\"$field\":\"\"")
                assertEquals(HttpStatusCode.BadRequest, call(HttpMethod.Put, "/api/claude-accounts/demo-a", body).status)
            }
        }
    }

    @Test
    fun `deleting a registered account returns 204 and an unknown one 404`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            assertEquals(HttpStatusCode.NoContent, call(HttpMethod.Put, "/api/claude-accounts/demo-a", validBody).status)
            assertEquals(HttpStatusCode.NoContent, call(HttpMethod.Delete, "/api/claude-accounts/demo-a").status)
            assertEquals(HttpStatusCode.NotFound, call(HttpMethod.Delete, "/api/claude-accounts/demo-a").status)
        }
    }

    @Test
    fun `the environment seed cannot be deleted from the screen`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            assertEquals(HttpStatusCode.Conflict, call(HttpMethod.Delete, "/api/claude-accounts/seed-a").status)
        }
    }
}
