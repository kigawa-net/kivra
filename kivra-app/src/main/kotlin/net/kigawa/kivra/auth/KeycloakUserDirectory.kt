package net.kigawa.kivra.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Settings for the Keycloak Admin API user search (User Activity assignment candidates, V87 follow-up).
 *
 * `KIVRA_OIDC_ISSUER` is the issuer of login tokens and also determines the realm by default.
 * The admin client is a confidential Keycloak service-account client with realm permission to view users
 * (for example the realm-management client role `view-users`). It is separate from the login client.
 *
 * - `KIVRA_KEYCLOAK_ADMIN_BASE_URL`: optional Keycloak base URL (default: the issuer before `/realms/`). Leave it
 *   unset in Kubernetes: the in-cluster Service URL uses a TLS certificate for the frontend host only, and Keycloak
 *   26.8.2+ checks the admin token audience against the realm frontend URL. It is never sent to the browser.
 * - `KIVRA_KEYCLOAK_ADMIN_REALM`: optional realm (default: the `<realm>` segment of `KIVRA_OIDC_ISSUER`).
 * - `KIVRA_KEYCLOAK_ADMIN_CLIENT_ID`: service-account client id.
 * - `KIVRA_KEYCLOAK_ADMIN_CLIENT_SECRET`: service-account client secret.
 */
data class KeycloakAdminSettings(
    val baseUrl: String,
    val realm: String,
    val clientId: String,
    val clientSecret: String,
) {
    val tokenUrl: String get() = "${baseUrl.trimEnd('/')}/realms/$realm/protocol/openid-connect/token"
    val usersUrl: String get() = "${baseUrl.trimEnd('/')}/admin/realms/$realm/users"

    companion object {
        const val ENV_BASE_URL = "KIVRA_KEYCLOAK_ADMIN_BASE_URL"
        const val ENV_REALM = "KIVRA_KEYCLOAK_ADMIN_REALM"
        const val ENV_CLIENT_ID = "KIVRA_KEYCLOAK_ADMIN_CLIENT_ID"
        const val ENV_CLIENT_SECRET = "KIVRA_KEYCLOAK_ADMIN_CLIENT_SECRET"
        private const val ENV_OIDC_ISSUER = "KIVRA_OIDC_ISSUER"
        private val REALM_SHAPE = Regex("[A-Za-z0-9._-]{1,128}")

        /**
         * Returns the admin search settings when the client credentials are configured. Null when the search is off
         * (neither client id nor secret set). A partial or malformed configuration fails fast.
         */
        fun fromEnv(env: Map<String, String>): KeycloakAdminSettings? {
            val clientId = env[ENV_CLIENT_ID]?.trim()?.takeIf { it.isNotEmpty() }
            val clientSecret = env[ENV_CLIENT_SECRET]?.trim()?.takeIf { it.isNotEmpty() }
            if (clientId == null && clientSecret == null) return null
            require(clientId != null && clientSecret != null) {
                "$ENV_CLIENT_ID and $ENV_CLIENT_SECRET must be set together"
            }
            val issuer = env[ENV_OIDC_ISSUER]?.trim()?.takeIf { it.isNotEmpty() }
            val baseFromIssuer = issuer?.substringBefore("/realms/", missingDelimiterValue = "")?.takeIf { it.isNotEmpty() }
            val baseUrl = env[ENV_BASE_URL]?.trim()?.takeIf { it.isNotEmpty() } ?: baseFromIssuer
                ?: throw IllegalArgumentException("$ENV_BASE_URL or $ENV_OIDC_ISSUER with /realms/<realm> is required")
            require(baseUrl.startsWith("https://") || baseUrl.startsWith("http://")) {
                "$ENV_BASE_URL must be an http(s) URL"
            }
            val realm = env[ENV_REALM]?.trim()?.takeIf { it.isNotEmpty() } ?: realmOfIssuer(issuer)
                ?: throw IllegalArgumentException("$ENV_REALM or $ENV_OIDC_ISSUER with /realms/<realm> is required")
            require(REALM_SHAPE.matches(realm)) { "$ENV_REALM contains invalid characters" }
            return KeycloakAdminSettings(baseUrl.trimEnd('/'), realm, clientId, clientSecret)
        }

        private fun realmOfIssuer(issuer: String?): String? {
            if (issuer == null) return null
            val marker = "/realms/"
            val start = issuer.indexOf(marker).takeIf { it >= 0 } ?: return null
            return issuer.substring(start + marker.length).trimEnd('/').substringBefore('/')
                .takeIf { it.isNotEmpty() }
        }
    }
}

/** One selection candidate returned by the Keycloak user search. No owner key or email is returned. */
data class KeycloakUserCandidate(
    val sub: String,
    val displayName: String,
    val username: String? = null,
)

/** Looks up Keycloak users by text. The route calls this only for administrators with ASSIGNEE_MANAGE. */
fun interface KeycloakUserSearcher {
    suspend fun search(query: String, limit: Int): List<KeycloakUserCandidate>
}

/** A Keycloak Admin API failure. The route maps it to a fixed 503 and never echoes the upstream body. */
open class KeycloakUserDirectoryException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Keycloak Admin API implementation of [KeycloakUserSearcher].
 *
 * The service-account access token is cached in memory until shortly before `expires_in`; on a 401 it is refreshed
 * once. The client credentials and the access token are never logged or returned. Results omit disabled/incomplete
 * accounts and contain only the subject, a display name and the username.
 */
class KeycloakUserDirectory(
    private val settings: KeycloakAdminSettings,
    private val client: HttpClient = defaultHttpClient(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) : KeycloakUserSearcher {
    private data class CachedToken(val value: String, val expiresAtMillis: Long)

    @Serializable
    private data class TokenResponse(
        @SerialName("access_token") val accessToken: String = "",
        @SerialName("expires_in") val expiresInSeconds: Long = 0,
    )

    @Serializable
    private data class KeycloakUserJson(
        val id: String? = null,
        val username: String? = null,
        val firstName: String? = null,
        val lastName: String? = null,
        val enabled: Boolean? = null,
    )

    private class UnauthorizedException : KeycloakUserDirectoryException("keycloak admin token rejected")

    private val json = Json { ignoreUnknownKeys = true }
    private val tokenMutex = Mutex()

    @Volatile
    private var cachedToken: CachedToken? = null

    override suspend fun search(query: String, limit: Int): List<KeycloakUserCandidate> {
        val safeLimit = limit.coerceIn(1, MAX_RESULTS)
        val token = accessToken()
        val rows = try {
            fetchUsers(query, safeLimit, token)
        } catch (_: UnauthorizedException) {
            invalidate(token)
            fetchUsers(query, safeLimit, accessToken(forceRefresh = true))
        }
        val seen = mutableSetOf<String>()
        return rows.asSequence().mapNotNull { user ->
            val sub = user.id?.trim()?.takeIf { SUBJECT_SHAPE.matches(it) } ?: return@mapNotNull null
            if (user.enabled == false || !seen.add(sub)) return@mapNotNull null
            val displayName = displayNameOf(user)
            KeycloakUserCandidate(
                sub = sub,
                displayName = displayName,
                username = clean(user.username)?.take(MAX_NAME_CHARS),
            )
        }.take(safeLimit).toList()
    }

    private suspend fun accessToken(forceRefresh: Boolean = false): String {
        if (!forceRefresh) {
            cachedToken?.takeIf { it.expiresAtMillis > nowMillis() }?.let { return it.value }
        }
        return tokenMutex.withLock {
            if (!forceRefresh) {
                cachedToken?.takeIf { it.expiresAtMillis > nowMillis() }?.let { return@withLock it.value }
            }
            val fresh = requestToken()
            cachedToken = fresh
            fresh.value
        }
    }

    private fun invalidate(token: String) {
        if (cachedToken?.value == token) cachedToken = null
    }

    private suspend fun requestToken(): CachedToken {
        val response = try {
            client.submitForm(
                url = settings.tokenUrl,
                formParameters = Parameters.build {
                    append("grant_type", "client_credentials")
                    append("client_id", settings.clientId)
                    append("client_secret", settings.clientSecret)
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw KeycloakUserDirectoryException("keycloak token request failed", e)
        }
        if (!response.status.isSuccess()) {
            throw KeycloakUserDirectoryException("keycloak token request returned ${response.status.value}")
        }
        val parsed = try {
            json.decodeFromString<TokenResponse>(response.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw KeycloakUserDirectoryException("keycloak token response is invalid", e)
        }
        if (parsed.accessToken.isBlank()) {
            throw KeycloakUserDirectoryException("keycloak token response has no access token")
        }
        val ttlMillis = (parsed.expiresInSeconds.coerceAtLeast(1) * 1000L - TOKEN_SKEW_MILLIS).coerceAtLeast(1000L)
        return CachedToken(parsed.accessToken, nowMillis() + ttlMillis)
    }

    private suspend fun fetchUsers(query: String, limit: Int, token: String): List<KeycloakUserJson> {
        val response = try {
            client.get(settings.usersUrl) {
                header(HttpHeaders.Authorization, "Bearer $token")
                parameter("search", query)
                parameter("max", limit)
                parameter("briefRepresentation", true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw KeycloakUserDirectoryException("keycloak user search failed", e)
        }
        if (response.status == HttpStatusCode.Unauthorized) throw UnauthorizedException()
        if (!response.status.isSuccess()) {
            throw KeycloakUserDirectoryException("keycloak user search returned ${response.status.value}")
        }
        return try {
            json.decodeFromString<List<KeycloakUserJson>>(response.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw KeycloakUserDirectoryException("keycloak user search response is invalid", e)
        }
    }

    private fun displayNameOf(user: KeycloakUserJson): String {
        val fullName = listOfNotNull(clean(user.firstName), clean(user.lastName)).joinToString(" ")
        return (clean(fullName) ?: clean(user.username) ?: user.id?.trim().orEmpty()).take(MAX_NAME_CHARS)
    }

    private fun clean(value: String?): String? =
        value?.filterNot { it.isISOControl() }?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        /** Returns the search client when the admin credentials are configured, or null when the search is off. */
        fun fromEnv(env: Map<String, String>): KeycloakUserDirectory? =
            KeycloakAdminSettings.fromEnv(env)?.let(::KeycloakUserDirectory)

        const val MAX_RESULTS = 20
        const val MAX_NAME_CHARS = 200
        const val QUERY_MAX_CHARS = 100
        private const val TOKEN_SKEW_MILLIS = 5_000L
        private val SUBJECT_SHAPE = Regex("[A-Za-z0-9._:-]{1,255}")

        private fun defaultHttpClient(): HttpClient = HttpClient(CIO) {
            install(HttpTimeout) {
                requestTimeoutMillis = 5_000
                connectTimeoutMillis = 3_000
                socketTimeoutMillis = 5_000
            }
        }
    }
}
