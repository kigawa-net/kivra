package net.kigawa.kivra.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

private val JSON = headersOf(HttpHeaders.ContentType, "application/json")

class KeycloakUserDirectoryTest {
    private val settings = KeycloakAdminSettings(
        baseUrl = "https://keycloak.internal",
        realm = "kigawa-net",
        clientId = "kivra-user-search",
        clientSecret = "very-secret",
    )

    @Test
    fun `settings derive the realm and base URL from the issuer and require both credentials`() {
        assertNull(KeycloakAdminSettings.fromEnv(emptyMap()))
        assertNull(KeycloakAdminSettings.fromEnv(mapOf("KIVRA_OIDC_ISSUER" to "https://user.example/realms/kigawa-net")))
        assertFailsWith<IllegalArgumentException> {
            KeycloakAdminSettings.fromEnv(mapOf(KeycloakAdminSettings.ENV_CLIENT_ID to "only-id"))
        }
        val derived = assertNotNull(
            KeycloakAdminSettings.fromEnv(
                mapOf(
                    "KIVRA_OIDC_ISSUER" to "https://user.kigawa.net/realms/kigawa-net",
                    KeycloakAdminSettings.ENV_CLIENT_ID to "kivra-user-search",
                    KeycloakAdminSettings.ENV_CLIENT_SECRET to "secret",
                ),
            ),
        )
        assertEquals("https://user.kigawa.net", derived.baseUrl)
        assertEquals("kigawa-net", derived.realm)
        assertEquals("https://user.kigawa.net/realms/kigawa-net/protocol/openid-connect/token", derived.tokenUrl)
        assertEquals("https://user.kigawa.net/admin/realms/kigawa-net/users", derived.usersUrl)

        val explicit = assertNotNull(
            KeycloakAdminSettings.fromEnv(
                mapOf(
                    "KIVRA_OIDC_ISSUER" to "https://user.kigawa.net/realms/kigawa-net",
                    KeycloakAdminSettings.ENV_BASE_URL to "https://keycloak.internal/",
                    KeycloakAdminSettings.ENV_REALM to "other",
                    KeycloakAdminSettings.ENV_CLIENT_ID to "id",
                    KeycloakAdminSettings.ENV_CLIENT_SECRET to "secret",
                ),
            ),
        )
        assertEquals("https://keycloak.internal", explicit.baseUrl)
        assertEquals("other", explicit.realm)
    }

    @Test
    fun `search returns only enabled candidates with a display name and reuses the cached token`() = runTest {
        var now = 0L
        var tokenCalls = 0
        val seen = mutableListOf<HttpRequestData>()
        val engine = MockEngine { request ->
            seen += request
            when (request.url.encodedPath) {
                "/realms/kigawa-net/protocol/openid-connect/token" -> {
                    tokenCalls += 1
                    respond("""{"access_token":"tok-$tokenCalls","expires_in":300}""", HttpStatusCode.OK, JSON)
                }
                "/admin/realms/kigawa-net/users" -> respond(
                    """
                    [
                      {"id":"sub-1","username":"alice","firstName":"Alice","lastName":"Example","email":"alice@example.com","enabled":true},
                      {"id":"sub-2","username":"bob","firstName":"","lastName":"","enabled":true},
                      {"id":"sub-3","username":"off","firstName":"Off","enabled":false},
                      {"id":"bad id","username":"bad","enabled":true},
                      {"username":"noid","enabled":true}
                    ]
                    """.trimIndent(),
                    HttpStatusCode.OK,
                    JSON,
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val directory = KeycloakUserDirectory(settings, HttpClient(engine), nowMillis = { now })

        val rows = directory.search("alice", 20)
        assertEquals(
            listOf(
                KeycloakUserCandidate("sub-1", "Alice Example", "alice"),
                KeycloakUserCandidate("sub-2", "bob", "bob"),
            ),
            rows,
        )
        val usersRequest = seen.first { it.url.encodedPath.endsWith("/users") }
        assertEquals("Bearer tok-1", usersRequest.headers[HttpHeaders.Authorization])
        assertEquals("alice", usersRequest.url.parameters["search"])
        assertEquals("20", usersRequest.url.parameters["max"])
        assertEquals("true", usersRequest.url.parameters["briefRepresentation"])

        // Within expires_in the token is reused.
        assertEquals(2, directory.search("alice", 20).size)
        assertEquals(1, tokenCalls)

        // Past the refresh skew the token is fetched again.
        now = 300_000L
        directory.search("alice", 20)
        assertEquals(2, tokenCalls)
        val lastUsers = seen.last { it.url.encodedPath.endsWith("/users") }
        assertEquals("Bearer tok-2", lastUsers.headers[HttpHeaders.Authorization])
    }

    @Test
    fun `search refreshes the token once after a 401`() = runTest {
        var tokenCalls = 0
        var userCalls = 0
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/realms/kigawa-net/protocol/openid-connect/token" -> {
                    tokenCalls += 1
                    respond("""{"access_token":"tok-$tokenCalls","expires_in":300}""", HttpStatusCode.OK, JSON)
                }
                "/admin/realms/kigawa-net/users" -> {
                    userCalls += 1
                    if (request.headers[HttpHeaders.Authorization] == "Bearer tok-1") {
                        respond("", HttpStatusCode.Unauthorized)
                    } else {
                        respond("""[{"id":"sub-1","username":"alice","enabled":true}]""", HttpStatusCode.OK, JSON)
                    }
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val directory = KeycloakUserDirectory(settings, HttpClient(engine), nowMillis = { 0L })
        val rows = directory.search("alice", 20)
        assertEquals(listOf(KeycloakUserCandidate("sub-1", "alice", "alice")), rows)
        assertEquals(2, tokenCalls)
        assertEquals(2, userCalls)
    }

    @Test
    fun `failures do not expose the client secret or upstream body`() = runTest {
        val engine = MockEngine {
            respond("""{"error":"bad secret very-secret"}""", HttpStatusCode.InternalServerError, JSON)
        }
        val directory = KeycloakUserDirectory(settings, HttpClient(engine), nowMillis = { 0L })
        val failure = assertFailsWith<KeycloakUserDirectoryException> { directory.search("alice", 20) }
        assertTrue(!failure.message.orEmpty().contains("very-secret"))
        assertTrue(failure.cause?.message?.contains("very-secret") != true)
        assertTrue(failure.message.orEmpty().contains("500"))
    }
}
