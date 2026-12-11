package net.kigawa.kivra.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingRequest
import io.ktor.server.routing.get

/**
 * Web UI: the Compose Wasm UI at `/ui/compose`, served from the classpath (`resources/ui/compose/`, copied there by the
 * `copyComposeWebDist` task). `/ui` and `/ui/` redirect to it; the legacy vanilla UI was removed.
 *
 * The pages hold no secrets. The API they call (`/api/...`) is protected by the Task API's authentication. This is
 * registered only when `KIVRA_AUTH_MODE` is set (see [net.kigawa.kivra.appModule]); otherwise `/ui` is a 404.
 */
/** CSP for Compose Wasm UI: same-origin only; script-src also needs 'wasm-unsafe-eval' to compile the wasm module. */
internal const val COMPOSE_UI_CSP =
    "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self'; img-src 'self'; connect-src 'self'; " +
        "worker-src 'self'; child-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

private val HTML_TYPE = ContentType.parse("text/html; charset=utf-8")
private val JS_TYPE = ContentType.parse("text/javascript; charset=utf-8")
private val WASM_TYPE = ContentType.parse("application/wasm")
private val CSS_TYPE = ContentType.parse("text/css; charset=utf-8")
private val ICON_TYPE = ContentType.Image.SVG

/** Types served from composeResources/. Fonts use the registered font types (font/ttf and so on); anything else is not served. */
private val COMPOSE_RESOURCE_TYPES: Map<String, ContentType> = mapOf(
    "ttf" to ContentType.parse("font/ttf"),
    "otf" to ContentType.parse("font/otf"),
    "woff" to ContentType.parse("font/woff"),
    "woff2" to ContentType.parse("font/woff2"),
    "txt" to ContentType.parse("text/plain; charset=utf-8"),
)

/**
 * The content type for a composeResources path (the segments after `composeResources/`), or null when it must not be
 * served: an empty or dot segment (no traversal out of the directory), a backslash or NUL, or a type not in the list.
 */
internal fun composeResourceContentType(segments: List<String>): ContentType? {
    if (segments.isEmpty()) return null
    val unsafe = segments.any { it.isEmpty() || it == "." || it == ".." || '\\' in it || '\u0000' in it }
    if (unsafe) return null
    return COMPOSE_RESOURCE_TYPES[segments.last().substringAfterLast('.', "")]
}

private object UiResources

/**
 * Discover Compose Wasm resources dynamically.
 * Wasm filenames change on each build, so we can't hardcode them.
 */
private data class ComposeResource(val path: String, val bytes: ByteArray)

private fun discoverComposeResources(): List<ComposeResource> {
    val results = mutableListOf<ComposeResource>()
    val base = "/ui/compose"
    
    // Try to list resources using classpath scanning
    // We look for known patterns: index.html, *.js, *.wasm
    val patterns = listOf(
        "$base/index.html" to HTML_TYPE,
        "$base/kivra-web.js" to JS_TYPE,
    )
    
    for ((path, contentType) in patterns) {
        // loadUiResourceOrNull adds the "/ui/" prefix itself, so the classpath name is relative to it.
        loadUiResourceOrNull(path.removePrefix("/ui/"))?.let { bytes ->
            results.add(ComposeResource(path, bytes))
        }
    }
    
    // Discover wasm files by trying common patterns
    // Since we can't list directory contents on classpath, we use a fallback approach:
    // serve any .wasm request by checking if the resource exists
    // The wasm files are loaded lazily on first request
    
    return results
}

/** Lazy cache for wasm files discovered on first request */
private val wasmCache = mutableMapOf<String, ByteArray?>()

private fun loadWasmFile(filename: String): ByteArray? {
    return wasmCache.getOrPut(filename) {
        loadUiResourceOrNull("compose/$filename")
    }
}

/**
 * Compose resources are looked up at registration. A missing `/ui/compose` page is not registered (so it is a 404), but `/ui` and `/ui/`
 * still redirect to it.
 */
internal fun Route.configureUiRoutes() {
    // Discover Compose Wasm resources dynamically
    val composeResources = discoverComposeResources()
    val composeIndex = composeResources.find { it.path == "/ui/compose/index.html" }
    val composeJs = composeResources.find { it.path == "/ui/compose/kivra-web.js" }

    // The site root has no page of its own. Send people to the UI (a fixed relative path, so there is no open redirect).
    get("/") {
        call.response.header("Cache-Control", "no-store")
        call.respondRedirect("/ui/compose", permanent = false)
    }
    // The legacy vanilla UI is gone. Old bookmarks and links land on the Compose UI. The URL fragment (#/...) is kept by the browser.
    get("/ui") {
        call.response.header("Cache-Control", "no-store")
        call.respondRedirect("/ui/compose", permanent = false)
    }
    get("/ui/") {
        call.response.header("Cache-Control", "no-store")
        call.respondRedirect("/ui/compose", permanent = false)
    }

    // Compose Wasm UI at /ui/compose
    composeIndex?.let { res ->
        get("/ui/compose") { call.respondCompose(res.bytes, HTML_TYPE) }
        get("/ui/compose/") { call.respondCompose(res.bytes, HTML_TYPE) }
    }
    composeJs?.let { res ->
        get("/ui/compose/kivra-web.js") { call.respondCompose(res.bytes, JS_TYPE) }
    }

    // The favicon: browsers request /favicon.ico by default, and index.html links to /ui/compose/favicon.svg.
    // Both serve the same same-origin SVG (img-src 'self' allows it), so neither answers 404.
    loadUiResourceOrNull("compose/favicon.svg")?.let { icon ->
        get("/ui/compose/favicon.svg") { call.respondIcon(icon) }
        get("/favicon.ico") { call.respondIcon(icon) }
    }
    
    // Serve any .wasm file under /ui/compose/ (lazy loading)
    get("/ui/compose/{wasmFile}") {
        val wasmFile = call.pathParam("wasmFile") ?: return@get
        if (wasmFile.endsWith(".wasm")) {
            val bytes = loadWasmFile(wasmFile)
            if (bytes != null) {
                call.respondCompose(bytes, WASM_TYPE)
            } else {
                call.respondBytes(byteArrayOf(), WASM_TYPE, status = HttpStatusCode.NotFound)
            }
        } else if (wasmFile == "kivra-web.css") {
            // index.html は CSP(style-src 'self')のためインライン style を持てず、この CSS を読む。
            val bytes = loadUiResourceOrNull("compose/kivra-web.css")
            if (bytes != null) {
                call.respondCompose(bytes, CSS_TYPE)
            } else {
                call.respondBytes(byteArrayOf(), CSS_TYPE, status = HttpStatusCode.NotFound)
            }
        } else {
            call.respondBytes(byteArrayOf(), ContentType.Application.OctetStream, status = HttpStatusCode.NotFound)
        }
    }
    
    // Serve composeResources: the bundled font (under font/, a .ttf) and license files. Compose puts them under a package
    // directory, so the path is deeper than one level. Only the types in COMPOSE_RESOURCE_TYPES are served.
    // Compose fetches "./composeResources/..." relative to the page. At /ui/compose/ that is /ui/compose/composeResources/,
    // but at /ui/compose (no trailing slash, which must keep working) it is /ui/composeResources/. Both serve the same files.
    for (template in listOf("/ui/compose/composeResources/{path...}", "/ui/composeResources/{path...}")) {
        get(template) {
            val segments = call.tailSegments("path")
            val contentType = composeResourceContentType(segments)
            val bytes = if (contentType != null) {
                loadUiResourceOrNull("compose/composeResources/" + segments.joinToString("/"))
            } else {
                null
            }
            if (bytes != null && contentType != null) {
                call.respondCompose(bytes, contentType)
            } else {
                call.respondBytes(byteArrayOf(), ContentType.Application.OctetStream, status = HttpStatusCode.NotFound)
            }
        }
    }
}

private fun loadUiResourceOrNull(name: String): ByteArray? {
    val stream = UiResources::class.java.getResourceAsStream("/ui/$name")
        ?: return null
    return stream.use { it.readBytes() }
}

/**
 * The `{name...}` capture of the matched route (the segments of a tail path). Read from the route's captures, not the
 * query string, the same as [pathParam] (see PathParams.kt).
 */
private fun ApplicationCall.tailSegments(name: String): List<String> =
    (request as? RoutingRequest)?.pathVariables?.getAll(name).orEmpty()

private suspend fun ApplicationCall.respondCompose(bytes: ByteArray, contentType: ContentType) {
    response.header("Content-Security-Policy", COMPOSE_UI_CSP)
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "no-referrer")
    response.header("Cache-Control", "no-store")
    respondBytes(bytes, contentType)
}

/** The favicon is static, so browsers may cache it (unlike the HTML/JS/Wasm, which are no-store). */
private suspend fun ApplicationCall.respondIcon(bytes: ByteArray) {
    response.header("Content-Security-Policy", COMPOSE_UI_CSP)
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "no-referrer")
    response.header("Cache-Control", "public, max-age=86400")
    respondBytes(bytes, ICON_TYPE)
}
