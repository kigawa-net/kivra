package net.kigawa.kivra.ui.api

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.kivra.ui.ChatStreamEvent
import net.kigawa.kivra.ui.HierarchyApi
import net.kigawa.kivra.ui.MemoryListFilter
import net.kigawa.kivra.ui.ProjectApi
import net.kigawa.kivra.ui.ReleaseKind
import net.kigawa.kivra.ui.SubmitFailure
import net.kigawa.kivra.ui.SubmitKind
import net.kigawa.kivra.ui.SubmitResult
import net.kigawa.kivra.ui.chatStreamEventOf
import net.kigawa.kivra.ui.isValidAssigneeRef
import net.kigawa.kivra.ui.memoryListQuery
import net.kigawa.kivra.ui.percentEncode
import net.kigawa.kivra.ui.releasePath
import net.kigawa.kivra.ui.submitFailureOf
import net.kigawa.kivra.ui.submitResultOfSuccess

@Serializable private class SubmitTaskRequest(val title: String, val idempotencyKey: String)

@Serializable private class SubmitSelfDevRequest(val title: String, val body: String?, val idempotencyKey: String, val projectId: String)

/** 投入の応答のうち使う値。Run の投入は runId、Task の投入は taskId(どちらも状態の state を持つ)。 */
@Serializable private class SubmitReply(val runId: String? = null, val taskId: String? = null, val state: String? = null)

/** 書き込みの応答。[status] は HTTP のステータス(204 は本文なしの成功)、[text] は本文。 */
private class WriteReply(val status: Int, val text: String)

@Serializable private class CreateProjectRequest(val name: String, val description: String?)

/**
 * A failed API call: a non-2xx answer, or a body that does not match the model.
 * [status] is the HTTP status, or null when the body could not be read as the expected model or the call did not complete.
 * [detail] is the server's fixed `error` text when it sent one (for example `AUTOPILOT_DISABLED`), otherwise a fixed text of this client.
 * An expired session is always a 401 (see [ApiSession]).
 */
class ApiException(val status: Int?, val detail: String, val code: String? = null) : Exception(
    if (status != null) "HTTP $status: $detail" else detail,
)

/**
 * Ktor HTTP client for the Kivra API.
 *
 * Authentication: the page is served behind the reverse proxy (oauth2-proxy), which adds the token. The client sends no credential
 * header and relies on the same-origin cookie, the same as the old UI (`kivra-app/src/main/resources/ui/app.js`, apiFetch).
 *
 * Read calls throw [ApiException] on failure, so a failed load is never shown as an empty list. Callers must catch it.
 *
 * Session (旧 UI の apiFetch と同じ判定): a 401 ends the session, and so does a 2xx answer that is not JSON (an HTML sign-in
 * page served after a followed redirect). While the session is expired, no /api request is sent ([ApiSession.expired]).
 * A call marked `quiet` (the caller's own role, the budget) does not end the session on 401, as in the old UI.
 */
object ApiClient {

    private const val OPERATIONS_BASE_PATH = "/api/operations"

    /** 本人操作の主体 (docs/design/23)。Plan の本人操作 (応答・離脱・提案・送信) で必須。 */
    private const val ACTING_ACTIVITY_HEADER = "X-Acting-Activity"

    /** 操作コンテキスト (V87)。通常モードは選択した User Activity、特権モードは短期トークンで判定される。 */
    private const val OPERATION_MODE_HEADER = "X-Kivra-Operation-Mode"
    private const val PRIVILEGED_TOKEN_HEADER = "X-Kivra-Privileged-Token"

    /** すべての API 要求に操作コンテキストを付ける。特権中は User Activity を偽装しないため X-Acting-Activity を送らない。 */
    private fun HttpRequestBuilder.applyOperationContext(actingActivityId: String? = null) {
        if (ApiOperationContext.isPrivileged) {
            header(OPERATION_MODE_HEADER, "privileged")
            header(PRIVILEGED_TOKEN_HEADER, ApiOperationContext.privilegedToken.orEmpty())
        } else {
            header(OPERATION_MODE_HEADER, "normal")
            val acting = actingActivityId ?: ApiOperationContext.selectedActivityId
            if (acting != null) header(ACTING_ACTIVITY_HEADER, acting)
        }
    }

    /** null は親なしの一覧。親 ID を指定すると、その Project / Operation の子を取得する。 */
    suspend fun getOperations(parentId: String? = null): List<ApiOperation> =
        getJson(net.kigawa.kivra.ui.operationsPath(parentId))

    suspend fun getOperation(operationId: String): ApiOperation =
        getJson("$OPERATIONS_BASE_PATH/${percentEncode(operationId)}")

    val client = HttpClient {
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                isLenient = true
            })
        }
    }

    /** GET [path] and decode the body as [T]. Throws [ApiException] for a non-2xx answer or a body that does not decode. */
    private suspend inline fun <reified T> getJson(path: String, quiet: Boolean = false): T {
        checkSession()
        val response = client.get(path) { applyOperationContext() }
        if (!response.status.isSuccess()) {
            throw failureOf(response, quiet)
        }
        if (!isJson(response)) {
            throw sessionLost(quiet)
        }
        return try {
            response.body<T>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(null, "response is not the expected format")
        }
    }

    /**
     * scope "mine" = 自分の Run(`/api/runs`、サーバー側で最大 50 件)。"all" = 運用者向けの全 Run(`/api/admin/runs`、最大 100 件)。
     * "all" は運用者以外では 403 の [ApiException] になる。サーバーは scope パラメータを解釈しない。
     */
    suspend fun getRuns(scope: String = "mine"): List<ApiRun> =
        if (scope == "all") getJson("/api/admin/runs?limit=100") else getJson("/api/runs")

    /**
     * プロジェクトの中の Run の一覧(scope は [getRuns] と同じ)。サーバーの `projectId` で絞る(ADR 0022。未分類の Run は含まれない)。
     * プロジェクトの中の画面はこれを読む(全体の一覧を読んで画面で絞らない)。
     */
    suspend fun getRunsIn(projectId: String, scope: String = "mine"): List<ApiRun> {
        val filter = "projectId=${percentEncode(projectId)}"
        return if (scope == "all") getJson("/api/admin/runs?limit=100&$filter") else getJson("/api/runs?$filter")
    }

    /** Run の詳細(イベントを含む)。自分の Run は `GET /api/runs/{id}`、他 principal の Run(「全員の Run」から開いた場合)は
     *  本人向けの経路が 404 になるので、運用者向けの `GET /api/admin/runs/{id}` にフォールバックする。
     *  運用者でない・存在しない Run は元の 404 のまま。 */
    suspend fun getRun(runId: String): ApiRun {
        return try {
            getJson(ProjectApi.runDetail(runId))
        } catch (e: ApiException) {
            if (e.status != 404) throw e
            try {
                getJson(ProjectApi.adminRunDetail(runId))
            } catch (fallback: ApiException) {
                if (fallback.status == 403 || fallback.status == 404) throw e else throw fallback
            }
        }
    }

    /** Task の詳細。`GET /api/selfdev/tasks/{id}`。404 は存在しない id、503 は自律運転が off。 */
    suspend fun getTask(taskId: String): ApiTaskDetail =
        getJson("/api/selfdev/tasks/${percentEncode(taskId)}")

    /** order の詳細。`GET /api/selfdev/orders/{id}`。 */
    suspend fun getOrder(orderId: String): ApiOrderDetail =
        getJson("/api/selfdev/orders/${percentEncode(orderId)}")

    /** 子 order の提案の一覧。`GET /api/selfdev/orders/{id}/split-proposals`(読むのは READ)。 */
    suspend fun getSplitProposals(orderId: String): List<ApiSplitProposal> =
        getJson("/api/selfdev/orders/${percentEncode(orderId)}/split-proposals")

    /**
     * 提案の承認。`POST /api/selfdev/orders/{id}/split-proposals/{proposalId}/approve`、本文は空の JSON。子 order は提案の題名・方針・周の上限で
     * サーバーが作る(画面からは何も送らない)。409 は PROPOSAL_* や上限の code、403 は ORDER_MANAGE の無い利用者。
     */
    suspend fun approveSplitProposal(orderId: String, proposalId: String) =
        postWrite("/api/selfdev/orders/${percentEncode(orderId)}/split-proposals/${percentEncode(proposalId)}/approve", EmptyJsonBody())

    /** 提案の却下。`POST /api/selfdev/orders/{id}/split-proposals/{proposalId}/reject`、本文は空の JSON。 */
    suspend fun rejectSplitProposal(orderId: String, proposalId: String) =
        postWrite("/api/selfdev/orders/${percentEncode(orderId)}/split-proposals/${percentEncode(proposalId)}/reject", EmptyJsonBody())

    /** order の周の一覧(周番号順)。`GET /api/selfdev/orders/{id}/cycles`。 */
    suspend fun getOrderCycles(orderId: String): List<ApiOrderCycle> =
        getJson("/api/selfdev/orders/${percentEncode(orderId)}/cycles")

    /**
     * Task を投入する。種別 [SubmitKind.SIMULATED] は `POST /api/tasks`(本文とプロジェクトは送らない。旧 UI と同じ)。
     * [SubmitKind.SELF_DEV] は `POST /api/projects/{id}/runs`(別名。未分類は旧ルート `POST /api/selfdev/tasks`。本文は空なら送らない。
     * プロジェクトは必須で、欠けていれば送らずに 400 扱い)。
     * 同じ内容の再送には同じ [idempotencyKey] を渡す(キーの管理は呼び出し側の [net.kigawa.kivra.ui.IdempotencyKeys])。
     */
    suspend fun submitTask(
        title: String,
        body: String?,
        kind: SubmitKind,
        projectId: String?,
        idempotencyKey: String,
    ): SubmitResult {
        if (kind == SubmitKind.SELF_DEV) {
            if (projectId == null) return SubmitResult.Failed(SubmitFailure.BAD_REQUEST)
            return submitRequest(
                ProjectApi.runSubmit(projectId),
                SubmitSelfDevRequest(title, body?.takeIf { it.isNotBlank() }, idempotencyKey, projectId),
            )
        }
        return submitRequest("/api/tasks", SubmitTaskRequest(title, idempotencyKey))
    }

    /**
     * 投入の共通処理。成功は 202(作成)か 200(再送)で、応答の id と state を読む。失敗は [ApiException] の status から
     * [SubmitFailure] にする。サーバーの本文は表示に使わない。
     */
    private suspend inline fun <reified B : Any> submitRequest(path: String, body: B): SubmitResult =
        try {
            val reply = postWriteReply(path, body)
            val parsed = parseSubmitReply(reply.text)
            submitResultOfSuccess(reply.status, parsed?.runId ?: parsed?.taskId, parsed?.state)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            SubmitResult.Failed(submitFailureOf(e.status))
        } catch (e: Exception) {
            // 送信の途中で例外になった。結果が確かめられないので、通信の失敗として扱う(送信中のまま止まらないように)。
            SubmitResult.Failed(SubmitFailure.NETWORK)
        }

    private fun parseSubmitReply(text: String): SubmitReply? =
        try {
            replyJson.decodeFromString<SubmitReply>(text)
        } catch (e: Exception) {
            null
        }

    suspend fun getProjects(): List<ApiProject> =
        getJson("/api/projects")

    /**
     * プロジェクトの作成。`POST /api/projects`、本文 `{"name", "description"?}`(空の説明は送らない)。失敗は [ApiException]。
     * 403 は ORDER_MANAGE の無い利用者。
     */
    suspend fun createProject(name: String, description: String? = null) =
        postWrite("/api/projects", CreateProjectRequest(name, description?.takeIf { it.isNotBlank() }))

    /** プロジェクトの詳細(ダッシュボード)。`GET /api/projects/{id}/dashboard`。404 は無い id。scope は ALL か OWN。 */
    suspend fun getProjectDashboard(projectId: String): ApiProjectDashboard =
        getJson("/api/projects/${percentEncode(projectId)}/dashboard")

    /** 運用者: プロジェクトの repo の一覧。`GET /api/projects/{id}/repos`。 */
    suspend fun getProjectRepos(projectId: String): List<ApiProjectRepo> =
        getJson("/api/projects/${percentEncode(projectId)}/repos")

    /**
     * 運用者: repo の登録。`PUT /api/projects/{id}/repos`、本文 `{"repoKey": "owner/name"}`。409 は別のプロジェクトに登録済み、
     * 400 は形式、404 は無いプロジェクト、403 は権限(ORDER_MANAGE)。
     */
    suspend fun addProjectRepo(projectId: String, repoKey: String) =
        writeWith(HttpMethod.Put, "/api/projects/${percentEncode(projectId)}/repos", ProjectRepoBody(repoKey))

    /**
     * 運用者: repo の登録を外す。`DELETE /api/projects/{id}/repos?repoKey=owner/name`。本文は空の JSON オブジェクト `{}`
     * (サーバーは状態を変える要求に JSON だけを受ける)。404 は登録されていない repo。
     */
    suspend fun removeProjectRepo(projectId: String, repoKey: String) =
        writeWith(
            HttpMethod.Delete,
            "/api/projects/${percentEncode(projectId)}/repos?repoKey=${percentEncode(repoKey)}",
            EmptyJsonBody(),
        )

    /**
     * 運用者: 今月の予算の上限と警告の基準を設定する。`PUT /api/projects/{id}/budget`、本文 `{"monthlyLimitJpy": n, "softRatio": r}`。
     * 400 は値の形(上限は 0 以上の整数、警告の基準は 0 より大きく 1 以下)、404 は無いプロジェクト、403 は運用者でない。
     */
    suspend fun putProjectBudget(projectId: String, monthlyLimitJpy: Long, softRatio: Double) =
        writeWith(
            HttpMethod.Put,
            "/api/projects/${percentEncode(projectId)}/budget",
            ProjectBudgetBody(monthlyLimitJpy, softRatio),
        )

    /** 運用者: 今月の上限を解除する。`DELETE /api/projects/{id}/budget`、本文は空の JSON オブジェクト `{}`。 */
    suspend fun deleteProjectBudget(projectId: String) =
        writeWith(HttpMethod.Delete, "/api/projects/${percentEncode(projectId)}/budget", EmptyJsonBody())

    suspend fun getProjectClaudeAccount(projectId: String): ApiProjectClaudeAccount =
        getJson("/api/projects/${percentEncode(projectId)}/claude-account")

    suspend fun putProjectClaudeAccount(projectId: String, accountId: String) =
        writeWith(
            HttpMethod.Put,
            "/api/projects/${percentEncode(projectId)}/claude-account",
            ProjectClaudeAccountBody(accountId),
        )

    suspend fun deleteProjectClaudeAccount(projectId: String) =
        writeWith(HttpMethod.Delete, "/api/projects/${percentEncode(projectId)}/claude-account", EmptyJsonBody())

    /** 運用者: 登録済みの Claude アカウントの一覧（V68）。 */
    suspend fun getClaudeAccounts(): ApiClaudeAccountList = getJson("/api/claude-accounts")

    /** 運用者: アカウントを登録する（同じ id は上書き）。 */
    suspend fun putClaudeAccount(accountId: String, body: ClaudeAccountBody) =
        writeWith(HttpMethod.Put, "/api/claude-accounts/${percentEncode(accountId)}", body)

    /** 運用者: 登録したアカウントを削除する（環境変数の seed は消せない）。 */
    suspend fun deleteClaudeAccount(accountId: String) =
        writeWith(HttpMethod.Delete, "/api/claude-accounts/${percentEncode(accountId)}", EmptyJsonBody())

    /**
     * 運用者: プロジェクトのメンバーの一覧。`GET /api/projects/{id}/members`(ORDER_MANAGE。403 は運用者でない、404 は無いプロジェクト)。
     */
    suspend fun getProjectMembers(projectId: String): List<ApiProjectMember> =
        getJson("/api/projects/${percentEncode(projectId)}/members")

    /**
     * 運用者: メンバーの追加、または role の変更。`PUT /api/projects/{id}/members/{assigneeId}`、本文 `{"role": "..."}`。
     * 追加は 201、同じ role の再送と変更は 200。409 は最後の ADMIN を降格させる、404 は担当かプロジェクトが無い。
     */
    suspend fun putProjectMember(projectId: String, assigneeId: String, role: String) =
        writeWith(
            HttpMethod.Put,
            "/api/projects/${percentEncode(projectId)}/members/${percentEncode(assigneeId)}",
            ProjectMemberBody(role),
        )

    /**
     * 運用者: メンバーを外す。`DELETE /api/projects/{id}/members/{assigneeId}`、本文は空の JSON オブジェクト `{}`。
     * 204 が成功。409 は最後の ADMIN、404 は メンバーでない担当。
     */
    suspend fun removeProjectMember(projectId: String, assigneeId: String) =
        writeWith(
            HttpMethod.Delete,
            "/api/projects/${percentEncode(projectId)}/members/${percentEncode(assigneeId)}",
            EmptyJsonBody(),
        )

    /**
     * 運用者: 全担当の取り込み。`POST /api/projects/{id}/members/import-all?dryRun=true|false`、本文 `{"role": "..."}`。
     * dryRun は数えるだけ(既定もそう)。有効で未登録の担当を指定の role で追加する。既存の role は変えない。
     */
    suspend fun importProjectMembers(projectId: String, role: String, dryRun: Boolean): ApiMemberImportReport {
        val text = postWriteText(
            "/api/projects/${percentEncode(projectId)}/members/import-all?dryRun=${if (dryRun) "true" else "false"}",
            ProjectMemberBody(role),
        )
        return try {
            replyJson.decodeFromString<ApiMemberImportReport>(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(null, "response is not the expected format")
        }
    }

    /**
     * 既存データの振り分け。`POST /api/projects/backfill?dryRun=true|false`、本文 `{}`。dryRun は数えるだけ、実行は
     * プロジェクトが未設定の行だけを書く。403 は運用者でない。応答の形が違えば [ApiException]。
     */
    suspend fun backfillProjects(dryRun: Boolean): ApiBackfillReport {
        val text = postWriteText("/api/projects/backfill?dryRun=${if (dryRun) "true" else "false"}", EmptyJsonBody())
        return try {
            replyJson.decodeFromString<ApiBackfillReport>(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(null, "response is not the expected format")
        }
    }

    /**
     * 運用者: プロジェクトを移し先へ空にする(drain)。`POST /api/projects/{id}/drain?dryRun=true|false`、本文 `{"targetProjectId": "..."}`。
     * dryRun は数えるだけ(既定もそう)。409 は進行中の Run か実行中の予約があり、今は空にできない。400・404 は移し先の指定。
     * 応答の形が違えば [ApiException]。
     */
    suspend fun drainProject(projectId: String, targetProjectId: String, dryRun: Boolean): ApiDrainReport {
        val text = postWriteText(
            "/api/projects/${percentEncode(projectId)}/drain?dryRun=${if (dryRun) "true" else "false"}",
            DrainBody(targetProjectId),
        )
        return try {
            replyJson.decodeFromString<ApiDrainReport>(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(null, "response is not the expected format")
        }
    }

    /** 運用者: 空のプロジェクトを削除する。`DELETE /api/projects/{id}`、本文は空の JSON オブジェクト `{}`。409 は行が残っている。 */
    suspend fun deleteProject(projectId: String) =
        writeWith(HttpMethod.Delete, "/api/projects/${percentEncode(projectId)}", EmptyJsonBody())

    /**
     * order の作成(ルートの order)。`POST /api/projects/{projectId}/orders`(別名)、本文 `{title, policy, maxCycles, projectId}`。
     * 冪等キーは送らない(サーバーの本文は厳密で、知らないフィールドは 400 になる)。ルートは複数作れる(2 つ目も受け付ける。ADR 0015 追補 2026-11-11)。
     */
    suspend fun createOrder(title: String, policy: String, maxCycles: Int, projectId: String, assigneeId: String? = null) =
        postWrite(ProjectApi.orderCreate(projectId), CreateOrderBody(title, policy, maxCycles, projectId, assigneeId))

    /** order の担当を設定する(null で解除)。`PUT`/`DELETE /api/projects/{projectId}/orders/{orderId}/assignee`(ADR 0024)。 */
    suspend fun setOrderAssignee(projectId: String, orderId: String, assigneeId: String?) {
        val path = "/api/projects/${percentEncode(projectId)}/orders/${percentEncode(orderId)}/assignee"
        if (assigneeId == null) writeWith(HttpMethod.Delete, path, EmptyJsonBody())
        else writeWith(HttpMethod.Put, path, OrderAssigneeBody(assigneeId))
    }

    /**
     * 呼び出し者の役割と権限。`GET /api/selfdev/me`。どの運用者にも 200 で返る。失敗は [ApiException]
     * (呼び出し側は [net.kigawa.kivra.ui.CallerPermissions.UNKNOWN] として扱う)。
     * 旧 UI の loadMe と同じく quiet。401 でもセッション切れの案内は出さない。
     */
    suspend fun getMe(): ApiMe = getJson("/api/selfdev/me", quiet = true)

    /**
     * 自己開発の有無。`GET /api/selfdev/status`。応答は `enabled` のほかに設定の要約を持つが、UI は有無だけを使う。
     * 401 はセッション切れ(旧 UI の refreshStatus と同じ)。
     */
    suspend fun getSelfDevStatus(): ApiSelfDevStatus = getJson("/api/selfdev/status")


/** 改変要求の決定の本文(server `DecideModificationRequest`)。 */
@Serializable private class HierarchyModificationDecideBody(val approverKind: String, val approverId: String, val approved: Boolean)

/** Operation 更新の本文(server `HierarchyUpdateOperationRequest`)。 */
@Serializable private class HierarchyUpdateOperationBody(
    val operationKind: String?,
    val operationConfig: Map<String, String>?,
    val expectedRevision: Long,
)

/** Run 終端化の本文(server `HierarchyFinishRunRequest`)。 */
@Serializable private class HierarchyFinishRunBody(val status: String)

/** 成果物添付の本文(server `HierarchyAttachArtifactRequest`)。 */
@Serializable private class HierarchyArtifactBody(val name: String)

/** 依存関係の本文(server `HierarchyDependencyRequest`)。 */
@Serializable private class HierarchyDependencyBody(val dependsOnId: String)

/** 作成の応答(server `HierarchyCreateResponse`)。 */
@Serializable private class HierarchyCreateReply(val id: String)

/** Activity 作成の本文(server `HierarchyCreateActivityRequest`、camelCase)。 */
@Serializable
private class HierarchyCreateActivityBody(
    val name: String,
    val description: String?,
    val type: String,
    val parentId: String?,
    val projectId: String? = null,
    val domainBinds: List<ApiHierarchyPerm>? = null,
    val scopedBinds: List<ApiHierarchyPerm>? = null,
)

/** Order 作成の本文(server `HierarchyCreateOrderRequest`)。 */
@Serializable
private class HierarchyCreateOrderBody(
    val title: String,
    val description: String?,
    val activityId: String,
    val parentOrderId: String?,
    val domainBinds: List<ApiHierarchyPerm>? = null,
    val scopedBinds: List<ApiHierarchyPerm>? = null,
)

/** Task 作成の本文(server `HierarchyCreateTaskRequest`)。 */
@Serializable
private class HierarchyCreateTaskBody(
    val title: String,
    val description: String?,
    val orderId: String,
    val parentTaskId: String?,
    val execPerms: List<ApiHierarchyPerm>? = null,
)

/** Entity 参照の本文(server `EntityRefJson`)。 */
@Serializable private class HierarchyEntityRefBody(val kind: String, val id: String)

/** 付与の本文(server `HierarchyGrantRequest`)。 */
@Serializable private class HierarchyGrantBody(
    val granter: HierarchyEntityRefBody,
    val target: HierarchyEntityRefBody,
    val assignment: String,
    val execPerms: List<HierarchyPermBody>,
    val expectedRevision: Long,
)

/** 権限の本文(server `HierarchyPermJson`)。 */
@Serializable private class HierarchyPermBody(
    val resource: String,
    val actions: List<String>,
    val constraints: List<String> = emptyList(),
)

/** 割当失効の本文(server `HierarchyRevokeRequest`)。 */
@Serializable private class HierarchyRevokeBody(val granter: HierarchyEntityRefBody, val target: HierarchyEntityRefBody)

/** Message 送信の本文(server `SendMessageRequest`)。 */
@Serializable private class HierarchySendMessageBody(val sender: HierarchyEntityRefBody, val recipient: HierarchyEntityRefBody, val type: String, val content: String)

/** Budget 作成の本文(server `HierarchyCreateBudgetRequest`)。 */
@Serializable private class HierarchyCreateBudgetBody(
    val limitMinor: Long,
    val currency: String,
    val period: String,
    val policy: List<String>,
)

/** 予算割当作成の本文(server `HierarchyCreateAllocationRequest`)。 */
@Serializable private class HierarchyCreateAllocationBody(
    val childId: String,
    val amountMinor: Long,
    val currency: String,
    val period: String,
)

/** 予算割当回収の本文(server `HierarchyRevokeAllocationRequest`)。 */
@Serializable private class HierarchyRevokeAllocationBody(val childId: String, val period: String)

/** 予算予約作成の本文(server `HierarchyCreateReservationRequest`)。 */
@Serializable private class HierarchyCreateReservationBody(
    val executorKind: String,
    val executorId: String,
    val estimatedMinor: Long,
    val currency: String,
    val expiresAt: String,
)

/** 予算予約精算の本文(server `HierarchySettleReservationRequest`)。 */
@Serializable private class HierarchySettleReservationBody(val actualMinor: Long, val currency: String)

/** 追加予算申請の本文(server `HierarchyCreateBudgetRequestRequest`)。 */
@Serializable private class HierarchyCreateBudgetRequestBody(
    val budgetId: String,
    val amountMinor: Long,
    val currency: String,
    val reason: String,
)

/** 申請決定の本文(server `HierarchyDecideBudgetRequestRequest`)。 */
@Serializable private class HierarchyDecideBudgetRequestBody(val approverId: String, val approved: Boolean)

/** 改変要求の本文(server `CreateModificationRequest`)。 */
@Serializable private class HierarchyRequestModificationBody(
    val targetKind: String,
    val targetId: String,
    val expectedRevision: Long,
    val modificationKind: String = "UPDATE",
    val targetPath: String,
    val newValue: String,
    val reason: String,
)

    /**
     * `GET /health` が `{"status": "ok"}` で応えるか。/api ではないので、セッションの判定は行わない(旧 UI の checkHealth と同じ)。
     * 通信の失敗や形の違いは false。
     */
    suspend fun checkHealth(): Boolean =
        try {
            val response = client.get("/health")
            response.status.isSuccess() && response.body<HealthBody>().status == "ok"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }

    /** Orders. [projectId] が null なら `GET /api/selfdev/orders`、あれば別名 `GET /api/projects/{id}/orders`。503 while the autopilot is off. */
    suspend fun getOrders(projectId: String? = null): List<ApiOrder> =
        getJson(ProjectApi.orders(projectId))

    /**
     * The approvals page's data: the pending stop requests of the orders. `GET /api/selfdev/stop-requests?state=PENDING`,
     * or with [projectId] the alias `GET /api/projects/{id}/approvals?state=PENDING` (the project's orders' requests).
     * 403 when the caller is not the root approver (the old UI hides the page then).
     */
    suspend fun getApprovals(projectId: String? = null): List<ApiStopRequest> =
        getJson(ProjectApi.approvals(projectId))

    /** Memory notes (first page, up to the server's maximum of 100 items). `GET /api/selfdev/memory`. 503 while memory is off. */
    suspend fun getMemories(): List<ApiMemory> =
        getJson<ApiMemoryList>("/api/selfdev/memory?limit=100").items

    /**
     * Budget of the month. `GET /api/admin/budget/status`. quiet: 401 / 403 / 404 mean "not for this user" (the old UI hides the
     * section and keeps the session), so they do not end the session.
     */
    suspend fun getBudget(): ApiBudget =
        getJson("/api/admin/budget/status", quiet = true)

    /** 為替の期限。`GET /api/admin/budget/fx`(運用者向け)。quiet: 401 / 403 / 404 は「この利用者には見せない」で、セッションは切らない。 */
    suspend fun getBudgetFx(): ApiBudgetFxResponse =
        getJson("/api/admin/budget/fx", quiet = true)

    /** 段階 1 → 2 の昇格条件。`GET /api/selfdev/autopilot/promotion`(運用者だけ。自律運転が無効なら 503)。読み取りのみ。 */
    suspend fun getPromotion(): ApiPromotionReadout =
        getJson("/api/selfdev/autopilot/promotion")

    /**
     * 実行の経過(CLI 経路の Run)。`GET /api/admin/runs/{id}/execution`。quiet: 401 / 403 / 404 は「この Run には節を出さない」
     * (旧 UI の apiFetch と同じく、セッションは切らない)。
     */
    suspend fun getRunExecution(runId: String): ApiRunExecution =
        getJson("/api/admin/runs/${percentEncode(runId)}/execution", quiet = true)

    /** Assignees. `GET /api/selfdev/assignees`. 403 unless the caller may manage assignees; 503 while roles are off. */
    suspend fun getAssignees(): List<ApiAssignee> =
        getJson("/api/selfdev/assignees")

    // ---- Hierarchy (docs/design/19 §2). projectId は持たない。読み取りは READ、作成は ORDER_MANAGE (サーバー判定)。 ----

    /** Activity の一覧。`GET /api/hierarchy/activities[?parentId=][?projectId=]`。 */
    suspend fun getHierarchyActivities(parentId: String? = null, projectId: String? = null): List<ApiHierarchyActivity> {
        val query = listOfNotNull(
            parentId?.let { "parentId=${percentEncode(it)}" },
            projectId?.let { "projectId=${percentEncode(it)}" },
        ).joinToString("&").takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        return getJson("/api/hierarchy/activities$query")
    }

    suspend fun getHierarchyActivity(activityId: String): ApiHierarchyActivity =
        getJson("/api/hierarchy/activities/${percentEncode(activityId)}")

    /** Order の一覧。activityId が null なら全体、あればその Activity のものだけ。 */
    suspend fun getHierarchyOrders(activityId: String? = null): List<ApiHierarchyOrder> =
        if (activityId == null) getJson("/api/hierarchy/orders")
        else getJson("/api/hierarchy/orders?activityId=${percentEncode(activityId)}")

    suspend fun getHierarchyOrder(orderId: String): ApiHierarchyOrder =
        getJson("/api/hierarchy/orders/${percentEncode(orderId)}")

    /** Task の一覧。orderId が null なら全体、あればその Order のものだけ。 */
    suspend fun getHierarchyTasks(orderId: String? = null): List<ApiHierarchyTask> =
        if (orderId == null) getJson("/api/hierarchy/tasks")
        else getJson("/api/hierarchy/tasks?orderId=${percentEncode(orderId)}")

    suspend fun getHierarchyTask(taskId: String): ApiHierarchyTask =
        getJson("/api/hierarchy/tasks/${percentEncode(taskId)}")

    /** 子の一覧 (専用エンドポイント)。一覧取得後の client 側 filter の代わりに使う。 */
    suspend fun getHierarchyActivityChildren(activityId: String): List<ApiHierarchyActivity> =
        getJson("/api/hierarchy/activities/${percentEncode(activityId)}/children")

    suspend fun getHierarchyOrderChildren(orderId: String): List<ApiHierarchyOrder> =
        getJson("/api/hierarchy/orders/${percentEncode(orderId)}/children")

    suspend fun getHierarchyTaskChildren(taskId: String): List<ApiHierarchyTask> =
        getJson("/api/hierarchy/tasks/${percentEncode(taskId)}/children")

    /** 受信者の Message 一覧 (最大 50 件をサーバーが返す)。送信可否の判定はサーバー側。 */
    suspend fun getHierarchyMessages(recipientKind: String, recipientId: String): List<ApiHierarchyMessage> =
        getJson("/api/hierarchy/messages?recipientKind=${percentEncode(recipientKind)}&recipientId=${percentEncode(recipientId)}")

    /** 会話の取得。`?conversationId=` で 50 件まで。送信可否の判定はサーバー。 */
    suspend fun getHierarchyMessagesByConversation(conversationId: String): List<ApiHierarchyMessage> =
        getJson("/api/hierarchy/messages?conversationId=${percentEncode(conversationId)}")

    /** Task の実行開始。 */
    suspend fun startHierarchyRun(taskId: String) =
        postWrite("/api/hierarchy/tasks/${percentEncode(taskId)}/runs", EmptyJsonBody())

    /** Task の実行の終了。SUCCEEDED/FAILED は RUNNING からのみ、CANCELLED は停止確認として CANCELLING からのみ。 */
    suspend fun finishHierarchyRun(runId: String, status: String) =
        postWrite("/api/hierarchy/runs/${percentEncode(runId)}/finish", HierarchyFinishRunBody(status))

    /** Run の停止要求 (RUNNING → CANCELLING)。停止完了は exkes の停止確認後。 */
    suspend fun stopHierarchyRun(runId: String) =
        postWrite("/api/hierarchy/runs/${percentEncode(runId)}/stop", EmptyJsonBody())

    /** 成果物の添付。 */
    suspend fun attachHierarchyArtifact(runId: String, name: String) =
        postWrite("/api/hierarchy/runs/${percentEncode(runId)}/artifacts", HierarchyArtifactBody(name))

    /** Order の依存関係。 */
    suspend fun getHierarchyOrderDependencies(orderId: String): ApiHierarchyDependencyList =
        getJson("/api/hierarchy/orders/${percentEncode(orderId)}/dependencies")

    suspend fun addHierarchyOrderDependency(orderId: String, dependsOnId: String) =
        postWrite("/api/hierarchy/orders/${percentEncode(orderId)}/dependencies", HierarchyDependencyBody(dependsOnId))

    suspend fun removeHierarchyOrderDependency(orderId: String, dependsOnId: String) {
        writeWith(HttpMethod.Delete, "/api/hierarchy/orders/${percentEncode(orderId)}/dependencies", HierarchyDependencyBody(dependsOnId))
    }

    /** Task の依存関係。 */
    suspend fun getHierarchyTaskDependencies(taskId: String): ApiHierarchyDependencyList =
        getJson("/api/hierarchy/tasks/${percentEncode(taskId)}/dependencies")

    suspend fun addHierarchyTaskDependency(taskId: String, dependsOnId: String) =
        postWrite("/api/hierarchy/tasks/${percentEncode(taskId)}/dependencies", HierarchyDependencyBody(dependsOnId))

    suspend fun removeHierarchyTaskDependency(taskId: String, dependsOnId: String) {
        writeWith(HttpMethod.Delete, "/api/hierarchy/tasks/${percentEncode(taskId)}/dependencies", HierarchyDependencyBody(dependsOnId))
    }

    /** Task の実行一覧。 */
    suspend fun getHierarchyRuns(taskId: String): List<ApiHierarchyRun> =
        getJson("/api/hierarchy/tasks/${percentEncode(taskId)}/runs")

    /** Run の成果物一覧。 */
    suspend fun getHierarchyArtifacts(runId: String): List<ApiHierarchyArtifact> =
        getJson("/api/hierarchy/runs/${percentEncode(runId)}/artifacts")

    /** 改変要求の詳細。 */
    suspend fun getHierarchyModification(requestId: String): ApiHierarchyModification =
        getJson("/api/hierarchy/modifications/${percentEncode(requestId)}")

    /** 対象の割当記録 (付与元・種別・権限)。kind は "activities" / "orders" / "tasks"。 */
    suspend fun getHierarchyBindings(kind: String, id: String, role: String? = null): List<ApiHierarchyBinding> =
        getJson("/api/hierarchy/$kind/${percentEncode(id)}/bindings" + (role?.let { "?role=$it" } ?: ""))

    /** 割当の失効影響 (変更しないプレビュー)。DELETE と同じ形で件数・巻き戻し・停止対象 Run を返す。 */
    suspend fun previewHierarchyRevoke(
        granterKind: String,
        granterId: String,
        targetKind: String,
        targetId: String,
    ): ApiHierarchyRevokeResult {
        val query = listOf(
            "granterKind=${percentEncode(granterKind)}",
            "granterId=${percentEncode(granterId)}",
            "targetKind=${percentEncode(targetKind)}",
            "targetId=${percentEncode(targetId)}",
        ).joinToString("&")
        return getJson("/api/hierarchy/bindings/impact?$query")
    }

    /** 割当の失効 (カスケード)。応答は失効件数と巻き戻したエンティティ。 */
    suspend fun revokeHierarchyBinding(
        granterKind: String,
        granterId: String,
        targetKind: String,
        targetId: String,
    ): ApiHierarchyRevokeResult {
        val text = postWriteReply(
            "/api/hierarchy/bindings",
            HierarchyRevokeBody(
                HierarchyEntityRefBody(granterKind, granterId),
                HierarchyEntityRefBody(targetKind, targetId),
            ),
            HttpMethod.Delete,
        ).text
        return replyJson.decodeFromString<ApiHierarchyRevokeResult>(text)
    }

    /** 割当の付与。範囲検証と CAS はサーバー (grant は ORDER_MANAGE)。 */
    suspend fun grantHierarchyBinding(
        granterKind: String,
        granterId: String,
        targetKind: String,
        targetId: String,
        assignment: String,
        execPerms: List<ApiHierarchyPerm>,
        expectedRevision: Long,
    ) {
        postWriteReply(
            "/api/hierarchy/bindings",
            HierarchyGrantBody(
                HierarchyEntityRefBody(granterKind, granterId),
                HierarchyEntityRefBody(targetKind, targetId),
                assignment,
                execPerms.map { HierarchyPermBody(it.resource, it.actions, it.constraints) },
                expectedRevision,
            ),
        )
    }

    /** 対象の改変履歴 (byTarget)。両方省略時は全件。Order/Activity 詳細の History タブ用。 */
    suspend fun getHierarchyModifications(targetKind: String? = null, targetId: String? = null): List<ApiHierarchyModification> {
        val query = listOfNotNull(
            targetKind?.let { "targetKind=${percentEncode(it)}" },
            targetId?.let { "targetId=${percentEncode(it)}" },
        ).joinToString("&").takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        return getJson("/api/hierarchy/modifications$query")
    }

    /** 改変要求の決定履歴。 */
    suspend fun getHierarchyModificationRevisions(requestId: String): List<ApiHierarchyModificationRevision> =
        getJson("/api/hierarchy/modifications/${percentEncode(requestId)}/revisions")

    /** 改変要求の承認・却下。承認者本人のみサーバーが受け付ける。 */
    suspend fun decideHierarchyModification(requestId: String, approverKind: String, approverId: String, approved: Boolean) =
        postWrite(
            "/api/hierarchy/modifications/${percentEncode(requestId)}/decide",
            HierarchyModificationDecideBody(approverKind, approverId, approved),
        )

    /** 承認済み改変の適用。 */
    suspend fun applyHierarchyModification(requestId: String) =
        postWrite("/api/hierarchy/modifications/${percentEncode(requestId)}/apply", EmptyJsonBody())

    // ---- Hierarchy の予算 (P3 S4a)。読み取りは READ、書き込みは ORDER_MANAGE。金額は最小通貨単位の整数。----

    /** 予算概況 (全 Activity の集計と全割当)。Graph の Budget レイヤー用。 */
    suspend fun getHierarchyBudgetOverview(): ApiHierarchyBudgetOverview =
        getJson("/api/hierarchy/budget-overview")

    /** Activity の Budget 一覧。 */
    suspend fun getHierarchyBudgets(activityId: String): List<ApiHierarchyBudget> =
        getJson("/api/hierarchy/activities/${percentEncode(activityId)}/budgets")

    /** Budget の作成。上限・期間・Policy を指定する。 */
    suspend fun createHierarchyBudget(
        activityId: String,
        limitMinor: Long,
        currency: String,
        period: String,
        policy: List<String>,
    ): ApiHierarchyBudget {
        val text = postWriteText(
            "/api/hierarchy/activities/${percentEncode(activityId)}/budgets",
            HierarchyCreateBudgetBody(limitMinor, currency, period, policy),
        )
        return replyJson.decodeFromString<ApiHierarchyBudget>(text)
    }

    /** 予算割当の一覧。direction は "out" (子への割当) / "in" (親からの割当)。 */
    suspend fun getHierarchyAllocations(activityId: String, direction: String): List<ApiHierarchyBudgetAllocation> =
        getJson("/api/hierarchy/activities/${percentEncode(activityId)}/allocations?direction=$direction")

    /** 子への予算割当。 */
    suspend fun createHierarchyAllocation(
        activityId: String,
        childId: String,
        amountMinor: Long,
        currency: String,
        period: String,
    ) = postWrite(
        "/api/hierarchy/activities/${percentEncode(activityId)}/allocations",
        HierarchyCreateAllocationBody(childId, amountMinor, currency, period),
    )

    /** 予算割当の回収。 */
    suspend fun revokeHierarchyAllocation(activityId: String, childId: String, period: String) {
        postWriteReply(
            "/api/hierarchy/activities/${percentEncode(activityId)}/allocations",
            HierarchyRevokeAllocationBody(childId, period),
            HttpMethod.Delete,
        )
    }

    /** 予算予約の一覧。 */
    suspend fun getHierarchyReservations(activityId: String): List<ApiHierarchyBudgetReservation> =
        getJson("/api/hierarchy/activities/${percentEncode(activityId)}/reservations")

    /** 実行前の予算予約。 */
    suspend fun createHierarchyReservation(
        activityId: String,
        executorKind: String,
        executorId: String,
        estimatedMinor: Long,
        currency: String,
        expiresAt: String,
    ) = postWrite(
        "/api/hierarchy/activities/${percentEncode(activityId)}/reservations",
        HierarchyCreateReservationBody(executorKind, executorId, estimatedMinor, currency, expiresAt),
    )

    /** 予算予約の取消 (精算しない)。 */
    suspend fun cancelHierarchyReservation(reservationId: String) {
        postWriteReply("/api/hierarchy/reservations/${percentEncode(reservationId)}", EmptyJsonBody(), HttpMethod.Delete)
    }

    /** 予算予約の精算。実費をコストに変える。 */
    suspend fun settleHierarchyReservation(reservationId: String, actualMinor: Long, currency: String) =
        postWrite(
            "/api/hierarchy/reservations/${percentEncode(reservationId)}/settle",
            HierarchySettleReservationBody(actualMinor, currency),
        )

    /** コスト記録の一覧。追記のみで UI からの作成は無い。 */
    suspend fun getHierarchyCosts(activityId: String): List<ApiHierarchyCostEntry> =
        getJson("/api/hierarchy/activities/${percentEncode(activityId)}/costs")

    /** Order 単位の消費集計 (S3b)。上限は無く、通貨別の totals と明細を返す。 */
    suspend fun getHierarchyOrderCosts(orderId: String): ApiHierarchyExecutorCosts =
        getJson("/api/hierarchy/orders/${percentEncode(orderId)}/costs")

    /** Task 単位の消費集計 (S3b)。上限は無く、通貨別の totals と明細を返す。 */
    suspend fun getHierarchyTaskCosts(taskId: String): ApiHierarchyExecutorCosts =
        getJson("/api/hierarchy/tasks/${percentEncode(taskId)}/costs")

    /** 追加予算申請の一覧。 */
    suspend fun getHierarchyBudgetRequests(activityId: String): List<ApiHierarchyBudgetRequest> =
        getJson("/api/hierarchy/activities/${percentEncode(activityId)}/budget-requests")

    /** 追加予算の申請。 */
    suspend fun createHierarchyBudgetRequest(
        activityId: String,
        budgetId: String,
        amountMinor: Long,
        currency: String,
        reason: String,
    ) = postWrite(
        "/api/hierarchy/activities/${percentEncode(activityId)}/budget-requests",
        HierarchyCreateBudgetRequestBody(budgetId, amountMinor, currency, reason),
    )

    /** 申請の決定。承認者は親 (Root は自己)。 */
    suspend fun decideHierarchyBudgetRequest(requestId: String, approverId: String, approved: Boolean) =
        postWrite(
            "/api/hierarchy/budget-requests/${percentEncode(requestId)}/decide",
            HierarchyDecideBudgetRequestBody(approverId, approved),
        )

    // ---- Hierarchy の作成系。ID はサーバ採番 UUID。読み取りは READ、作成・送信・申請は ORDER_MANAGE。----

    /** Activity の operation 更新 (種別・設定の部分更新、CAS)。応答は更新後の Activity。 */
    suspend fun updateHierarchyOperation(
        activityId: String,
        operationKind: String?,
        operationConfig: Map<String, String>?,
        expectedRevision: Long,
    ): ApiHierarchyActivity {
        val text = postWriteReply(
            "/api/hierarchy/activities/${percentEncode(activityId)}/operation",
            HierarchyUpdateOperationBody(operationKind, operationConfig, expectedRevision),
            HttpMethod.Patch,
        ).text
        return replyJson.decodeFromString<ApiHierarchyActivity>(text)
    }

    /** Activity の作成。応答の id を返す。projectId 省略時は親から継承 (親なしは無所属)。 */
    suspend fun createHierarchyActivity(
        name: String,
        description: String,
        type: String,
        parentId: String?,
        projectId: String? = null,
        domainBinds: List<ApiHierarchyPerm> = emptyList(),
        scopedBinds: List<ApiHierarchyPerm> = emptyList(),
    ): String {
        val text = postWriteText(
            "/api/hierarchy/activities",
            HierarchyCreateActivityBody(
                name, description.takeIf { it.isNotBlank() }, type, parentId, projectId,
                domainBinds.takeIf { it.isNotEmpty() }, scopedBinds.takeIf { it.isNotEmpty() },
            ),
        )
        return replyJson.decodeFromString<HierarchyCreateReply>(text).id
    }

    /** Order の作成 (トップレベル。子 Order は parentOrderId を渡す)。応答の id を返す。 */
    suspend fun createHierarchyOrder(
        title: String,
        description: String,
        activityId: String,
        parentOrderId: String?,
        domainBinds: List<ApiHierarchyPerm> = emptyList(),
        scopedBinds: List<ApiHierarchyPerm> = emptyList(),
    ): String {
        val text = postWriteText(
            "/api/hierarchy/orders",
            HierarchyCreateOrderBody(
                title, description.takeIf { it.isNotBlank() }, activityId, parentOrderId,
                domainBinds.takeIf { it.isNotEmpty() }, scopedBinds.takeIf { it.isNotEmpty() },
            ),
        )
        return replyJson.decodeFromString<HierarchyCreateReply>(text).id
    }

    /** Task の作成。応答の id を返す。 */
    suspend fun createHierarchyTask(
        title: String,
        description: String,
        orderId: String,
        parentTaskId: String?,
        execPerms: List<ApiHierarchyPerm> = emptyList(),
    ): String {
        val text = postWriteText(
            "/api/hierarchy/tasks",
            HierarchyCreateTaskBody(
                title, description.takeIf { it.isNotBlank() }, orderId, parentTaskId,
                execPerms.takeIf { it.isNotEmpty() },
            ),
        )
        return replyJson.decodeFromString<HierarchyCreateReply>(text).id
    }

    /** Message の受領記録。受信側の配送を DELIVERED にする (冪等)。応答の status を返す。 */
    suspend fun acknowledgeHierarchyMessage(messageId: String): String {
        val text = postWriteText("/api/hierarchy/messages/${percentEncode(messageId)}/acknowledge", EmptyJsonBody())
        return replyJson.decodeFromString<ApiHierarchyAck>(text).status
    }

    /** Message の送信。送信可否はサーバーが関係解決して判定する。 */
    suspend fun sendHierarchyMessage(
        senderKind: String,
        senderId: String,
        recipientKind: String,
        recipientId: String,
        type: String,
        content: String,
    ) {
        postWrite(
            "/api/hierarchy/messages",
            HierarchySendMessageBody(
                HierarchyEntityRefBody(senderKind, senderId),
                HierarchyEntityRefBody(recipientKind, recipientId),
                type,
                content,
            ),
        )
    }

    /** 改変要求の申請。応答の id を返す。承認者はサーバーが解決する。 */
    suspend fun requestHierarchyModification(
        targetKind: String,
        targetId: String,
        expectedRevision: Long,
        targetPath: String,
        newValue: String,
        reason: String,
    ): String {
        val text = postWriteText(
            "/api/hierarchy/modifications",
            HierarchyRequestModificationBody(
                targetKind = targetKind,
                targetId = targetId,
                expectedRevision = expectedRevision,
                targetPath = targetPath,
                newValue = newValue,
                reason = reason,
            ),
        )
        return replyJson.decodeFromString<HierarchyCreateReply>(text).id
    }

    /**
     * 停止要求の承認。`POST /api/selfdev/stop-requests/{id}/approve`、本文 `{"digest": "..."}`(一覧で読んだ digest をそのまま返す)。
     * 応答は order の要約(使わない)。409 は状態の競合、403 は権限(root 承認者でない / 自分の要求)。
     */
    suspend fun approveStopRequest(requestId: String, digest: String) =
        postWrite("/api/selfdev/stop-requests/${percentEncode(requestId)}/approve", DigestRequest(digest))

    /**
     * 停止要求の却下。`POST /api/selfdev/stop-requests/{id}/reject`、本文は空の JSON オブジェクト `{}`(JSON の Content-Type が必須)。
     * 理由は取らない(app.js と同じ)。
     */
    suspend fun rejectStopRequest(requestId: String) =
        postWrite("/api/selfdev/stop-requests/${percentEncode(requestId)}/reject", EmptyJsonBody())

    /**
     * 失敗・解放されたタスクの再投入。`POST /api/selfdev/tasks/{id}/requeue`、本文 `{"version": n}`。新しい Run が 1 つ作られる(費用が発生する)。
     * 409 は version の競合、再投入できない状態、または計画が決着済み。403 は権限(GOAL_WRITE)。
     */
    suspend fun requeueTask(taskId: String, version: Long) =
        postWrite("/api/selfdev/tasks/${percentEncode(taskId)}/requeue", VersionRequest(version))

    /**
     * 自律運転の状態。`GET /api/selfdev/autopilot`。503 `AUTOPILOT_DISABLED` は無効(節を出さない)、403 は READ の無い利用者。
     */
    suspend fun getAutopilot(): ApiAutopilot = getJson("/api/selfdev/autopilot")

    /** 自律運転の一時停止。`POST /api/selfdev/autopilot/pause`、本文は空の JSON オブジェクト `{}`。403 は ORDER_MANAGE の無い利用者。 */
    suspend fun pauseAutopilot() = postWrite("/api/selfdev/autopilot/pause", EmptyJsonBody())

    /** 自律運転の再開。`POST /api/selfdev/autopilot/resume`、本文 `{}`。 */
    suspend fun resumeAutopilot() = postWrite("/api/selfdev/autopilot/resume", EmptyJsonBody())

    /** サーキットブレーカーの手動再開(連続失敗の数を 0 に戻す)。`POST /api/selfdev/autopilot/reset-breaker`、本文 `{}`。 */
    suspend fun resetAutopilotBreaker() = postWrite("/api/selfdev/autopilot/reset-breaker", EmptyJsonBody())

    /**
     * order の一時停止。`POST /api/selfdev/orders/{id}/pause`、本文 `{"version": n}`(読んだ version)。
     * 409 は状態・version の競合、403 は権限(ORDER_MANAGE)。
     */
    suspend fun pauseOrder(orderId: String, version: Long) =
        postWrite("/api/selfdev/orders/${percentEncode(orderId)}/pause", VersionRequest(version))

    /**
     * order の再開。`POST /api/selfdev/orders/{id}/resume`、本文 `{"version": n}`。LIMIT_REACHED / EXPIRED の一時停止は 409。
     */
    suspend fun resumeOrder(orderId: String, version: Long) =
        postWrite("/api/selfdev/orders/${percentEncode(orderId)}/resume", VersionRequest(version))

    /**
     * order の延長(運用者のみ)。`POST /api/selfdev/orders/{id}/extend`、本文 `{"version": n, "addCycles": 1.., "extendDays": 1..14}`。
     * 読んだ version を送る。どちらかは null でよい(その項目は延ばさない)。400 は上限・期限の超過(MAX_CYCLES_INVALID など)、
     * 409 は版の競合(STALE)や延長できない状態(NOT_ROOT など)。判定の詳細は OrderExtendRules.kt。
     */
    suspend fun extendOrder(orderId: String, version: Long, addCycles: Int?, extendDays: Int?) =
        postWrite("/api/selfdev/orders/${percentEncode(orderId)}/extend", ExtendOrderBody(version, addCycles, extendDays))

    /**
     * order の停止要求。`POST /api/selfdev/orders/{id}/stop-requests`、本文 `{"version": n, "reasonCode": "..."}`。
     * reasonCode は要求できる 4 種のいずれか(一覧から選ぶ)。承認されるまで order は止まらない。403 は権限(STOP_REQUEST)。
     */
    suspend fun requestOrderStop(orderId: String, version: Long, reasonCode: String) =
        postWrite("/api/selfdev/orders/${percentEncode(orderId)}/stop-requests", OrderStopRequest(version, reasonCode))

    /**
     * 待っている停止要求の取り消し。`POST /api/selfdev/stop-requests/{id}/cancel`、本文 `{}`。
     * 403 は要求者でも停止の判断者でもない時。取り消すと order は一時停止中になる。
     */
    suspend fun cancelOrderStopRequest(requestId: String) =
        postWrite("/api/selfdev/stop-requests/${percentEncode(requestId)}/cancel", EmptyJsonBody())

    /**
     * Task への依頼の一覧(ADR 0025)。`GET /api/projects/{id}/requests`。自分の依頼と、判断者なら他人の PENDING も含む
     * (サーバーが最大 50 件に絞る)。未分類には依頼が無いので呼ばない。
     */
    suspend fun getTaskRequests(projectId: String): List<ApiTaskRequest> =
        getJson(ProjectApi.taskRequests(projectId))

    /**
     * 依頼の作成。`POST /api/projects/{id}/requests`、本文 `{"title": "...", "idempotencyKey": "..."}`。
     * 201 は新しい依頼、200 は同じキーの再送(同じ依頼)。409 は同じキーを違う内容(題名)で使ったとき。
     * 403 は権限(REQUEST_SUBMIT)。
     */
    suspend fun submitTaskRequest(projectId: String, title: String, idempotencyKey: String) =
        postWrite(ProjectApi.taskRequests(projectId), SubmitTaskRequestBody(title, idempotencyKey))

    /**
     * 依頼の承認。`POST /api/projects/{id}/requests/{rid}/approve`、本文 `{}`。承認すると依頼者の Run が 1 本できる。
     * 403 は権限(REQUEST_DECIDE)か自分の依頼、409 は PENDING でない(既に判断済み)。
     */
    suspend fun approveTaskRequest(projectId: String, requestId: String) =
        postWrite(ProjectApi.taskRequest(projectId, requestId, "approve"), EmptyJsonBody())

    /** 依頼の却下。`POST .../{rid}/reject`、本文 `{"reason": "..."}`(理由は省略できる)。 */
    suspend fun rejectTaskRequest(projectId: String, requestId: String, reason: String? = null) =
        postWrite(ProjectApi.taskRequest(projectId, requestId, "reject"), RejectTaskRequestBody(reason?.takeIf { it.isNotBlank() }))

    /**
     * 自分の依頼の取り消し。`POST .../{rid}/cancel`、本文 `{}`。取消は依頼者だけ(PENDING の間だけ)。
     * 他人の依頼は 404、PENDING でなければ 409。
     */
    suspend fun cancelTaskRequest(projectId: String, requestId: String) =
        postWrite(ProjectApi.taskRequest(projectId, requestId, "cancel"), EmptyJsonBody())

    /**
     * 書き込みの共通処理。2xx 以外は [ApiException](HTTP ステータス付き)を投げる。通信の失敗は status を null にした [ApiException]。
     * 応答の本文は読まない(承認の応答は使わないため、本文の形の違いで成功を失敗にしない)。
     */
    private suspend inline fun <reified B : Any> postWrite(path: String, body: B, actingActivityId: String? = null) {
        postWriteText(path, body, actingActivityId)
    }

    /** [postWriteReply] の本文の文字列だけを返す版。応答の本文の `status` などを読む時に使う。 */
    private suspend inline fun <reified B : Any> postWriteText(path: String, body: B, actingActivityId: String? = null): String =
        postWriteReply(path, body, actingActivityId = actingActivityId).text

    /** 書き込みの動詞を選べる版(PUT / DELETE。応答の本文は読まない)。 */
    private suspend inline fun <reified B : Any> writeWith(verb: HttpMethod, path: String, body: B) {
        postWriteReply(path, body, verb)
    }

    private suspend inline fun <reified B : Any> writeReply(verb: HttpMethod, path: String, body: B): WriteReply =
        postWriteReply(path, body, verb)

    /**
     * [postWrite] の本文とステータスを返す版。セッション切れの後は送らない。送信中は [ApiSession.hold] で定期更新を止める。
     * 204 は本文なしの成功。2xx で JSON でない応答はサインイン画面への追従とみなし、セッション切れにする(旧 UI と同じ)。
     */
    private suspend inline fun <reified B : Any> postWriteReply(
        path: String,
        body: B,
        verb: HttpMethod = HttpMethod.Post,
        /** 本人操作の主体 (docs/design/23)。指定すると `X-Acting-Activity` を送る。 */
        actingActivityId: String? = null,
    ): WriteReply {
        checkSession()
        ApiSession.hold()
        try {
            val response = try {
                client.request(path) {
                    method = verb
                    contentType(ContentType.Application.Json)
                    applyOperationContext(actingActivityId)
                    setBody(body)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ApiException(null, NETWORK_FAILURE)
            }
            if (!response.status.isSuccess()) {
                throw failureOf(response, quiet = false)
            }
            if (response.status == HttpStatusCode.NoContent) {
                return WriteReply(response.status.value, "")
            }
            if (!isJson(response)) {
                throw sessionLost(quiet = false)
            }
            val text = try {
                response.bodyAsText()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ""
            }
            return WriteReply(response.status.value, text)
        } finally {
            ApiSession.unhold()
        }
    }

    /**
     * 非 2xx の応答を [ApiException] にする。401 はセッション切れ(quiet を除く)。サーバーの `error` と機械の `code` は固定の形のものだけ残す。
     */
    private suspend fun failureOf(response: HttpResponse, quiet: Boolean): ApiException {
        val text = try {
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ""
        }
        val error = ERROR_FIELD.find(text)?.groupValues?.get(1) ?: response.status.description
        val code = CODE_FIELD.find(text)?.groupValues?.get(1)
        if (ApiOperationContext.isPrivilegeErrorCode(code)) ApiOperationContext.leavePrivileged()
        if (response.status.value == 401 && !quiet) {
            ApiSession.markExpired()
        }
        return ApiException(response.status.value, error, code)
    }

    /** セッションが切れた時の例外。quiet でなければ [ApiSession] を切れた状態にする。 */
    private fun sessionLost(quiet: Boolean): ApiException {
        if (!quiet) ApiSession.markExpired()
        return ApiException(401, SESSION_DETAIL)
    }

    /** 切れた後は /api へ要求を送らない(旧 UI の apiFetch の先頭の判定)。 */
    private fun checkSession() {
        if (ApiSession.expired) throw ApiException(401, SESSION_DETAIL)
    }

    /** JSON の応答か(`application/json`、パラメータは問わない)。 */
    private fun isJson(response: HttpResponse): Boolean =
        response.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
            ?.equals("application/json", ignoreCase = true) == true

    /** server-sent events の応答か(`text/event-stream`、パラメータは問わない)。 */
    private fun isEventStream(response: HttpResponse): Boolean =
        response.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
            ?.equals("text/event-stream", ignoreCase = true) == true

    /**
     * server-sent event のフレームを channel が閉じるまで読み、既知のイベントを受けた順に [onEvent] へ渡す。フレームは空行で終わる。
     * 名前が無いフレーム、コメント行、知らない欄は読み捨てる。
     */
    private suspend fun readChatFrames(channel: ByteReadChannel, onEvent: (ChatStreamEvent) -> Unit) {
        var name: String? = null
        val data = StringBuilder()
        while (true) {
            val line = channel.readUTF8Line() ?: break
            when {
                line.isEmpty() -> {
                    name?.let { chatStreamEventOf(it, data.toString()) }?.let(onEvent)
                    name = null
                    data.clear()
                }
                line.startsWith("event:") -> name = line.removePrefix("event:").removePrefix(" ")
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.removePrefix("data:").removePrefix(" "))
                }
            }
        }
    }

    /**
     * Run の解放(運用者)。UNKNOWN は `POST .../release`、束縛なしの PR は `POST .../release-unbound-pr`(パスは [releasePath])。
     * 本文は `{"reason": "..."}` だけ(サーバーは余計なフィールドを拒否する)。冪等キーは取らない。
     * 409 は状態が変わった、404 は無い Run、400 は理由の形式、403 は権限(BUDGET_OVERRIDE)。
     */
    suspend fun releaseRun(runId: String, kind: ReleaseKind, reason: String) =
        postWrite(releasePath(runId, kind), ReasonRequest(reason))

    suspend fun setDailyLimit(jpy: String) =
        writeWith(HttpMethod.Put, "/api/admin/budget/daily", SetDailyLimitRequest(jpy))

    suspend fun clearDailyLimit() =
        writeWith(HttpMethod.Delete, "/api/admin/budget/daily", EmptyJsonBody())

    /**
     * 未確定の予約の解除(運用者)。`POST /api/admin/budget/acknowledge`。本文は scopeId・period・reservationKey(一覧の行の値)、
     * evidence・reason(trim 済み)、actualAmountJpy(任意。空欄なら送らない = 実額不明)。冪等キーは取らない(同じ解除は
     * サーバーが ALREADY_ACKNOWLEDGED で返す)。400 は code に TOO_LARGE / NOT_COMPARABLE が入ることがある。
     * 戻り値は「既に解除済みだった」なら true(応答の status が ALREADY_ACKNOWLEDGED)。
     */
    suspend fun acknowledgeBudget(
        scopeId: String,
        period: String,
        reservationKey: String,
        actualAmountJpy: String?,
        evidence: String,
        reason: String,
    ): Boolean {
        val body = buildJsonObject {
            put("scopeId", scopeId)
            put("period", period)
            put("reservationKey", reservationKey)
            if (actualAmountJpy != null) put("actualAmountJpy", actualAmountJpy)
            put("evidence", evidence)
            put("reason", reason)
        }
        val text = postWriteText("/api/admin/budget/acknowledge", body)
        return ACK_STATUS_ALREADY.containsMatchIn(text)
    }

    // ---- 担当(Assignee)の管理。サーバーは SelfDevAssigneeRoutes.kt。トークンの平文は発行の応答にだけある ----

    /** 担当の一覧。[projectId] が null なら全部、あれば別名 `GET /api/projects/{id}/assignees`(そのプロジェクトのメンバー)。 */
    suspend fun getAssigneesIn(projectId: String?): List<ApiAssignee> =
        getJson(ProjectApi.assignees(projectId))

    /** 担当の作成。`POST /api/selfdev/assignees`、本文 `{displayName, role}`。201。 */
    suspend fun createAssignee(displayName: String, role: String) =
        postWrite("/api/selfdev/assignees", CreateAssigneeBody(displayName, role))

    /** ロールの変更。`POST .../{id}/role`、本文 `{role, version}`。409 は version の競合。 */
    suspend fun changeAssigneeRole(assigneeId: String, role: String, version: Long) =
        postWrite("/api/selfdev/assignees/${percentEncode(assigneeId)}/role", ChangeRoleBody(role, version))

    /** 有効化・無効化。`POST .../{id}/enable` または `.../disable`、本文 `{version}`。無効化はトークンを全部失効する。 */
    suspend fun setAssigneeEnabled(assigneeId: String, enabled: Boolean, version: Long) {
        val action = if (enabled) "enable" else "disable"
        postWrite("/api/selfdev/assignees/${percentEncode(assigneeId)}/$action", VersionRequest(version))
    }

    /**
     * 担当の詳細(メンバーとトークン)。`GET .../{id}/members` と `GET .../{id}/tokens`。形の合わない参照は除く。
     * どちらかが失敗したら例外(呼び出し側が文言を出す)。
     */
    suspend fun getAssigneeDetail(assigneeId: String): ApiAssigneeDetail {
        val id = percentEncode(assigneeId)
        val members: List<ApiMemberRef> = getJson("/api/selfdev/assignees/$id/members")
        val tokens: List<ApiAssigneeToken> = getJson("/api/selfdev/assignees/$id/tokens")
        return ApiAssigneeDetail(
            memberRefs = members.map { it.memberRef }.filter { isValidAssigneeRef(it) },
            tokens = tokens.filter { isValidAssigneeRef(it.tokenRef) },
        )
    }

    /** 人(Keycloak の sub)の紐付け。`POST .../{id}/members`、本文 `{sub}`。201(応答の memberRef は使わない)。 */
    suspend fun bindAssigneeMember(assigneeId: String, sub: String) =
        postWrite("/api/selfdev/assignees/${percentEncode(assigneeId)}/members", BindMemberBody(sub))

    /** 紐付けの解除。`DELETE .../{id}/members/{memberRef}`、本文は `{}`(サーバーは JSON の Content-Type を要求する)。204。 */
    suspend fun unbindAssigneeMember(assigneeId: String, memberRef: String) {
        postWriteReply(
            "/api/selfdev/assignees/${percentEncode(assigneeId)}/members/${percentEncode(memberRef)}",
            EmptyJsonBody(),
            HttpMethod.Delete,
        )
    }

    /**
     * トークンの発行。`POST .../{id}/tokens`、本文 `{ttlDays}`。201 の応答に平文が入る。
     * 戻り値の平文は呼び出し側が 1 度だけ使い、保持しない。
     */
    suspend fun issueAssigneeToken(assigneeId: String, ttlDays: Int): ApiIssuedToken {
        val text = postWriteText("/api/selfdev/assignees/${percentEncode(assigneeId)}/tokens", IssueTokenBody(ttlDays))
        return try {
            replyJson.decodeFromString<ApiIssuedToken>(text)
        } catch (e: Exception) {
            throw ApiException(null, "response is not the expected format")
        }
    }

    /** トークンの失効。`POST .../{id}/tokens/{tokenRef}/revoke`、本文 `{}`。204。 */
    suspend fun revokeAssigneeToken(assigneeId: String, tokenRef: String) =
        postWrite("/api/selfdev/assignees/${percentEncode(assigneeId)}/tokens/${percentEncode(tokenRef)}/revoke", EmptyJsonBody())

    // ---- 記憶の操作。サーバーは SelfDevMemoryRoutes.kt。一覧は本文を返さない未検証の文章を含む(本文は null) ----

    /**
     * 記憶の 1 ページ。`GET /api/selfdev/memory?limit=20&offset=N[&kind][&tier]`。[projectId] があれば別名
     * `GET /api/projects/{id}/memory?...`(project は path で渡す)。
     */
    suspend fun getMemoryPage(filter: MemoryListFilter, offset: Int, projectId: String?): ApiMemoryPage =
        getJson(ProjectApi.withQuery(ProjectApi.memory(projectId), memoryListQuery(filter, offset, null)))

    /** 個別の削除。`POST /api/selfdev/memory/{id}/delete`、本文 `{reason}`(理由は trim 済み)。404 は既に無い。 */
    suspend fun deleteMemory(recordId: String, reason: String) =
        postWrite("/api/selfdev/memory/${percentEncode(recordId)}/delete", ReasonRequest(reason))

    /**
     * 条件での削除。`POST /api/selfdev/memory/delete-by-condition`。本文は条件(kind・tier のうち選んだもの)と dryRun。
     * 本削除(dryRun = false)には理由が要る。dryRun は件数だけを返す。409 は上限超え(matched を含む)。
     */
    suspend fun deleteMemoriesByCondition(filter: MemoryListFilter, dryRun: Boolean, reason: String?): ApiMemoryCondition {
        val body = buildJsonObject {
            filter.kind?.let { put("kind", it) }
            filter.tier?.let { put("tier", it) }
            put("dryRun", dryRun)
            if (reason != null) put("reason", reason)
        }
        val text = postWriteText("/api/selfdev/memory/delete-by-condition", body)
        return try {
            replyJson.decodeFromString<ApiMemoryCondition>(text)
        } catch (e: Exception) {
            throw ApiException(null, "response is not the expected format")
        }
    }

    /**
     * チャットのセッション取得。`GET /api/projects/{id}/chat`。404 はセッション未作成。
     */
    suspend fun getChatSession(projectId: String): ApiChatSession =
        getJson("/api/projects/${percentEncode(projectId)}/chat")

    /**
     * チャットメッセージ送信。`POST /api/projects/{id}/chat`、本文 `{content, title}`。
     * 既存のセッションがあればそこに追加、無ければ title で新規作成。201。返信は作らない(返信つきの送信は [streamChatReply])。
     */
    suspend fun sendChatMessage(projectId: String, content: String, title: String = "") =
        postWrite(
            "/api/projects/${percentEncode(projectId)}/chat",
            ChatSendMessageRequest(content, title),
        )

    /**
     * チャットへの送信と AI の返信の受信。`POST /api/projects/{id}/chat/stream`(server-sent events)。受けたイベントから順に [onEvent] を呼ぶ。
     * 正常な終わりは [ChatStreamEvent.Done]、返信できなかった時は [ChatStreamEvent.Failed] で、どちらの後にも何も来ない。
     * 両方が来ないまま接続が終わったら status を null にした [ApiException]。404 は返信の機能が無いサーバー(呼び出し側は [sendChatMessage] へ戻す)。
     * 2xx で event-stream でない応答はサインイン画面への追従とみなし、セッション切れにする(旧 UI と同じ)。
     */
    suspend fun streamChatReply(projectId: String, content: String, title: String = "", onEvent: (ChatStreamEvent) -> Unit) {
        checkSession()
        ApiSession.hold()
        var terminal = false
        try {
            try {
                client.preparePost("/api/projects/${percentEncode(projectId)}/chat/stream") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "text/event-stream")
                    setBody(ChatSendMessageRequest(content, title))
                }.execute { response ->
                    if (!response.status.isSuccess()) throw failureOf(response, quiet = false)
                    if (!isEventStream(response)) throw sessionLost(quiet = false)
                    readChatFrames(response.bodyAsChannel()) { event ->
                        if (event is ChatStreamEvent.Done || event is ChatStreamEvent.Failed) terminal = true
                        onEvent(event)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                throw e
            } catch (e: Exception) {
                throw ApiException(null, NETWORK_FAILURE)
            }
            if (!terminal) throw ApiException(null, NETWORK_FAILURE)
        } finally {
            ApiSession.unhold()
        }
    }


    /**
     * チャットの提案を確定する。`POST /api/projects/{id}/chat/actions/{actionId}/confirm`、本文 `{}`。サーバーが提案の操作
     * (周の開始・放棄)を実行し、結果の固定コードを返す。409 は既に処理済み。403 は権限(運用者のみ、AI 不可)。
     */
    suspend fun confirmChatAction(projectId: String, actionId: String): ApiChatActionResult {
        val text = postWriteText("/api/projects/${percentEncode(projectId)}/chat/actions/${percentEncode(actionId)}/confirm", EmptyJsonBody())
        return replyJson.decodeFromString(ApiChatActionResult.serializer(), text)
    }

    /** 提案を却下する。`POST .../chat/actions/{actionId}/dismiss`、本文 `{}`。何も実行しない。 */
    suspend fun dismissChatAction(projectId: String, actionId: String): ApiChatActionResult {
        val text = postWriteText("/api/projects/${percentEncode(projectId)}/chat/actions/${percentEncode(actionId)}/dismiss", EmptyJsonBody())
        return replyJson.decodeFromString(ApiChatActionResult.serializer(), text)
    }

    // ---- Plan / Planner / Project (docs/design/20-plan-project.md, docs/design/21 §2) ----

    /** 計画の一覧。`GET /api/plans`。全件 (読み取り READ)。 */
    suspend fun getPlans(): List<ApiPlan> = getJson("/api/plans")

    /** その Activity が参加している計画 (一覧の「参加中」)。`GET /api/plans?plannerActivityId=`。 */
    suspend fun getPlansWithPlanner(activityId: String): List<ApiPlan> =
        getJson("/api/plans?plannerActivityId=${percentEncode(activityId)}")

    /** その Activity が受けた招待 (一覧の「招待待ち」)。`GET /api/invitations?activityId=&pending=`。 */
    suspend fun getPlanInvitationsFor(activityId: String, pending: Boolean = true): List<ApiPlanInvitation> =
        getJson(
            "/api/invitations?activityId=${percentEncode(activityId)}" +
                if (pending) "" else "&pending=false",
        )

    /** 計画の詳細。`GET /api/plans/{id}`。404 は無い計画。 */
    suspend fun getPlan(planId: String): ApiPlan = getJson("/api/plans/${percentEncode(planId)}")

    /** Plan の Planner。`GET /api/plans/{id}/planners`。離脱者も履歴として残る。 */
    suspend fun getPlanPlanners(planId: String): List<ApiPlanPlanner> =
        getJson("/api/plans/${percentEncode(planId)}/planners")

    /** Plan の招待。`GET /api/plans/{id}/invitations`。 */
    suspend fun getPlanInvitations(planId: String): List<ApiPlanInvitation> =
        getJson("/api/plans/${percentEncode(planId)}/invitations")

    /** 招待を 1 件だけ読む。`GET /api/invitations/{invitationId}`。通知からの入口 (`#/invitations/<id>`) で使う。 */
    suspend fun getPlanInvitation(invitationId: String): ApiPlanInvitation =
        getJson("/api/invitations/${percentEncode(invitationId)}")

    /** Plan 内の議論 (Discussion)。`GET /api/plans/{id}/messages`。順序は (createdAt, id) 昇順。 */
    suspend fun getPlanMessages(planId: String): List<ApiPlanMessage> =
        getJson("/api/plans/${percentEncode(planId)}/messages")

    /** 議論への送信。`POST /api/plans/{id}/messages` (201)。送信者は書き込める状態の Planner。 */
    suspend fun sendPlanMessage(
        planId: String,
        senderPlannerId: String,
        content: String,
        recipientPlannerId: String? = null,
        actingActivityId: String? = null,
    ): ApiPlanMessage = replyJson.decodeFromString(
        postWriteText(
            "/api/plans/${percentEncode(planId)}/messages",
            SendPlanMessageBody(senderPlannerId, recipientPlannerId, content),
            actingActivityId,
        ),
    )

    /** Plan の Revision (提案の履歴)。`GET /api/plans/{id}/revisions`。番号順。 */
    suspend fun getPlanRevisions(planId: String): List<ApiPlanRevision> =
        getJson("/api/plans/${percentEncode(planId)}/revisions")

    /** Revision への Planner の判断 (docs/design/27)。`GET /api/plans/{id}/revisions/{revisionId}/judgements`。 */
    suspend fun getPlanJudgements(planId: String, revisionId: String): ApiPlanJudgements =
        getJson("/api/plans/${percentEncode(planId)}/revisions/${percentEncode(revisionId)}/judgements")

    /**
     * Planner の判断 (賛同・反対) を Revision に記録する。`POST .../revisions/{revisionId}/judgements` (201)。
     * 書き込みはその Planner の本人操作なので [actingActivityId] を送る (docs/design/23)。
     */
    suspend fun judgePlanRevision(
        planId: String,
        revisionId: String,
        plannerId: String,
        verdict: String,
        comment: String = "",
        actingActivityId: String? = null,
    ): ApiPlanJudgement = replyJson.decodeFromString(
        postWriteText(
            "/api/plans/${percentEncode(planId)}/revisions/${percentEncode(revisionId)}/judgements",
            JudgePlanRevisionBody(plannerId, verdict, comment),
            actingActivityId,
        ),
    )

    /** Planner のコンテキスト (docs/design/26)。`GET /api/plans/{id}/planners/{plannerId}/context`。 */
    suspend fun getPlanPlannerContext(planId: String, plannerId: String): ApiPlanPlannerContext =
        getJson("/api/plans/${percentEncode(planId)}/planners/${percentEncode(plannerId)}/context")

    /** Planner の作業メモ (docs/design/26)。`GET /api/plans/{id}/planners/{plannerId}/memory`。 */
    suspend fun getPlanMemory(planId: String, plannerId: String): List<ApiPlanMemory> =
        getJson("/api/plans/${percentEncode(planId)}/planners/${percentEncode(plannerId)}/memory")

    /**
     * Planner の作業メモを追加する。`POST /api/plans/{id}/planners/{plannerId}/memory` (201)。
     * 書き込みはその Planner の本人操作なので [actingActivityId] を送る (docs/design/23)。
     */
    suspend fun addPlanMemory(
        planId: String,
        plannerId: String,
        content: String,
        actingActivityId: String? = null,
    ): ApiPlanMemory = replyJson.decodeFromString(
        postWriteText(
            "/api/plans/${percentEncode(planId)}/planners/${percentEncode(plannerId)}/memory",
            SavePlanMemoryBody(content),
            actingActivityId,
        ),
    )

    /** 計画策定費用 (docs/design/25)。`GET /api/plans/{id}/costs`。Planner ごとの合計と記録の一覧。 */
    suspend fun getPlanCosts(planId: String): ApiPlanCosts =
        getJson("/api/plans/${percentEncode(planId)}/costs")

    /**
     * Planner の計画策定費用を記録する。`POST /api/plans/{id}/planners/{plannerId}/costs` (201)。
     * 費用は対応 Activity の予算から消費され、足りなければ 409 (INSUFFICIENT_BUDGET)。
     */
    suspend fun recordPlanPlannerCost(
        planId: String,
        plannerId: String,
        amountMinor: Long,
        currency: String = "JPY",
        costType: String = "LLM",
        note: String = "",
    ): ApiPlanPlannerCost = replyJson.decodeFromString(
        postWriteText(
            "/api/plans/${percentEncode(planId)}/planners/${percentEncode(plannerId)}/costs",
            RecordPlanCostBody(amountMinor, currency, costType, note),
        ),
    )

    /** Plan の監査ログ (docs/design/24)。`GET /api/plans/{id}/audit`。順序は (occurredAt, id) 昇順。 */
    suspend fun getPlanAudit(planId: String): List<ApiPlanAuditEvent> =
        getJson("/api/plans/${percentEncode(planId)}/audit")

    /**
     * 計画の作成。`POST /api/plans` (201)。[type] は "CREATE" / "REPLAN"。
     * REPLAN は対象 Project が必須で、基準 Revision は対象の現在 Revision と一致させる (不一致は 409、無い Project は 404)。
     * Revision を持たない既存 Project は基準を省略できる (適用で Revision 1 が作られる、docs/design/28)。
     * [createdBy] は作成する Activity (存在しないと 404)。
     */
    suspend fun createPlan(
        type: String,
        createdBy: String,
        name: String,
        description: String = "",
        targetProjectId: String? = null,
        baseProjectRevisionId: String? = null,
    ): ApiPlan = replyJson.decodeFromString(
        postWriteText(
            "/api/plans",
            CreatePlanBody(type, createdBy, name, description, targetProjectId, baseProjectRevisionId),
        ),
    )

    /** 招待。`POST /api/plans/{id}/invitations` (201)。409 は二重招待。 */
    suspend fun invitePlanPlanner(planId: String, activityId: String): ApiPlanInvitation = replyJson.decodeFromString(
        postWriteText("/api/plans/${percentEncode(planId)}/invitations", InvitePlanBody(activityId)),
    )

    /** 招待の承諾。`POST /api/plans/{id}/invitations/{invitationId}/accept`。承諾すると Planner が作られる。 */
    /** 承諾。招待された Activity を [actingActivityId] で示す (サーバが一致を検査)。 */
    suspend fun acceptPlanInvitation(
        planId: String,
        invitationId: String,
        role: String? = null,
        actingActivityId: String? = null,
    ) = postWrite(
        "/api/plans/${percentEncode(planId)}/invitations/${percentEncode(invitationId)}/accept",
        AcceptPlanBody(role),
        actingActivityId,
    )

    /** 招待の辞退。`POST .../decline`。 */
    suspend fun declinePlanInvitation(planId: String, invitationId: String, actingActivityId: String? = null) =
        postWrite(
            "/api/plans/${percentEncode(planId)}/invitations/${percentEncode(invitationId)}/decline",
            EmptyJsonBody(),
            actingActivityId,
        )

    /** 招待の取消 (作成者/Planner の管理操作)。`POST .../invitations/{invitationId}/revoke`。PENDING からのみ。 */
    suspend fun revokePlanInvitation(planId: String, invitationId: String) =
        postWrite(
            "/api/plans/${percentEncode(planId)}/invitations/${percentEncode(invitationId)}/revoke",
            EmptyJsonBody(),
        )

    /** Planner の離脱 (自発)。`POST /api/plans/{id}/planners/{plannerId}/leave`。履歴は残る。 */
    suspend fun leavePlanPlanner(planId: String, plannerId: String, actingActivityId: String? = null) =
        postWrite(
            "/api/plans/${percentEncode(planId)}/planners/${percentEncode(plannerId)}/leave",
            EmptyJsonBody(),
            actingActivityId,
        )

    /** Planner の参加解除 (運用者)。`POST .../remove`。履歴は残る。 */
    suspend fun removePlanPlanner(planId: String, plannerId: String) =
        postWrite("/api/plans/${percentEncode(planId)}/planners/${percentEncode(plannerId)}/remove", EmptyJsonBody())

    /** Project Definition の提案を Revision として固定する。`POST /api/plans/{id}/revisions` (201)。 */
    suspend fun addPlanRevision(
        planId: String,
        plannerId: String,
        definition: ApiPlanDefinition,
        rationale: String = "",
        actingActivityId: String? = null,
    ): ApiPlanRevision = replyJson.decodeFromString(
        postWriteText(
            "/api/plans/${percentEncode(planId)}/revisions",
            AddPlanRevisionBody(plannerId, definition, rationale),
            actingActivityId,
        ),
    )

    /** 評価フェーズへ (PLANNING → REVIEWING)。`POST /api/plans/{id}/review`。 */
    suspend fun openPlanReview(planId: String) =
        postWrite("/api/plans/${percentEncode(planId)}/review", EmptyJsonBody())

    /** 計画の確定 (REVIEWING → FINALIZED)。`POST /api/plans/{id}/finalize`。409 は Active Revision が違う・ACTIVE Planner がいない。 */
    suspend fun finalizePlan(planId: String, revisionId: String) =
        postWrite("/api/plans/${percentEncode(planId)}/finalize", FinalizePlanBody(revisionId))

    /** 確定した計画を Project へ反映する。`POST /api/plans/{id}/apply` (作成は 201、再適用は 200)。冪等。 */
    suspend fun applyPlan(planId: String): ApiPlanApplyReply = replyJson.decodeFromString(
        postWriteText("/api/plans/${percentEncode(planId)}/apply", EmptyJsonBody()),
    )

    /** Plan の状態変更 (一時停止・取り消し・アーカイブ・再開)。`POST /api/plans/{id}/status`。遷移表に無ければ 409。 */
    suspend fun changePlanStatus(planId: String, status: String, reason: String = "") =
        postWrite("/api/plans/${percentEncode(planId)}/status", PlanStatusBody(status, reason))

    /** Plan から作られた Project。`GET /api/plan-projects/{id}`。404 は無い Project。 */
    suspend fun getPlanProject(projectId: String): ApiPlanProject =
        getJson("/api/plan-projects/${percentEncode(projectId)}")

    /** 子 Project。`GET /api/plan-projects/{id}/children`。 */
    suspend fun getPlanProjectChildren(projectId: String): List<ApiPlanProject> =
        getJson("/api/plan-projects/${percentEncode(projectId)}/children")

    /** Project の Revision 履歴 (由来の Plan と Plan Revision を含む)。`GET /api/plan-projects/{id}/revisions`。 */
    suspend fun getPlanProjectRevisions(projectId: String): List<ApiPlanProjectRevision> =
        getJson("/api/plan-projects/${percentEncode(projectId)}/revisions")

    /** Project の監査ログ (生成・改変・状態変更、docs/design/24)。`GET /api/plan-projects/{id}/audit`。 */
    suspend fun getPlanProjectAudit(projectId: String): List<ApiPlanAuditEvent> =
        getJson("/api/plan-projects/${percentEncode(projectId)}/audit")

    /** Project の状態変更。`POST /api/plan-projects/{id}/status`。reason は監査ログに残る。 */
    suspend fun changePlanProjectStatus(projectId: String, status: String, reason: String = "") =
        postWrite("/api/plan-projects/${percentEncode(projectId)}/status", PlanStatusBody(status, reason))

    // ---- 操作コンテキスト (V87: 通常は User Activity、特権は短期付与) ----

    /** 通常モードで選択できる User Activity。対応付けられた ACTIVE な USER だけ。無ければ空。 */
    suspend fun getOperationUserActivities(): List<ApiOperationUserActivity> =
        getJson("/api/operation-context/user-activities", quiet = true)

    /** User Activity の対応付け一覧 (ASSIGNEE_MANAGE、特権モードの Activity Permissions から使う)。 */
    suspend fun getOperationUserActivityMembers(activityId: String): List<ApiOperationUserActivityMember> =
        getJson("/api/operation-context/activities/${percentEncode(activityId)}/members")

    /** 対応付けの候補 (担当に紐付く認証ユーザー)。一覧から選んで対応付けるために使う。 */
    suspend fun getOperationMemberCandidates(): List<ApiOperationMemberCandidate> =
        getJson("/api/operation-context/member-candidates")

    /** 認証ユーザーの Keycloak の sub を User Activity に対応付ける (owner key はサーバが組み立てる)。 */
    suspend fun addOperationUserActivityMemberBySub(activityId: String, sub: String) =
        postWrite(
            "/api/operation-context/activities/${percentEncode(activityId)}/members",
            OperationUserActivityMemberSubBody(sub),
        )

    /** 候補一覧の memberRef で User Activity に対応付ける (owner key を画面に出さない経路)。 */
    suspend fun addOperationUserActivityMemberByRef(activityId: String, memberRef: String) =
        postWrite(
            "/api/operation-context/activities/${percentEncode(activityId)}/members",
            OperationUserActivityMemberRefBody(memberRef),
        )

    /** memberRef で対応付けを解除する。 */
    suspend fun removeOperationUserActivityMember(activityId: String, memberRef: String) =
        writeWith(
            HttpMethod.Delete,
            "/api/operation-context/activities/${percentEncode(activityId)}/members/${percentEncode(memberRef)}",
            EmptyJsonBody(),
        )

    /** 特権モードの開始 (サーバ側で許可された利用者のみ)。短期トークンを保存し、以降の要求に付ける。 */
    suspend fun startPrivilegedMode(): ApiPrivilegedGrant {
        val grant = replyJson.decodeFromString(
            ApiPrivilegedGrant.serializer(),
            postWriteText("/api/operation-context/privileged/start", EmptyJsonBody()),
        )
        ApiOperationContext.enterPrivileged(grant.token, grant.expiresInSeconds)
        return grant
    }

    /** 特権モードの終了。サーバの付与を失効させ、ローカルのトークンも破棄する。 */
    suspend fun stopPrivilegedMode() {
        try {
            postWrite("/api/operation-context/privileged/stop", EmptyJsonBody())
        } finally {
            ApiOperationContext.leavePrivileged()
        }
    }

    private val replyJson = Json { ignoreUnknownKeys = true; isLenient = true }

    private val ERROR_FIELD = Regex("\"error\"\\s*:\\s*\"([^\"]{0,200})\"")
    private val CODE_FIELD = Regex("\"code\"\\s*:\\s*\"([A-Z_]{1,32})\"")
    private val ACK_STATUS_ALREADY = Regex("\"status\"\\s*:\\s*\"ALREADY_ACKNOWLEDGED\"")
    private const val NETWORK_FAILURE = "network"
    private const val SESSION_DETAIL = "session expired"
}

@Serializable private class OperationUserActivityMemberSubBody(val sub: String)

@Serializable private class OperationUserActivityMemberRefBody(val memberRef: String)

@Serializable private class DigestRequest(val digest: String)

@Serializable private class ReasonRequest(val reason: String)


@Serializable private class VersionRequest(val version: Long)

/** repo の登録の本文(server `ProjectRepoRequest`)。 */
@Serializable private class ProjectRepoBody(val repoKey: String)

/** メンバーの追加・role の変更・取り込みの本文(server `ProjectMemberRequest` / `ProjectMemberImportRequest`)。 */
@Serializable private class ProjectMemberBody(val role: String)

/** 今月の予算の設定の本文(server `ProjectBudgetInput`)。上限は円の整数、警告の基準は 0 より大きく 1 以下。 */
@Serializable private class ProjectBudgetBody(val monthlyLimitJpy: Long, val softRatio: Double)

@Serializable private class ProjectClaudeAccountBody(val accountId: String)

@Serializable private class DrainBody(val targetProjectId: String)

/** order の作成の本文(server `CreateOrderRequest`)。冪等キーは持たない(サーバーは知らないフィールドを拒否する)。 */
@Serializable private class CreateOrderBody(val title: String, val policy: String, val maxCycles: Int, val projectId: String, @kotlinx.serialization.SerialName("assignee_id") val assigneeId: String? = null)

/** order の停止要求の本文(server `RequestStopRequest`)。フィールドは厳密に検査されるので、この二つだけ送る。 */
@Serializable private class OrderStopRequest(val version: Long, val reasonCode: String)

/** order の延長の本文(server `ExtendOrderRequest`)。フィールドは厳密に検査されるので、この三つだけ送る。 */
@Serializable private class ExtendOrderBody(val version: Long, val addCycles: Int? = null, val extendDays: Int? = null)

/** 本文が空の JSON オブジェクト `{}`(フィールドなし)。 */
/** 計画の作成の本文 (server `CreatePlanRequest`)。REPLAN は targetProjectId が必須 (baseProjectRevisionId は Revision を持たない Project では省略)。 */
@Serializable
private class CreatePlanBody(
    val type: String,
    val createdBy: String,
    val name: String,
    val description: String = "",
    val targetProjectId: String? = null,
    val baseProjectRevisionId: String? = null,
)

/** 招待の本文 (server `InvitePlannerRequest`)。invitedByActivityId は省略すると作成者。 */
@Serializable private class InvitePlanBody(val activityId: String, val invitedByActivityId: String? = null)

/** 招待の承諾の本文 (server `AcceptInvitationRequest`)。role は計画内での役割。 */
@Serializable private class AcceptPlanBody(val role: String? = null)

/** Revision の提案の本文 (server `AddPlanRevisionRequest`)。 */
@Serializable private class AddPlanRevisionBody(val plannerId: String, val definition: ApiPlanDefinition, val rationale: String = "")

/** 確定の本文 (server `FinalizePlanRequest`)。Active Revision の id。 */
@Serializable private class FinalizePlanBody(val revisionId: String)

/** 判断の記録の本文 (server `JudgePlanRevisionRequest`、docs/design/27)。 */
@Serializable
private class JudgePlanRevisionBody(val plannerId: String, val verdict: String, val comment: String = "")

/** 作業メモの追加の本文 (server `SavePlannerMemoryRequest`、docs/design/26)。 */
@Serializable private class SavePlanMemoryBody(val content: String)

/** 計画策定費用の記録の本文 (server `RecordPlannerCostRequest`、docs/design/25)。 */
@Serializable
private class RecordPlanCostBody(
    val amountMinor: Long,
    val currency: String = "JPY",
    val costType: String = "LLM",
    val note: String = "",
)

/** 状態変更の本文 (server `PlanStatusRequest`)。reason は監査ログに残す任意の理由。 */
@Serializable private class PlanStatusBody(val status: String, val reason: String = "")

/** 議論の送信の本文 (server `SendMessageRequest`)。recipientPlannerId は省略で全 Planner 共有。 */
@Serializable
private class SendPlanMessageBody(
    val senderPlannerId: String,
    val recipientPlannerId: String? = null,
    val content: String,
)

@Serializable private class EmptyJsonBody

/** 依頼の作成の本文(server `SubmitRequestRequest`)。フィールドは厳密に検査されるので、path の projectId は送らない。 */
@Serializable private class SubmitTaskRequestBody(val title: String, val idempotencyKey: String)

/** 依頼の却下の本文(server `RejectRequestRequest`)。理由は省略できる。 */
@Serializable private class RejectTaskRequestBody(val reason: String?)

/** 担当の作成の本文(server `CreateAssigneeRequest`)。 */
@Serializable private class CreateAssigneeBody(val displayName: String, val role: String)

/** ロールの変更の本文(server `ChangeAssigneeRoleRequest`)。 */
@Serializable private class ChangeRoleBody(val role: String, val version: Long)

/** 人の紐付けの本文(server `BindMemberRequest`)。 */
@Serializable private class BindMemberBody(val sub: String)

/** トークンの発行の本文(server `IssueTokenRequest`)。 */
@Serializable private class IssueTokenBody(val ttlDays: Int)

/** `GET /health` の本文(`status` だけ読む)。 */
@Serializable private class HealthBody(val status: String? = null)

/** Server `MemoryListResponse`: the page of notes plus the counts. Only the items are used by the UI. */
@Serializable
private data class ApiMemoryList(val items: List<ApiMemory>)

/** `POST /api/projects/{id}/chat` の本文(server `ChatSendMessageRequest`)。 */
@Serializable
private class ChatSendMessageRequest(val content: String, val title: String)

@Serializable private class OrderAssigneeBody(@kotlinx.serialization.SerialName("assignee_id") val assigneeId: String)

/** Hierarchy Activity の作成の本文 (server `HierarchyCreateActivityRequest`)。binds は送らない。 */
/** Hierarchy Order の作成の本文 (server `HierarchyCreateOrderRequest`)。子 Order の指定は送らない。 */
/** Hierarchy Task の作成の本文 (server `HierarchyCreateTaskRequest`)。子 Task・execPerms は送らない。 */
/** 作成の応答 (server `HierarchyCreateResponse`)。id はサーバ採番の UUID。 */
/** 自己改変の申請の本文(server `CreateModificationRequest`)。 */
/** 改変要求の承認・却下の本文(server `DecideModificationRequest`)。 */
