package net.kigawa.kivra.github

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val F_SHA = "0123456789abcdef0123456789abcdef01234567"
private const val F_BASE = "fedcba9876543210fedcba9876543210fedcba98"
private val F_REPO = RepoRef("kigawa-net", "kivra")
private val F_BASE_URL = "https://git.kigawa.net/api/v1"
private val F_JSON = headersOf(HttpHeaders.ContentType, "application/json")

private class ForgejoFake(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) {
    val requests = mutableListOf<HttpRequestData>()
    val config = GitHubAdapterConfig(apiBase = F_BASE_URL, trustedApiHosts = setOf("git.kigawa.net"))
    val adapter = ForgejoAdapter(
        githubHttpClient(MockEngine { req -> requests += req; handler(req) }),
        StaticTokenProvider("tok"),
        config,
    )

    fun paths() = requests.map { it.url.encodedPath }
}

private fun pr(
    number: Int = 7,
    head: String = "kivra/run-r1",
    headSha: String = F_SHA,
    merged: Boolean = false,
    state: String = "open",
    base: String = "main",
    label: String = head,
) = """
    {"number":$number,"state":"$state","draft":false,"merged":$merged,
     "body":"x\n\nkivra-run:r1","html_url":"https://git.kigawa.net/kigawa-net/kivra/pulls/$number",
     "merge_commit_sha":"$F_BASE","mergeable":true,
     "head":{"ref":"$head","sha":"$headSha","label":"$label"},
     "base":{"ref":"$base","sha":"$F_BASE","repo":{"id":13,"full_name":"kigawa-net/kivra"}},
     "user":{"login":"kivra-bot","id":42},"labels":[]}
""".trimIndent()

class ForgejoAdapterTest {
    @Test
    fun `getBranch reads Gitea branches and a missing branch is null`() = runTest {
        val f = ForgejoFake { req ->
            when (req.url.encodedPath) {
                "/api/v1/repos/kigawa-net/kivra/branches/main" ->
                    respond(
                        """{"name":"main","commit":{"id":"$F_SHA"}}""",
                        HttpStatusCode.OK,
                        F_JSON,
                    )
                else -> respond("""{"message":"not found"}""", HttpStatusCode.NotFound, F_JSON)
            }
        }
        val main = assertIs<GitHubResult.Success<BranchInfo?>>(f.adapter.getBranch(F_REPO, "main")).value
        assertEquals(F_SHA, main?.headSha)
        val missing = assertIs<GitHubResult.Success<BranchInfo?>>(f.adapter.getBranch(F_REPO, "nope")).value
        assertNull(missing)
    }

    @Test
    fun `createPullRequest sends the Draft prefix and verifies the head`() = runTest {
        val f = ForgejoFake { req ->
            assertEquals(HttpMethod.Post, req.method)
            respond(pr(), HttpStatusCode.Created, F_JSON)
        }
        val created = assertIs<GitHubResult.Success<PullRequest>>(
            f.adapter.createPullRequest(F_REPO, CreatePullRequest("r1", "main", "t", "b", F_SHA, draft = true)),
        ).value
        assertEquals("kivra/run-r1", created.headRef)
        assertEquals(42, created.authorId)
        assertEquals(13, created.baseRepositoryId)
        // Gitea に node id は無いので、束縛と自動マージの照合に使う安定した識別子を作る。
        assertEquals("forgejo:kigawa-net/kivra#7", created.nodeId)
        val body = f.requests.single().body.toString()
        assertTrue(body.contains("\"title\":\"Draft: t\""), body)
    }

    @Test
    fun `findPullRequestsByHead accepts the label of a deleted branch`() = runTest {
        val f = ForgejoFake {
            respond(
                """[${pr(head = "refs/pull/7/head", label = "kivra/run-r1", merged = true, state = "closed")}]""",
                HttpStatusCode.OK,
                F_JSON,
            )
        }
        val found = assertIs<GitHubResult.Success<List<PullRequest>>>(
            f.adapter.findPullRequestsByHead(F_REPO, "kivra/run-r1"),
        ).value
        assertEquals(1, found.size)
        assertEquals("kivra/run-r1", found.single().headRef)
        assertEquals(true, found.single().merged)
    }

    @Test
    fun `getCheckRuns maps commit statuses and marks a short page complete`() = runTest {
        val f = ForgejoFake {
            respond(
                """[
                    {"id":1,"context":"build","status":"success","created_at":"2026-12-04T00:00:00Z"},
                    {"id":2,"context":"test","status":"failure","created_at":"2026-12-04T00:00:00Z"},
                    {"id":3,"context":"lint","status":"pending","created_at":"2026-12-04T00:00:00Z"}
                ]""",
                HttpStatusCode.OK,
                F_JSON,
            )
        }
        val summary = assertIs<GitHubResult.Success<CheckRunsSummary>>(f.adapter.getCheckRuns(F_REPO, F_SHA)).value
        assertTrue(summary.complete)
        assertEquals(3, summary.totalCount)
        assertEquals("in_progress", summary.runs.single { it.name == "lint" }.status)
        assertEquals(CheckConclusion.SUCCESS, summary.runs.single { it.name == "build" }.conclusion)
        assertEquals(CheckConclusion.FAILURE, summary.runs.single { it.name == "test" }.conclusion)
    }

    @Test
    fun `a Gitea status context becomes the GitHub job name`() = runTest {
        val f = ForgejoFake {
            respond(
                """[
                    {"id":1,"context":"CI / test (pull_request)","status":"success"},
                    {"id":2,"context":"cd / build-agent (a, b, c) (pull_request)","status":"success"},
                    {"id":3,"context":"boot","status":"success"}
                ]""",
                HttpStatusCode.OK,
                F_JSON,
            )
        }
        val names = assertIs<GitHubResult.Success<CheckRunsSummary>>(f.adapter.getCheckRuns(F_REPO, F_SHA)).value.runs.map { it.name }.toSet()
        assertEquals(setOf("test", "build-agent (a, b, c)", "boot"), names)
    }

    @Test
    fun `getCheckRuns keeps only the newest status per context`() = runTest {
        val f = ForgejoFake {
            respond(
                """[
                    {"id":11,"context":"CI / test (pull_request)","status":"failure"},
                    {"id":10,"context":"CI / test (pull_request)","status":"pending"},
                    {"id":9,"context":"cd / build (pull_request)","status":"failure"},
                    {"id":8,"context":"cd / build (pull_request)","status":"pending"}
                ]""",
                HttpStatusCode.OK,
                F_JSON,
            )
        }
        val summary = assertIs<GitHubResult.Success<CheckRunsSummary>>(f.adapter.getCheckRuns(F_REPO, F_SHA)).value
        assertEquals(2, summary.runs.size)
        assertEquals(CheckConclusion.FAILURE, summary.runs.single { it.name == "test" }.conclusion)
        assertEquals(CheckConclusion.FAILURE, summary.runs.single { it.name == "build" }.conclusion)
    }

    @Test
    fun `getCombinedStatus reads Gitea's status field`() = runTest {
        val f = ForgejoFake {
            respond(
                """{"sha":"$F_SHA","state":"failure","repository":{"full_name":"kigawa-net/kivra"},
                    "statuses":[{"context":"build","status":"failure"}]}""",
                HttpStatusCode.OK,
                F_JSON,
            )
        }
        val status = assertIs<GitHubResult.Success<CombinedStatus>>(f.adapter.getCombinedStatus(F_REPO, F_SHA)).value
        assertEquals("failure", status.state)
        assertEquals("failure", status.contexts["build"])
    }

    @Test
    fun `behind counts the base-only commits of the reversed compare`() = runTest {
        val f = ForgejoFake { req ->
            assertEquals("/api/v1/repos/kigawa-net/kivra/compare/$F_SHA...main", req.url.encodedPath)
            respond("""{"total_commits":3,"commits":[],"files":[]}""", HttpStatusCode.OK, F_JSON)
        }
        assertEquals(3, assertIs<GitHubResult.Success<Int>>(f.adapter.getBehindBy(F_REPO, "main", F_SHA)).value)
    }

    @Test
    fun `squashMerge posts the Gitea body and confirms the merge`() = runTest {
        val f = ForgejoFake { req ->
            when (req.url.encodedPath) {
                "/api/v1/repos/kigawa-net/kivra/pulls/7/merge" -> {
                    assertEquals(HttpMethod.Post, req.method)
                    val body = (req.body as io.ktor.http.content.TextContent).text
                    assertTrue(body.contains("\"Do\":\"squash\""), body)
                    assertTrue(body.contains("\"head_commit_id\":\"$F_SHA\""), body)
                    respond("""{}""", HttpStatusCode.OK, F_JSON)
                }
                else -> respond(pr(merged = true), HttpStatusCode.OK, F_JSON)
            }
        }
        assertEquals(F_BASE, assertIs<GitHubResult.Success<String?>>(f.adapter.squashMerge(F_REPO, 7, F_SHA)).value)
    }

    @Test
    fun `getPrRebaseView derives clean from mergeable`() = runTest {
        val f = ForgejoFake { respond(pr(), HttpStatusCode.OK, F_JSON) }
        val view = assertIs<GitHubResult.Success<PrRebaseView>>(f.adapter.getPrRebaseView(F_REPO, 7)).value
        assertEquals(true, view.mergeable)
        assertEquals("clean", view.mergeableState)
    }

    @Test
    fun `listPullRequestFiles maps Gitea's changed status to modified`() = runTest {
        val f = ForgejoFake {
            respond(
                """[{"filename":"a.kt","status":"changed","additions":2,"deletions":1},
                    {"filename":"b.kt","status":"added","additions":3,"deletions":0},
                    {"filename":"c.kt","status":"removed","additions":0,"deletions":4}]""",
                HttpStatusCode.OK,
                F_JSON,
            )
        }
        val files = assertIs<GitHubResult.Success<PullRequestFiles>>(f.adapter.listPullRequestFiles(F_REPO, 7)).value
        assertEquals(listOf("modified", "added", "removed"), files.files.map { it.status })
    }
}
