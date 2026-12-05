package net.kigawa.kivra.github

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.headers
import io.ktor.utils.io.core.readBytes
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The self-development port on Forgejo (Gitea API). Forgejo is the canonical forge of this deployment; the GitHub adapter is kept for
 * compatibility. The read endpoints are close enough to GitHub's that this adapter delegates the compatible methods to
 * [HttpGitHubAdapter] (pointed at the Forgejo API base) and implements the differences:
 *
 * - branches: Gitea has `/branches`, not `/git/ref/heads`
 * - checks: Gitea has commit statuses, not check runs
 * - compare: Gitea returns only `total_commits` (no `ahead_by` / `behind_by` / `merge_base`)
 * - commits: `/git/commits/{sha}`, not `/commits/{sha}`
 * - file writes: no Git Data write API, so one commit is made with `git` (the image ships git)
 * - merge / update-branch / diff: Gitea's own paths and bodies
 *
 * Every response is verified to be about the requested object. POST/PATCH/PUT are never retried; a lost outcome is [GitHubResult.Unknown].
 */
class ForgejoAdapter(
    private val client: HttpClient,
    private val tokens: TokenProvider,
    private val config: GitHubAdapterConfig,
    private val git: ForgejoGit = ForgejoGit(tokens, config.apiBase),
) : GitHubPort, PrBranchPort, PrClosePort, GitHubIssueReader {

    private val delegate = HttpGitHubAdapter(client, tokens, config)
    private val json = Json { ignoreUnknownKeys = true }

    private class Raw(val status: Int, val body: String)

    private sealed interface Transport {
        class Ok(val raw: Raw) : Transport
        class Error(val message: String) : Transport
        data object TooLarge : Transport
    }

    // ---- HTTP ----

    private suspend fun send(
        method: HttpMethod,
        path: String,
        body: JsonObject? = null,
        maxBodyBytes: Int? = null,
        accept: String = "application/json",
        retryGet: Boolean = method == HttpMethod.Get,
    ): Transport {
        var attempt = 0
        while (true) {
            attempt++
            var token = ""
            val transport = try {
                token = tokens.token()
                val resp: HttpResponse = client.request(config.apiBase.trimEnd('/') + path) {
                    this.method = method
                    // Gitea's documented API scheme is `token`; `Bearer` is parsed as an OAuth2 token by some versions.
                    header("Authorization", "token $token")
                    header("Accept", accept)
                    if (body != null) {
                        contentType(ContentType.Application.Json)
                        setBody(body.toString())
                    }
                }
                val text = if (maxBodyBytes == null) resp.bodyAsText() else readBounded(resp, maxBodyBytes)
                if (text == null) Transport.TooLarge else Transport.Ok(Raw(resp.status.value, text))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Transport.Error("Forgejo transport failure (${e::class.simpleName ?: "Exception"})")
            }
            when (transport) {
                is Transport.Ok -> {
                    val code = transport.raw.status
                    if (code == 401 && attempt == 1) {
                        logger.warn(
                            "forgejo auth rejected: path={} tokenFp={} body={}",
                            path, tokenFingerprint(token), transport.raw.body.take(300),
                        )
                        tokens.invalidate()
                        continue
                    }
                    if (code in 500..599 && retryGet && attempt < 3) {
                        delay(200L * attempt)
                        continue
                    }
                    return transport
                }
                is Transport.Error ->
                    if (retryGet && attempt < 3) {
                        delay(200L * attempt)
                    } else {
                        return transport
                    }
                is Transport.TooLarge -> return transport
            }
        }
    }

    private suspend fun readBounded(resp: HttpResponse, maxBytes: Int): String? {
        val bytes = resp.bodyAsChannel().readRemaining(maxBytes + 1L).readBytes()
        return if (bytes.size > maxBytes) null else bytes.toString(Charsets.UTF_8)
    }

    private suspend fun get(path: String, maxBodyBytes: Int? = null): GitHubResult<Raw> =
        when (val t = send(HttpMethod.Get, path, maxBodyBytes = maxBodyBytes)) {
            is Transport.Ok -> classify(t.raw)
            is Transport.Error -> GitHubResult.Failure(GitHubFailureKind.NETWORK, t.message)
            is Transport.TooLarge -> GitHubResult.Failure(GitHubFailureKind.TOO_LARGE, GitHubFailureKind.TOO_LARGE.code)
        }

    private suspend fun mutate(
        method: HttpMethod,
        operation: String,
        path: String,
        body: JsonObject,
        unprocessableIsConflict: Boolean = false,
    ): GitHubResult<Raw> = when (val t = send(method, path, body, retryGet = false)) {
        is Transport.Ok -> {
            val r = t.raw
            if (r.status in 200..299) {
                GitHubResult.Success(r)
            } else if (r.status == 422 && unprocessableIsConflict) {
                GitHubResult.Failure(GitHubFailureKind.CONFLICT, GitHubFailureKind.CONFLICT.code, r.status)
            } else {
                classify(r)
            }
        }
        // A POST that may have reached the server is never re-sent.
        is Transport.Error -> GitHubResult.Unknown(operation, t.message)
        is Transport.TooLarge -> GitHubResult.Unknown(operation, "response too large")
    }

    private fun classify(r: Raw): GitHubResult<Raw> = when {
        r.status == 401 -> GitHubResult.Failure(GitHubFailureKind.AUTH, GitHubFailureKind.AUTH.code, r.status)
        r.status == 403 -> GitHubResult.Failure(GitHubFailureKind.PERMISSION, GitHubFailureKind.PERMISSION.code, r.status)
        r.status == 404 -> GitHubResult.Failure(GitHubFailureKind.NOT_FOUND, GitHubFailureKind.NOT_FOUND.code, r.status)
        r.status == 409 -> GitHubResult.Failure(GitHubFailureKind.CONFLICT, GitHubFailureKind.CONFLICT.code, r.status)
        r.status == 429 -> GitHubResult.Failure(GitHubFailureKind.RATE_LIMITED, GitHubFailureKind.RATE_LIMITED.code, r.status)
        r.status in 300..399 -> GitHubResult.Failure(GitHubFailureKind.REDIRECT, GitHubFailureKind.REDIRECT.code, r.status)
        r.status == 422 -> GitHubResult.Failure(GitHubFailureKind.VALIDATION, GitHubFailureKind.VALIDATION.code, r.status)
        r.status in 500..599 -> GitHubResult.Failure(GitHubFailureKind.SERVER_ERROR, GitHubFailureKind.SERVER_ERROR.code, r.status)
        r.status in 200..299 -> GitHubResult.Success(r)
        else -> GitHubResult.Failure(GitHubFailureKind.VALIDATION, GitHubFailureKind.VALIDATION.code, r.status)
    }

    private fun parse(raw: String): kotlinx.serialization.json.JsonElement? =
        runCatching { json.parseToJsonElement(raw) }.getOrNull()

    private fun protocol(what: String) = GitHubResult.Failure(GitHubFailureKind.PROTOCOL, "unexpected response shape: $what")

    private fun mismatch() = GitHubResult.Failure(GitHubFailureKind.IDENTITY_MISMATCH, GitHubFailureKind.IDENTITY_MISMATCH.code)

    private fun validation(reason: String) =
        GitHubResult.Failure(GitHubFailureKind.VALIDATION, "${GitHubFailureKind.VALIDATION.code}:$reason")

    private fun JsonObject.str(vararg path: String): String? {
        var cur: kotlinx.serialization.json.JsonElement = this
        for (p in path) cur = (cur as? JsonObject)?.get(p) ?: return null
        return (cur as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.nestedLong(vararg path: String): Long? {
        var cur: JsonObject = this
        for (i in 0 until path.size - 1) {
            cur = cur[path[i]] as? JsonObject ?: return null
        }
        return (cur[path.last()] as? JsonPrimitive)?.longOrNull
    }

    private fun repoPath(repo: RepoRef) = "/repos/${repo.owner}/${repo.repo}"

    private fun requireSha(sha: String) = require(SHA40.matches(sha)) { "sha must be 40 lowercase hex chars: $sha" }

    private fun refPath(branch: String): String =
        branch.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    private fun sameRepo(fullName: String?, repo: RepoRef) =
        fullName != null && fullName.equals(repo.toString(), ignoreCase = true)

    // ---- branches ----

    override suspend fun getBranch(repo: RepoRef, branch: String): GitHubResult<BranchInfo?> =
        when (val r = get("${repoPath(repo)}/branches/${refPath(branch)}")) {
            is GitHubResult.Success -> {
                val o = parse(r.value.body) as? JsonObject ?: return protocol("branch")
                val name = o.str("name") ?: return protocol("branch.name")
                val sha = o.str("commit", "id")?.takeIf { SHA40.matches(it) } ?: return protocol("branch.commit.id")
                if (name != branch) mismatch() else GitHubResult.Success(BranchInfo(repo, name, sha))
            }
            is GitHubResult.Failure ->
                if (r.kind == GitHubFailureKind.NOT_FOUND) GitHubResult.Success(null) else r
            is GitHubResult.Unknown -> r
        }

    /**
     * Gitea's `POST /branches` accepts only a branch name (or tag) as `old_branch_name`, not a commit SHA, so the branch is created with
     * `git push` from the exact base commit. The token goes through the same temporary credential file as [commitFiles].
     */
    override suspend fun createBranch(repo: RepoRef, branch: String, baseSha: String): GitHubResult<BranchInfo> {
        requireSha(baseSha)
        return when (val c = git.createBranch(repo, branch, baseSha)) {
            is GitHubResult.Failure -> if (c.kind == GitHubFailureKind.CONFLICT) {
                // A branch that appeared in between: read it back and report it as it is.
                getBranch(repo, branch).let { g ->
                    when (g) {
                        is GitHubResult.Success -> g.value?.let { GitHubResult.Success(it) } ?: c
                        is GitHubResult.Failure -> g
                        is GitHubResult.Unknown -> g
                    }
                }
            } else {
                c
            }
            is GitHubResult.Unknown -> c
            is GitHubResult.Success -> c
        }
    }

    override suspend fun ensureRunBranch(repo: RepoRef, runId: String, baseSha: String): GitHubResult<EnsuredBranch> {
        val name = RunBranch.name(runId)
        when (val existing = getBranch(repo, name)) {
            is GitHubResult.Success -> existing.value?.let { return GitHubResult.Success(EnsuredBranch(it, created = false)) }
            is GitHubResult.Failure -> return existing
            is GitHubResult.Unknown -> return existing
        }
        return when (val c = createBranch(repo, name, baseSha)) {
            is GitHubResult.Success -> GitHubResult.Success(EnsuredBranch(c.value, created = true))
            is GitHubResult.Failure ->
                if (c.kind == GitHubFailureKind.CONFLICT) {
                    when (val g = getBranch(repo, name)) {
                        is GitHubResult.Success -> g.value?.let { GitHubResult.Success(EnsuredBranch(it, created = false)) } ?: c
                        is GitHubResult.Failure -> g
                        is GitHubResult.Unknown -> g
                    }
                } else {
                    c
                }
            is GitHubResult.Unknown ->
                when (val g = getBranch(repo, name)) {
                    is GitHubResult.Success -> g.value?.let { GitHubResult.Success(EnsuredBranch(it, created = false)) } ?: c
                    else -> c
                }
        }
    }

    // ---- pull requests ----

    override suspend fun findPullRequestsByHead(repo: RepoRef, headBranch: String): GitHubResult<List<PullRequest>> {
        val out = mutableListOf<PullRequest>()
        for (page in 1..config.maxPages) {
            val head = java.net.URLEncoder.encode(headBranch, "UTF-8").replace("+", "%20")
            val raw = when (val r = get("${repoPath(repo)}/pulls?state=all&head=$head&limit=50&page=$page")) {
                is GitHubResult.Success -> r.value.body
                is GitHubResult.Failure -> return r
                is GitHubResult.Unknown -> return r
            }
            val arr = parse(raw) as? JsonArray ?: return protocol("pulls list")
            for (el in arr) {
                val o = el as? JsonObject ?: return protocol("pull item")
                val pr = when (val p = parsePr(repo, o)) {
                    is GitHubResult.Success -> p.value
                    is GitHubResult.Failure -> return p
                    is GitHubResult.Unknown -> return p
                }
                // Gitea's head filter is verified, never trusted (as on GitHub). For a merged PR whose branch was deleted the head
                // ref becomes refs/pull/N/head; the label keeps the original branch name.
                val label = o.str("head", "label")
                if (pr.headRef != headBranch && label != headBranch) return mismatch()
                out += pr
            }
            if (arr.size < 50) return GitHubResult.Success(out)
        }
        return GitHubResult.Failure(GitHubFailureKind.PROTOCOL, "too many pages of pull requests for head $headBranch")
    }

    override suspend fun ensurePullRequest(repo: RepoRef, request: CreatePullRequest): GitHubResult<EnsuredPullRequest> {
        suspend fun lookup(): GitHubResult<EnsuredPullRequest?> =
            when (val f = findPullRequestsByHead(repo, request.head)) {
                is GitHubResult.Failure -> f
                is GitHubResult.Unknown -> f
                is GitHubResult.Success -> adoptOwnPullRequest(request, f.value)
            }
        when (val l = lookup()) {
            is GitHubResult.Failure -> return l
            is GitHubResult.Unknown -> return l
            is GitHubResult.Success -> l.value?.let { return GitHubResult.Success(it) }
        }
        return when (val c = createPullRequest(repo, request)) {
            is GitHubResult.Success -> GitHubResult.Success(EnsuredPullRequest(c.value, created = true))
            is GitHubResult.Failure ->
                if (c.kind == GitHubFailureKind.CONFLICT) {
                    when (val l = lookup()) {
                        is GitHubResult.Success -> l.value?.let { GitHubResult.Success(it) } ?: c
                        is GitHubResult.Failure -> l
                        is GitHubResult.Unknown -> l
                    }
                } else {
                    c
                }
            is GitHubResult.Unknown ->
                when (val l = lookup()) {
                    is GitHubResult.Success -> l.value?.let { GitHubResult.Success(it) } ?: c
                    is GitHubResult.Failure -> if (l.kind in IDENTITY_DECISIONS) l else c
                    is GitHubResult.Unknown -> c
                }
        }
    }

    override suspend fun createPullRequest(repo: RepoRef, request: CreatePullRequest): GitHubResult<PullRequest> {
        requireSha(request.headSha)
        val body = buildJsonObject {
            // Gitea has no draft flag on creation; a "Draft:" prefix is how it recognises a draft.
            put("title", if (request.draft) "Draft: ${request.title}" else request.title)
            put("head", request.head)
            put("base", request.base)
            put("body", request.renderedBody())
        }
        return when (val r = mutate(HttpMethod.Post, "createPullRequest", "${repoPath(repo)}/pulls", body, unprocessableIsConflict = true)) {
            is GitHubResult.Success -> {
                val o = parse(r.value.body) as? JsonObject ?: return protocol("pr")
                when (val pr = parsePr(repo, o)) {
                    is GitHubResult.Success ->
                        if (pr.value.headRef != request.head && o.str("head", "label") != request.head) mismatch()
                        else if (pr.value.headSha != request.headSha) mismatch()
                        else pr
                    else -> pr
                }
            }
            is GitHubResult.Failure -> r
            is GitHubResult.Unknown -> r
        }
    }

    private fun adoptOwnPullRequest(request: CreatePullRequest, prs: List<PullRequest>): GitHubResult<EnsuredPullRequest?> {
        val foreign = prs.firstOrNull { !it.hasMarker(request.runId) }
        if (foreign != null) {
            return GitHubResult.Failure(
                GitHubFailureKind.FOREIGN_OBJECT,
                "PR #${foreign.number} on ${request.head} lacks marker ${RunBranch.marker(request.runId)}; isolating",
            )
        }
        val open = prs.filter { it.state == PullRequestState.OPEN }
        if (open.isEmpty()) {
            return GitHubResult.Success(prs.maxByOrNull { it.number }?.let { EnsuredPullRequest(it, created = false) })
        }
        val matching = open.filter { it.headSha == request.headSha && it.baseRef == request.base }
        return when (matching.size) {
            0 -> mismatch()
            1 -> GitHubResult.Success(EnsuredPullRequest(matching.single(), created = false))
            else -> GitHubResult.Failure(GitHubFailureKind.CONFLICT, "multiple open PRs match this run; refusing to choose")
        }
    }

    private fun parsePr(repo: RepoRef, o: JsonObject): GitHubResult<PullRequest> {
        val number = o.long("number")?.toInt() ?: return protocol("pr.number")
        // A merged PR whose branch was deleted reports refs/pull/N/head; the label keeps the original branch name.
        val headRef = (o.str("head", "ref") ?: return protocol("pr.head.ref"))
            .takeUnless { it.startsWith("refs/pull/") } ?: o.str("head", "label") ?: return protocol("pr.head.ref")
        val headSha = o.str("head", "sha")?.takeIf { SHA40.matches(it) } ?: return protocol("pr.head.sha")
        val baseRef = o.str("base", "ref") ?: return protocol("pr.base.ref")
        val baseRepo = o.str("base", "repo", "full_name") ?: return protocol("pr.base.repo.full_name")
        if (!sameRepo(baseRepo, repo)) return mismatch()
        val state = when (o.str("state")) {
            "open" -> PullRequestState.OPEN
            "closed" -> PullRequestState.CLOSED
            else -> return protocol("pr.state")
        }
        return GitHubResult.Success(
            PullRequest(
                repo = repo,
                number = number,
                state = state,
                merged = (o["merged"] as? JsonPrimitive)?.booleanOrNull ?: (o.str("merged_at") != null),
                draft = (o["draft"] as? JsonPrimitive)?.booleanOrNull ?: false,
                headRef = headRef,
                headSha = headSha,
                baseRef = baseRef,
                body = o.str("body") ?: "",
                htmlUrl = o.str("html_url") ?: "",
                // Gitea に GitHub の node id は無い。Run の束縛と自動マージは node id で PR を照合するため、
                // repository と PR 番号から安定した識別子を作る (同じ PR なら常に同じ値)。
                nodeId = "forgejo:$repo#$number",
                baseRepositoryId = o.nestedLong("base", "repo", "id"),
                mergeCommitSha = o.str("merge_commit_sha")?.takeIf { SHA40.matches(it) },
                authorId = o.nestedLong("user", "id"),
                labels = (o["labels"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.str("name") },
            ),
        )
    }

    // ---- checks / status ----

    override suspend fun getCheckRuns(repo: RepoRef, sha: String): GitHubResult<CheckRunsSummary> {
        requireSha(sha)
        val runs = mutableListOf<CheckRun>()
        var complete = false
        for (page in 1..config.maxPages) {
            val raw = when (val r = get("${repoPath(repo)}/commits/$sha/statuses?limit=100&page=$page")) {
                is GitHubResult.Success -> r.value.body
                is GitHubResult.Failure -> return r
                is GitHubResult.Unknown -> return r
            }
            val arr = parse(raw) as? JsonArray ?: return protocol("statuses")
            for (el in arr) {
                val s = el as? JsonObject ?: return protocol("status")
                val context = s.str("context") ?: return protocol("status.context")
                val state = s.str("status") ?: return protocol("status.status")
                runs += CheckRun(
                    id = s.long("id") ?: return protocol("status.id"),
                    name = checkName(context),
                    headSha = sha,
                    status = if (state == "pending") "in_progress" else "completed",
                    conclusion = when (state) {
                        "success" -> CheckConclusion.SUCCESS
                        "failure", "error" -> CheckConclusion.FAILURE
                        "warning" -> CheckConclusion.NEUTRAL
                        "pending" -> null
                        else -> CheckConclusion.OTHER
                    },
                    startedAt = s.str("created_at")?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() },
                )
            }
            if (arr.size < 100) {
                // Gitea gives no total; a page shorter than the limit is the end of the list.
                complete = true
                break
            }
        }
        // Gitea の `/statuses` は GitHub の check runs と違い「context ごとの更新履歴」を返す。
        // 同じ context が pending → failure と複数行並ぶため、最新 (id が最大) の 1 件だけを使う。
        // これを畳まないと、古い pending が残って CI が永久に待ち状態になる。
        val latest = LinkedHashMap<String, CheckRun>()
        for (run in runs) {
            val current = latest[run.name]
            if (current == null || run.id > current.id) latest[run.name] = run
        }
        val currentRuns = latest.values.toList()
        return GitHubResult.Success(CheckRunsSummary(sha, currentRuns, currentRuns.size, complete = complete))
    }

    /**
     * Gitea names a commit status `"<workflow> / <job> (<event>)"`. The port speaks GitHub check-run names, which are the job name
     * (`test`, `build`), so the workflow prefix and the event suffix are removed. A plain context is returned as it is.
     */
    private fun checkName(context: String): String =
        context.removeSuffix(" (pull_request)").removeSuffix(" (push)").substringAfterLast(" / ")

    // ---- commits ----

    override suspend fun commitFiles(repo: RepoRef, request: CommitFilesRequest): GitHubResult<CommittedFiles> {
        CommitFilesPolicy.violation(request, config.commitFiles)?.let { return validation(it) }
        return git.commitFiles(repo, request)
    }

    // ---- read-only ----

    override suspend fun listTree(repo: RepoRef, ref: String): GitHubResult<RepoTree> {
        if (!isValidRef(ref)) return validation("ref")
        val entries = mutableListOf<TreeEntry>()
        var sha: String? = null
        var total = 0
        for (page in 1..TREE_PAGES) {
            val raw = when (val r = get("${repoPath(repo)}/git/trees/$ref?recursive=true&per_page=1000&page=$page")) {
                is GitHubResult.Success -> r.value.body
                is GitHubResult.Failure -> return r
                is GitHubResult.Unknown -> return r
            }
            val o = parse(raw) as? JsonObject ?: return protocol("tree")
            sha = o.str("sha")?.takeIf { SHA40.matches(it) } ?: return protocol("tree.sha")
            total = o.long("total_count")?.toInt() ?: return protocol("tree.total_count")
            val arr = o["tree"] as? JsonArray ?: return protocol("tree")
            for (el in arr) {
                val e = el as? JsonObject ?: return protocol("tree[]")
                val path = e.str("path") ?: return protocol("tree[].path")
                val type = when (e.str("type")) {
                    "blob" -> TreeEntryType.BLOB
                    "tree" -> TreeEntryType.TREE
                    "commit" -> TreeEntryType.COMMIT
                    else -> return protocol("tree[].type")
                }
                entries += TreeEntry(
                    path = path,
                    type = type,
                    mode = e.str("mode") ?: return protocol("tree[].mode"),
                    sizeBytes = e.long("size"),
                    sha = e.str("sha")?.takeIf { SHA40.matches(it) },
                )
            }
            if (entries.size >= total || arr.isEmpty()) break
        }
        if (sha == null) return protocol("tree.sha")
        if (entries.size < total) return GitHubResult.Failure(GitHubFailureKind.TREE_TRUNCATED, GitHubFailureKind.TREE_TRUNCATED.code)
        return GitHubResult.Success(RepoTree(sha, entries, truncated = false))
    }

    override suspend fun listTreeAt(repo: RepoRef, commitSha: String): GitHubResult<RepoTree> =
        if (!SHA40.matches(commitSha)) validation("sha") else listTree(repo, commitSha)

    override suspend fun getPullRequestDiff(repo: RepoRef, number: Int, maxBytes: Int): GitHubResult<String> {
        val r = when (val t = send(HttpMethod.Get, "${repoPath(repo)}/pulls/$number.diff", maxBodyBytes = maxBytes, accept = "text/plain")) {
            is Transport.Ok -> t.raw
            is Transport.Error -> return GitHubResult.Failure(GitHubFailureKind.NETWORK, t.message)
            is Transport.TooLarge -> return GitHubResult.Failure(GitHubFailureKind.TOO_LARGE, GitHubFailureKind.TOO_LARGE.code)
        }
        return when {
            r.status in 200..299 -> GitHubResult.Success(r.body)
            else -> when (val c = classify(r)) {
                is GitHubResult.Failure -> c
                else -> protocol("diff")
            }
        }
    }

    // ---- compare / commits ----

    override suspend fun getBehindBy(repo: RepoRef, base: String, headSha: String): GitHubResult<Int> {
        if (!isValidRef(base) || !SHA40.matches(headSha)) return validation("compare")
        // Commits in base that head does not have: compare head...base.
        return compareCount(repo, headSha, base)
    }

    override suspend fun getAheadBy(repo: RepoRef, baseSha: String, headSha: String): GitHubResult<Int> {
        if (!SHA40.matches(baseSha) || !SHA40.matches(headSha)) return validation("compare")
        return compareCount(repo, baseSha, headSha)
    }

    private suspend fun compareCount(repo: RepoRef, base: String, head: String): GitHubResult<Int> {
        val raw = when (val g = get("${repoPath(repo)}/compare/$base...$head")) {
            is GitHubResult.Success -> g.value.body
            is GitHubResult.Failure -> return g
            is GitHubResult.Unknown -> return g
        }
        val o = parse(raw) as? JsonObject ?: return protocol("compare")
        val prim = o["total_commits"] as? JsonPrimitive ?: return protocol("compare.total_commits")
        if (prim.isString) return protocol("compare.total_commits")
        val count = prim.content.toIntOrNull()?.takeIf { it >= 0 } ?: return protocol("compare.total_commits")
        return GitHubResult.Success(count)
    }

    override suspend fun getCommitParents(repo: RepoRef, sha: String): GitHubResult<List<String>> {
        if (!SHA40.matches(sha)) return validation("sha")
        val raw = when (val g = get("${repoPath(repo)}/git/commits/$sha")) {
            is GitHubResult.Success -> g.value.body
            is GitHubResult.Failure -> return g
            is GitHubResult.Unknown -> return g
        }
        val o = parse(raw) as? JsonObject ?: return protocol("commit")
        if (o.str("sha") != sha) return mismatch()
        val arr = o["parents"] as? JsonArray ?: return protocol("commit.parents")
        val parents = ArrayList<String>(arr.size)
        for (el in arr) {
            parents += (el as? JsonObject)?.str("sha")?.takeIf { SHA40.matches(it) } ?: return protocol("commit.parents[].sha")
        }
        return GitHubResult.Success(parents)
    }

    override suspend fun mergeBaseOf(repo: RepoRef, a: String, b: String): GitHubResult<String> {
        if (!SHA40.matches(a) || !SHA40.matches(b)) return validation("sha")
        return git.mergeBase(repo, a, b)
    }

    // ---- branch update / merge ----

    override suspend fun updatePrBranch(repo: RepoRef, number: Int, expectedHeadSha: String): GitHubResult<Unit> {
        if (!SHA40.matches(expectedHeadSha)) return validation("expected_head_sha")
        val body = buildJsonObject { put("style", "rebase") }
        return when (val m = mutate(HttpMethod.Post, "updatePrBranch", "${repoPath(repo)}/pulls/$number/update", body, unprocessableIsConflict = true)) {
            is GitHubResult.Success -> GitHubResult.Success(Unit)
            is GitHubResult.Failure -> if (m.status == 405) GitHubResult.Failure(GitHubFailureKind.CONFLICT, GitHubFailureKind.CONFLICT.code, m.status) else m
            is GitHubResult.Unknown -> m
        }
    }

    override suspend fun squashMerge(repo: RepoRef, number: Int, expectedHeadSha: String): GitHubResult<String?> {
        if (!SHA40.matches(expectedHeadSha)) return validation("expected_head_sha")
        val body = buildJsonObject {
            put("Do", "squash")
            put("head_commit_id", expectedHeadSha)
        }
        val merged = when (val m = mutate(HttpMethod.Post, "squashMerge", "${repoPath(repo)}/pulls/$number/merge", body, unprocessableIsConflict = true)) {
            is GitHubResult.Success -> m
            is GitHubResult.Failure -> return if (m.status == 405) {
                GitHubResult.Failure(GitHubFailureKind.VALIDATION, GitHubFailureKind.VALIDATION.code, m.status)
            } else {
                m
            }
            is GitHubResult.Unknown -> return m
        }
        // Gitea's merge response body is not stable across versions; read the pull request back for the merge commit.
        val pr = when (val r = get("${repoPath(repo)}/pulls/$number")) {
            is GitHubResult.Success -> parsePr(repo, parse(r.value.body) as? JsonObject ?: return protocol("pr"))
            is GitHubResult.Failure -> r
            is GitHubResult.Unknown -> r
        }
        return when (pr) {
            is GitHubResult.Success ->
                if (pr.value.merged) GitHubResult.Success(pr.value.mergeCommitSha) else GitHubResult.Failure(GitHubFailureKind.CONFLICT, "merge not confirmed")
            is GitHubResult.Failure -> if (merged.value.status == 200) GitHubResult.Success(null) else pr
            is GitHubResult.Unknown -> pr
        }
    }

    // ---- delegated methods (the Gitea shapes match GitHub's) ----

    override suspend fun getPullRequest(repo: RepoRef, number: Int): GitHubResult<PullRequest> =
        when (val r = get("${repoPath(repo)}/pulls/$number")) {
            is GitHubResult.Success -> {
                val o = parse(r.value.body) as? JsonObject ?: return protocol("pr")
                if (o.long("number")?.toInt() != number) mismatch() else parsePr(repo, o)
            }
            is GitHubResult.Failure -> r
            is GitHubResult.Unknown -> r
        }

    /** Gitea names a status's state `status`, not `state`; the aggregate shape is otherwise GitHub's. */
    override suspend fun getCombinedStatus(repo: RepoRef, sha: String): GitHubResult<CombinedStatus> {
        requireSha(sha)
        val raw = when (val r = get("${repoPath(repo)}/commits/$sha/status")) {
            is GitHubResult.Success -> r.value.body
            is GitHubResult.Failure -> return r
            is GitHubResult.Unknown -> return r
        }
        val o = parse(raw) as? JsonObject ?: return protocol("status")
        if (o.str("sha") != sha) return mismatch()
        if (!sameRepo(o.str("repository", "full_name"), repo)) return mismatch()
        val contexts = (o["statuses"] as? JsonArray)?.associate {
            val s = it as? JsonObject ?: return protocol("status")
            (s.str("context") ?: return protocol("status context")) to
                (s.str("status") ?: return protocol("status status"))
        } ?: emptyMap()
        return GitHubResult.Success(CombinedStatus(sha, o.str("state") ?: return protocol("status.state"), contexts))
    }

    /** Gitea's review states are `COMMENT` / `REQUEST_CHANGES`; the port speaks GitHub's `COMMENTED` / `CHANGES_REQUESTED`. */
    override suspend fun getReviews(repo: RepoRef, number: Int): GitHubResult<List<Review>> {
        val out = mutableListOf<Review>()
        for (page in 1..config.maxPages) {
            val raw = when (val r = get("${repoPath(repo)}/pulls/$number/reviews?limit=50&page=$page")) {
                is GitHubResult.Success -> r.value.body
                is GitHubResult.Failure -> return r
                is GitHubResult.Unknown -> return r
            }
            val arr = parse(raw) as? JsonArray ?: return protocol("reviews")
            for (el in arr) {
                val o = el as? JsonObject ?: return protocol("review")
                // Verify the review is about this pull request when the response names it.
                val url = o.str("pull_request_url")
                if (url != null && !url.endsWith("/pulls/$number", ignoreCase = true)) return mismatch()
                out += Review(
                    id = o.long("id") ?: return protocol("review id"),
                    reviewer = o.str("user", "login") ?: "",
                    state = when (val state = o.str("state") ?: return protocol("review state")) {
                        "REQUEST_CHANGES" -> "CHANGES_REQUESTED"
                        "COMMENT" -> "COMMENTED"
                        else -> state
                    },
                    commitId = o.str("commit_id"),
                )
            }
            if (arr.size < 50) return GitHubResult.Success(out)
        }
        return GitHubResult.Failure(GitHubFailureKind.PROTOCOL, "too many pages of reviews")
    }

    override suspend fun readFile(repo: RepoRef, ref: String, path: String, maxBytes: Int): GitHubResult<RepoFileContent?> =
        delegate.readFile(repo, ref, path, maxBytes)

    override suspend fun createPullRequestComment(repo: RepoRef, number: Int, body: String): GitHubResult<Long> =
        delegate.createPullRequestComment(repo, number, body)

    override suspend fun createIssue(repo: RepoRef, request: CreateIssue): GitHubResult<Long> =
        delegate.createIssue(repo, request)

    override suspend fun getIssue(repo: RepoRef, number: Long): GitHubResult<GitHubIssue> =
        delegate.getIssue(repo, number)

    /**
     * Gitea reports `mergeable` but no `mergeable_state`. The auto-merge gate asks for `clean`; GitHub means "mergeable and nothing
     * blocks the merge". Kivra verifies required checks and reviews itself, so a mergeable pull request is reported as `clean`.
     */
    override suspend fun getPrRebaseView(repo: RepoRef, number: Int): GitHubResult<PrRebaseView> {
        val raw = when (val r = get("${repoPath(repo)}/pulls/$number")) {
            is GitHubResult.Success -> r.value.body
            is GitHubResult.Failure -> return r
            is GitHubResult.Unknown -> return r
        }
        val o = parse(raw) as? JsonObject ?: return protocol("pr")
        if (o.long("number")?.toInt() != number) return mismatch()
        val mergeable = (o["mergeable"] as? JsonPrimitive)?.booleanOrNull
        val state = o.str("mergeable_state") ?: when (mergeable) {
            true -> "clean"
            false -> "dirty"
            null -> null
        }
        return parsePr(repo, o).map { PrRebaseView(it, state, mergeable) }
    }

    override suspend fun getCompareFiles(repo: RepoRef, base: String, head: String): GitHubResult<List<ComparedFile>> =
        delegate.getCompareFiles(repo, base, head)

    override suspend fun listPullRequestFiles(repo: RepoRef, number: Int): GitHubResult<PullRequestFiles> =
        when (val r = delegate.listPullRequestFiles(repo, number)) {
            is GitHubResult.Success -> GitHubResult.Success(
                r.value.copy(files = r.value.files.map { it.copy(status = fileStatus(it.status)) }),
            )
            else -> r
        }

    override suspend fun closePullRequest(repo: RepoRef, number: Int): GitHubResult<Unit> =
        delegate.closePullRequest(repo, number)

    override suspend fun updateHeadMarker(repo: RepoRef, number: Int, headSha: String): GitHubResult<Unit> =
        delegate.updateHeadMarker(repo, number, headSha)

    /**
     * Gitea names a modified file `changed`, while GitHub and the auto-merge decision use `modified`. Without this the automatic merge
     * refuses every pull request that edits a file (STATUS_NOT_ALLOWED) instead of only refusing deleted, renamed and copied ones.
     */
    private fun fileStatus(status: String): String = if (status == "changed") "modified" else status

    /** A non-reversible fingerprint for diagnostics: the first 12 hex chars of SHA-256. Never the token itself. */
    private fun tokenFingerprint(token: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(12)

    private fun isValidRef(ref: String): Boolean =
        SHA40.matches(ref) || (
            ref.isNotEmpty() && ref.length <= 255 &&
                ref.none { it.code < 0x20 || it.code == 0x7f } &&
                ref.split('/').none { it.isEmpty() || it == "." || it == ".." }
            )

    private companion object {
        val logger = org.slf4j.LoggerFactory.getLogger(ForgejoAdapter::class.java)
        val SHA40 = Regex("[0-9a-f]{40}")
        val IDENTITY_DECISIONS = setOf(
            GitHubFailureKind.FOREIGN_OBJECT,
            GitHubFailureKind.IDENTITY_MISMATCH,
            GitHubFailureKind.NOT_FOUND,
            GitHubFailureKind.VALIDATION,
            GitHubFailureKind.PROTOCOL,
        )
        const val TREE_PAGES = 50
    }
}

/**
 * The git side of the Forgejo adapter. Forgejo has no API to write a commit with several files at once (the Contents API writes one file
 * per commit), so a run's change set is committed with the `git` binary. The token is passed through a temporary credential file that is
 * removed afterwards; it never appears in argv or logs.
 */
class ForgejoGit(
    private val tokens: TokenProvider,
    private val apiBase: String,
    private val gitBin: String = "git",
    private val workRoot: java.nio.file.Path = java.nio.file.Path.of(System.getProperty("java.io.tmpdir")),
) {
    private val timeoutSeconds = 120L

    fun commitFiles(repo: RepoRef, request: CommitFilesRequest): GitHubResult<CommittedFiles> {
        val dir = java.nio.file.Files.createTempDirectory(workRoot, "kivra-git-")
        // A temporary credential store; the token never goes into argv.
        val credentialFile = java.nio.file.Files.createTempFile(workRoot, "kivra-cred-", ".txt")
        return try {
            val token = runBlockingToken()
            java.nio.file.Files.writeString(
                credentialFile,
                "https://x-access-token:${token}@${java.net.URI(apiBase).host}\n",
            )
            setOwnerOnly(credentialFile)
            val helper = "store --file=${credentialFile.toAbsolutePath()}"
            val url = cloneUrl(repo)
            if (!exec(listOf(gitBin, "-c", "credential.helper=$helper", "clone", "--quiet", "--depth=1", "--branch", request.branch, url, dir.toString()), null)) {
                return GitHubResult.Unknown("commitFiles", "clone failed")
            }
            val head = revParse(dir, "HEAD") ?: return GitHubResult.Failure(GitHubFailureKind.PROTOCOL, "no head")
            if (head != request.expectedHeadSha) return GitHubResult.Failure(GitHubFailureKind.CONFLICT, GitHubFailureKind.CONFLICT.code)

            for (change in request.changes) {
                val target = dir.resolve(change.path).normalize()
                if (!target.startsWith(dir)) return GitHubResult.Failure(GitHubFailureKind.VALIDATION, "path escapes")
                when (change) {
                    is FileWrite.Write -> {
                        java.nio.file.Files.createDirectories(target.parent)
                        java.nio.file.Files.write(target, change.content)
                    }
                    is FileWrite.Delete -> java.nio.file.Files.deleteIfExists(target)
                }
            }
            if (!exec(listOf(gitBin, "-C", dir.toString(), "add", "-A"), null)) {
                return GitHubResult.Unknown("commitFiles", "add failed")
            }
            val changed = exec(listOf(gitBin, "-C", dir.toString(), "diff", "--cached", "--quiet"), null) == false
            val commit = if (changed) {
                if (!exec(
                        listOf(
                            gitBin, "-C", dir.toString(), "-c", "user.name=kivra-bot", "-c", "user.email=kivra-bot@kigawa.net",
                            "commit", "--quiet", "-m", request.message,
                        ),
                        null,
                    )
                ) {
                    return GitHubResult.Unknown("commitFiles", "commit failed")
                }
                revParse(dir, "HEAD") ?: return GitHubResult.Failure(GitHubFailureKind.PROTOCOL, "no commit")
            } else {
                head
            }
            if (changed) {
                if (!exec(listOf(gitBin, "-c", "credential.helper=$helper", "-C", dir.toString(), "push", "--quiet", "origin", "HEAD:refs/heads/${request.branch}"), null)) {
                    // A rejected (non-fast-forward) push is a conflict; the ref is not moved by us.
                    val now = tryReadRemoteHead(repo, request.branch)
                    return when (now) {
                        request.expectedHeadSha -> GitHubResult.Failure(GitHubFailureKind.NOT_APPLIED, GitHubFailureKind.NOT_APPLIED.code)
                        commit -> GitHubResult.Success(CommittedFiles(commit, revParse(dir, "HEAD^{tree}") ?: "", created = true))
                        null -> GitHubResult.Unknown("commitFiles", "push outcome unknown")
                        else -> GitHubResult.Failure(GitHubFailureKind.CONFLICT, GitHubFailureKind.CONFLICT.code)
                    }
                }
            }
            GitHubResult.Success(CommittedFiles(commit, revParse(dir, "HEAD^{tree}") ?: "", created = changed))
        } catch (e: Exception) {
            GitHubResult.Unknown("commitFiles", "git failure (${e::class.simpleName})")
        } finally {
            runCatching { java.nio.file.Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) } }
            runCatching { java.nio.file.Files.deleteIfExists(credentialFile) }
        }
    }

    /**
     * Creates [branch] at [baseSha] with `git push` (Gitea's branch API takes no SHA). A rejected push usually means the branch already
     * exists; the caller reads it back.
     */
    fun createBranch(repo: RepoRef, branch: String, baseSha: String): GitHubResult<BranchInfo> {
        val dir = java.nio.file.Files.createTempDirectory(workRoot, "kivra-branch-")
        val credentialFile = java.nio.file.Files.createTempFile(workRoot, "kivra-cred-", ".txt")
        return try {
            val token = runBlockingToken()
            java.nio.file.Files.writeString(credentialFile, "https://x-access-token:$token@${java.net.URI(apiBase).host}\n")
            setOwnerOnly(credentialFile)
            val helper = "store --file=${credentialFile.toAbsolutePath()}"
            val url = cloneUrl(repo)
            if (!exec(listOf(gitBin, "init", "--quiet", dir.toString()), null)) {
                return GitHubResult.Unknown("createBranch", "init failed")
            }
            if (!exec(listOf(gitBin, "-c", "credential.helper=$helper", "-C", dir.toString(), "fetch", "--quiet", "--depth=1", url, baseSha), null)) {
                return GitHubResult.Failure(GitHubFailureKind.NETWORK, "fetch of base commit failed")
            }
            val fetched = revParse(dir, "FETCH_HEAD")
            if (fetched != baseSha) return GitHubResult.Failure(GitHubFailureKind.PROTOCOL, "fetched head is not the base")
            if (!exec(
                    listOf(
                        gitBin, "-c", "credential.helper=$helper", "-C", dir.toString(),
                        "push", "--quiet", url, "$baseSha:refs/heads/$branch",
                    ),
                    null,
                )
            ) {
                return GitHubResult.Failure(GitHubFailureKind.CONFLICT, GitHubFailureKind.CONFLICT.code)
            }
            GitHubResult.Success(BranchInfo(repo, branch, baseSha))
        } catch (e: Exception) {
            GitHubResult.Unknown("createBranch", "git failure (${e::class.simpleName})")
        } finally {
            runCatching { java.nio.file.Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) } }
            runCatching { java.nio.file.Files.deleteIfExists(credentialFile) }
        }
    }

    fun mergeBase(repo: RepoRef, a: String, b: String): GitHubResult<String> {
        val dir = java.nio.file.Files.createTempDirectory(workRoot, "kivra-mergebase-")
        val credentialFile = java.nio.file.Files.createTempFile(workRoot, "kivra-cred-", ".txt")
        return try {
            val token = runBlockingToken()
            java.nio.file.Files.writeString(credentialFile, "https://x-access-token:${token}@${java.net.URI(apiBase).host}\n")
            setOwnerOnly(credentialFile)
            val helper = "store --file=${credentialFile.toAbsolutePath()}"
            val url = cloneUrl(repo)
            // A blobless clone is small and has the history both commits need.
            if (!exec(listOf(gitBin, "-c", "credential.helper=$helper", "clone", "--quiet", "--filter=blob:none", "--no-checkout", url, dir.toString()), null)) {
                return GitHubResult.Failure(GitHubFailureKind.NETWORK, "clone failed")
            }
            val out = run(listOf(gitBin, "-C", dir.toString(), "merge-base", a, b), null)
                ?: return GitHubResult.Failure(GitHubFailureKind.NOT_FOUND, "no merge base")
            val sha = out.trim()
            if (!Regex("[0-9a-f]{40}").matches(sha)) GitHubResult.Failure(GitHubFailureKind.PROTOCOL, "bad merge base")
            else GitHubResult.Success(sha)
        } catch (e: Exception) {
            GitHubResult.Failure(GitHubFailureKind.NETWORK, "git failure (${e::class.simpleName})")
        } finally {
            runCatching { java.nio.file.Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) } }
            runCatching { java.nio.file.Files.deleteIfExists(credentialFile) }
        }
    }

    private fun cloneUrl(repo: RepoRef): String {
        val base = apiBase.trimEnd('/')
        val hostBase = if (base.endsWith("/api/v1")) base.removeSuffix("/api/v1") else base
        return "$hostBase/${repo.owner}/${repo.repo}.git"
    }

    private fun revParse(dir: java.nio.file.Path, rev: String): String? =
        run(listOf(gitBin, "-C", dir.toString(), "rev-parse", rev), null)?.trim()?.takeIf { Regex("[0-9a-f]{40}").matches(it) }

    /** The remote head of [branch] (used to tell a lost push from a conflict), or null when it cannot be read. */
    private fun tryReadRemoteHead(repo: RepoRef, branch: String): String? {
        val credentialFile = java.nio.file.Files.createTempFile(workRoot, "kivra-cred-", ".txt")
        return try {
            val token = runBlockingToken()
            java.nio.file.Files.writeString(credentialFile, "https://x-access-token:$token@${java.net.URI(apiBase).host}\n")
            setOwnerOnly(credentialFile)
            val helper = "store --file=${credentialFile.toAbsolutePath()}"
            run(listOf(gitBin, "-c", "credential.helper=$helper", "ls-remote", "--heads", cloneUrl(repo), "refs/heads/$branch"), null)
                ?.lineSequence()
                ?.firstOrNull()
                ?.substringBefore('\t')
                ?.trim()
                ?.takeIf { Regex("[0-9a-f]{40}").matches(it) }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { java.nio.file.Files.deleteIfExists(credentialFile) }
        }
    }

    private fun runBlockingToken(): String = kotlinx.coroutines.runBlocking { tokens.token() }

    private fun exec(command: List<String>, dir: java.nio.file.Path?): Boolean = run(command, dir) != null

    private fun run(command: List<String>, dir: java.nio.file.Path?): String? = try {
        val builder = ProcessBuilder(command)
            .redirectErrorStream(true)
            .directory(dir?.toFile())
        val process = builder.start()
        val done = process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
        if (!done) {
            process.destroyForcibly()
            null
        } else if (process.exitValue() == 0) {
            process.inputStream.bufferedReader().readText()
        } else {
            null
        }
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (e: Exception) {
        null
    }

    private fun setOwnerOnly(path: java.nio.file.Path) {
        runCatching {
            java.nio.file.Files.setPosixFilePermissions(
                path,
                setOf(java.nio.file.attribute.PosixFilePermission.OWNER_READ, java.nio.file.attribute.PosixFilePermission.OWNER_WRITE),
            )
        }
    }
}
