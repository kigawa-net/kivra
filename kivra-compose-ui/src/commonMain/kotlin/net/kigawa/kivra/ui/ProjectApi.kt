package net.kigawa.kivra.ui

/**
 * 一覧と作成の API の path(ADR 0022 PR-E)。選択中のプロジェクトがあるときは別名ルート `/api/projects/{id}/...` を使い、
 * 全体(null)のときは旧ルートのまま。別名ルートの応答は旧ルートに projectId を付けたものと同じ(実体は同じ関数)。
 *
 * 未分類([UNASSIGNED_PROJECT_ID])は別名ルートが ULID 専用なので、一覧だけ旧ルートに `?projectId=unassigned` を付ける
 * (サーバーは project_id IS NULL の行だけを返す)。未分類への作成は無い([goalSubmit] と [orderCreate] は未分類で呼べない)。
 *
 * Run の投入(`POST`)は、プロジェクトが選ばれていれば別名 `POST /api/projects/{id}/runs`(ADR 0022 PR-I)。未分類は別名が ULID 専用なので旧ルート。
 *
 * 旧ルートのまま残すもの(移行先がない、または全体の意味を持つ): `/api/runs`・`/api/selfdev/runs`(全体)、記憶の削除(`/api/selfdev/memory/...`)、
 * 担当・トークンの操作。
 */
object ProjectApi {
    /** 開発目標の一覧。 */
    fun goals(projectId: String?): String = under(projectId, "/api/selfdev/goals", "tasks")

    /** 開発目標の投入(`POST`)。projectId は必須なので、path は常に別名。 */
    fun goalSubmit(projectId: String): String {
        require(!isUnassigned(projectId)) { "goals are not created under the unassigned pseudo project" }
        return under(projectId, "/api/selfdev/goals", "tasks")
    }

    /** order の一覧。 */
    fun orders(projectId: String?): String = under(projectId, "/api/selfdev/orders", "orders")

    /** order の作成(`POST`)。path の project が作成先になり、本文の projectId と一致させる。 */
    fun orderCreate(projectId: String): String {
        require(!isUnassigned(projectId)) { "orders are not created under the unassigned pseudo project" }
        return under(projectId, "/api/selfdev/orders", "orders")
    }

    /** 承認待ちの停止要求(`state=PENDING`)。 */
    fun approvals(projectId: String?): String =
        under(projectId, "/api/selfdev/stop-requests?state=PENDING", "approvals?state=PENDING")

    /**
     * Task への依頼(ADR 0025)。依頼はプロジェクトに属するので、別名ルートだけを使う(旧ルートは無い)。
     * 未分類(疑似プロジェクト)には依頼が無いので、呼び出し側はそこで呼ばない。
     */
    fun taskRequests(projectId: String): String {
        require(!isUnassigned(projectId)) { "requests are not under the unassigned pseudo project" }
        return "/api/projects/${percentEncode(projectId)}/requests"
    }

    /** 依頼の 1 件(`GET`)と、承認・却下・取消(`POST .../{id}/<action>`)。 */
    fun taskRequest(projectId: String, requestId: String, action: String? = null): String {
        val base = "${taskRequests(projectId)}/${percentEncode(requestId)}"
        return if (action == null) base else "$base/${percentEncode(action)}"
    }

    /**
     * Run の投入(`POST`)。ULID の project は別名 `/api/projects/{id}/runs`(本文の projectId は path と同じ)。未分類は別名が使えないので、
     * 旧ルート(サーバーは projectId を 400 で返す。未分類への作成は呼び出し側で止める)。
     */
    fun runSubmit(projectId: String): String =
        if (isUnassigned(projectId)) "/api/selfdev/tasks" else "/api/projects/${percentEncode(projectId)}/runs"

    /** 担当の一覧。 */
    fun assignees(projectId: String?): String = under(projectId, "/api/selfdev/assignees", "assignees")

    /** 記憶の一覧。別名は project を path で渡すので、一覧の query に projectId は入れない。 */
    fun memory(projectId: String?): String = under(projectId, "/api/selfdev/memory", "memory")

    /**
     * [path] に query を足す(既に `?` があれば `&`)。未分類の一覧は旧ルートの path に `projectId` を持つので、呼び側はこれで query を続ける。
     */
    fun withQuery(path: String, query: String): String = if ('?' in path) "$path&$query" else "$path?$query"

    private fun under(projectId: String?, legacy: String, suffix: String): String = when {
        projectId == null -> legacy
        isUnassigned(projectId) -> withQuery(legacy, "projectId=$UNASSIGNED_PROJECT_ID")
        else -> "/api/projects/${percentEncode(projectId)}/$suffix"
    }
}
