package net.kigawa.kivra.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/**
 * The public landing page at `/` and its same-origin assets under `/lp/` (docs/design/29-landing-page.md).
 *
 * The page is static HTML/CSS plus one inline SVG diagram; it has no scripts, no inline styles and no secrets. Its
 * only actions link to the authenticated app at `/ui/compose`. Unlike the Compose UI ([configureUiRoutes]), the landing
 * page is registered whether or not `KIVRA_AUTH_MODE` is set: it calls no API and shows no data.
 */
internal const val LANDING_CSP =
    "default-src 'none'; script-src 'none'; style-src 'self'; img-src 'self'; font-src 'self'; " +
        "connect-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

private val LANDING_HTML = ContentType.parse("text/html; charset=utf-8")
private val LANDING_CSS = ContentType.parse("text/css; charset=utf-8")
private val LANDING_ICON = ContentType.Image.SVG

/**
 * The files under `resources/lp/` that are served at `/lp/{file}`: request name to (classpath name, content type).
 * The request path never reaches the filesystem: only these exact names are served, everything else is a 404.
 */
private val LANDING_ASSETS: Map<String, Pair<String, ContentType>> = mapOf(
    "landing.css" to ("lp/landing.css" to LANDING_CSS),
    "favicon.svg" to ("lp/favicon.svg" to LANDING_ICON),
)

private object LandingResources

private fun loadLandingResource(name: String): ByteArray? {
    val stream = LandingResources::class.java.getResourceAsStream("/$name") ?: return null
    return stream.use { it.readBytes() }
}

/** Registers `/` (the landing page), `/lp/{file}` (its assets) and `/lp` / `/lp/` redirects to `/`. */
internal fun Route.configureLandingRoutes() {
    // A missing landing page is not registered (so `/` is a 404), the same as a missing Compose UI page.
    val html = loadLandingResource("lp/index.html") ?: return
    get("/") {
        call.respondLanding(html, LANDING_HTML, cacheable = false)
    }
    // `/lp` and `/lp/` have no page of their own. Send people to the landing page (a fixed relative path, so there is no open redirect).
    get("/lp") {
        call.response.header("Cache-Control", "no-store")
        call.respondRedirect("/", permanent = false)
    }
    get("/lp/") {
        call.response.header("Cache-Control", "no-store")
        call.respondRedirect("/", permanent = false)
    }
    get("/lp/{file}") {
        val file = call.pathParam("file") ?: return@get
        val asset = LANDING_ASSETS[file]
        val bytes = asset?.let { (resource, _) -> loadLandingResource(resource) }
        if (asset == null || bytes == null) {
            call.respondBytes(byteArrayOf(), ContentType.Application.OctetStream, status = HttpStatusCode.NotFound)
            return@get
        }
        call.respondLanding(bytes, asset.second, cacheable = file.endsWith(".svg"))
    }
}

private suspend fun ApplicationCall.respondLanding(bytes: ByteArray, contentType: ContentType, cacheable: Boolean) {
    response.header("Content-Security-Policy", LANDING_CSP)
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "no-referrer")
    // The HTML and CSS are not content-hashed, so every response revalidates. The icon is static and may be cached.
    response.header("Cache-Control", if (cacheable) "public, max-age=86400" else "no-store")
    respondBytes(bytes, contentType)
}
