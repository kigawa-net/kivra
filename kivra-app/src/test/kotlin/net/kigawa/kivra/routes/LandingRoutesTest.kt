package net.kigawa.kivra.routes

import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private object LandingTestResources

private fun landingResource(name: String): String =
    LandingTestResources::class.java.getResourceAsStream("/lp/$name")?.use { it.readBytes().decodeToString() }
        ?: error("lp/$name is missing from the test classpath")

/** Parses a CSP header into directive name to source list. */
private fun parseLandingCsp(csp: String): Map<String, List<String>> =
    csp.split(";").map { it.trim() }.filter { it.isNotEmpty() }.associate { directive ->
        val parts = directive.split(Regex("\\s+"))
        parts[0] to parts.drop(1)
    }

class LandingRoutesTest {
    private fun assertLandingHeaders(response: HttpResponse, cacheable: Boolean = false) {
        assertEquals(LANDING_CSP, response.headers["Content-Security-Policy"])
        assertEquals("nosniff", response.headers["X-Content-Type-Options"])
        assertEquals("no-referrer", response.headers["Referrer-Policy"])
        if (cacheable) {
            assertTrue(
                response.headers["Cache-Control"]?.startsWith("public, max-age=") == true,
                "expected a cacheable icon, got ${response.headers["Cache-Control"]}",
            )
        } else {
            assertEquals("no-store", response.headers["Cache-Control"])
        }
    }

    @Test
    fun `the landing page is served at the site root with its security headers`() = testApplication {
        application { routing { configureLandingRoutes() } }

        val response = client.get("/")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("text/html; charset=utf-8", response.headers["Content-Type"])
        assertLandingHeaders(response)
        assertEquals(landingResource("index.html"), response.bodyAsText())
    }

    @Test
    fun `the landing stylesheet and favicon are served same origin under lp`() = testApplication {
        application { routing { configureLandingRoutes() } }

        val css = client.get("/lp/landing.css")
        assertEquals(HttpStatusCode.OK, css.status)
        assertEquals("text/css; charset=utf-8", css.headers["Content-Type"])
        assertLandingHeaders(css)
        assertEquals(landingResource("landing.css"), css.bodyAsText())

        val icon = client.get("/lp/favicon.svg")
        assertEquals(HttpStatusCode.OK, icon.status)
        assertEquals("image/svg+xml", icon.headers["Content-Type"])
        assertLandingHeaders(icon, cacheable = true)
        assertEquals(landingResource("favicon.svg"), icon.bodyAsText())
    }

    @Test
    fun `only the allowlisted landing assets are served and everything else under lp is a 404`() = testApplication {
        application { routing { configureLandingRoutes() } }

        for (path in listOf(
            "/lp/index.html",
            "/lp/landing.js",
            "/lp/no-such.css",
            "/lp/composeResources/font/x.ttf",
        )) {
            assertEquals(HttpStatusCode.NotFound, client.get(path).status, path)
        }
    }

    @Test
    fun `lp and lp slash redirect to the landing page at a fixed relative path`() = testApplication {
        application { routing { configureLandingRoutes() } }
        val noFollow = createClient { followRedirects = false }

        for (path in listOf("/lp", "/lp/?next=https://evil.example/")) {
            val response = noFollow.get(path)
            assertEquals(HttpStatusCode.Found, response.status, path)
            assertEquals("/", response.headers["Location"], path)
            assertEquals("no-store", response.headers["Cache-Control"], path)
        }
    }

    @Test
    fun `the landing page is self contained japanese html with no scripts or external references`() {
        val html = landingResource("index.html")

        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("<html lang=\"ja\">"))
        assertTrue(html.contains("charset=\"UTF-8\""))
        assertTrue(html.contains("name=\"viewport\""))
        assertTrue(html.contains("人とAIが、"))
        assertTrue(html.contains("href=\"/ui/compose\""), "the landing page must link to the app at /ui/compose")
        assertTrue(html.contains("href=\"/lp/landing.css\""))
        assertTrue(html.contains("href=\"/lp/favicon.svg\""))
        assertTrue(html.contains("<main id=\"main\""), "the skip link targets #main")
        assertTrue(html.contains("href=\"#main\""))
        assertTrue(html.contains("<footer"))
        assertTrue(html.contains("<header"))
        assertTrue(html.contains("<nav"), "the page has a navigation landmark")

        // No scripts and no inline styles or event handlers (the landing CSP allows none of them).
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(Regex("\\sstyle\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(html))
        assertFalse(Regex("\\son[a-z]+\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(html))
        assertFalse(html.contains("<iframe", ignoreCase = true))

        // Every href/src is same-origin absolute (a path) or an in-page fragment: no third-party hosts, no protocol-relative URLs.
        val references = Regex("(?:href|src)=\"([^\"]+)\"").findAll(html).map { it.groupValues[1] }.toList()
        assertTrue(references.size > 5, "expected the page links and assets, found $references")
        for (ref in references) {
            assertTrue(ref.startsWith("/") || ref.startsWith("#"), "reference must stay on this site: $ref")
            assertFalse(ref.startsWith("//"), "protocol-relative reference: $ref")
            assertFalse(ref.contains("://"), "external reference: $ref")
        }
        assertEquals(1, Regex("<h1[ >]").findAll(html).count(), "the page has exactly one h1")
        for (sectionId in listOf("value", "how", "flow")) {
            assertTrue(html.contains("id=\"$sectionId\""), "missing section #$sectionId")
            assertTrue(html.contains("href=\"#$sectionId\""), "no link to #$sectionId")
        }
    }

    @Test
    fun `the landing page denies scripts, inline styles, connections and frames in its csp`() {
        val csp = parseLandingCsp(LANDING_CSP)
        assertEquals(listOf("'none'"), csp["default-src"])
        assertEquals(listOf("'none'"), csp["script-src"])
        assertEquals(listOf("'self'"), csp["style-src"])
        assertEquals(listOf("'self'"), csp["img-src"])
        assertEquals(listOf("'none'"), csp["connect-src"])
        assertEquals(listOf("'none'"), csp["base-uri"])
        assertEquals(listOf("'none'"), csp["form-action"])
        assertEquals(listOf("'none'"), csp["frame-ancestors"])
        for ((directive, sources) in csp) {
            for (source in sources) {
                assertFalse(source == "'unsafe-inline'" || source == "'unsafe-eval'", "$directive: $source")
                assertFalse(source.contains('*') || source.contains("://"), "$directive: $source")
            }
        }
    }
}
