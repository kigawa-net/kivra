package net.kigawa.kivra.routes

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import net.kigawa.kivra.auth.resolveTaskApiIdentity

private val identity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

class HierarchyEventRoutesTest {
    @Test
    fun `events endpoint requires authentication`() = testApplication {
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            routing { configureHierarchyEventRoutes(identity, heartbeatMs = 50L) }
        }
        val response = client.get("/api/hierarchy/events")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }
}
