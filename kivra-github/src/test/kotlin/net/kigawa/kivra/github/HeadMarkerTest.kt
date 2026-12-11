package net.kigawa.kivra.github

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.content.TextContent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The marker helpers and the one body write: only the `kivra-head-sha:` line moves, and the rest of the body is kept. */
class HeadMarkerTest {
    private val old = "a".repeat(40)
    private val new = "b".repeat(40)
    private val repo = RepoRef("kigawa-net", "kivra")
    private val token = object : TokenProvider {
        override suspend fun token() = "ghs_MARKER_TOKEN"
        override fun invalidate() {}
    }

    @Test
    fun `the marker is read only from a whole line, and an ambiguous body is never rewritten`() {
        assertEquals(old, HeadMarker.of("x\nkivra-head-sha:$old\ny"))
        assertNull(HeadMarker.of("x\nkivra-head-sha:$old trailing"))
        assertNull(HeadMarker.of("kivra-head-sha:$old\nkivra-head-sha:$new"))
        assertEquals("body\nkivra-head-sha:$new", HeadMarker.withHead("body\nkivra-head-sha:$old", new))
        // No marker line: nothing to move (a body that was edited by hand keeps its shape).
        assertNull(HeadMarker.withHead("body only", new))
        assertNull(HeadMarker.withHead("kivra-head-sha:$old", "not-a-sha"))
    }

    @Test
    fun `the body write moves the marker and leaves every other line as it was`() = runTest {
        val requests = mutableListOf<HttpRequestData>()
        val body = "What I changed\n\nnotes kept by a person\n\nkivra-run:RUN\nkivra-head-sha:$old"
        val updated = body.replace(old, new)
        val adapter = HttpGitHubAdapter(
            githubHttpClient(
                MockEngine { req ->
                    requests += req
                    if (req.method == HttpMethod.Get) {
                        respond(
                            """{"number":7,"state":"open","merged":false,"draft":false,"body":${quote(body)},
                               "head":{"ref":"kivra/run-RUN","sha":"$old","label":"kivra/run-RUN"},
                               "base":{"ref":"main","sha":"${"c".repeat(40)}","repo":{"id":1,"full_name":"kigawa-net/kivra"}},
                               "user":{"login":"kivra-bot","id":42},"labels":[]}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    } else {
                        respond(
                            """{"number":7,"body":${quote(updated)}}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                },
            ),
            token,
            backoff = {},
        )
        assertIs<GitHubResult.Success<Unit>>(adapter.updateHeadMarker(repo, 7, new))
        val patch = requests.single { it.method == HttpMethod.Patch }
        val sent = (patch.body as TextContent).text
        // The body travels JSON-escaped, so compare the value the parser reads back.
        val sentBody = (kotlinx.serialization.json.Json.parseToJsonElement(sent)
            as kotlinx.serialization.json.JsonObject)["body"]!!.jsonPrimitive.content
        assertEquals(updated, sentBody)
        assertTrue(sentBody.contains("notes kept by a person"), "a person's line survives")
    }

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
}
