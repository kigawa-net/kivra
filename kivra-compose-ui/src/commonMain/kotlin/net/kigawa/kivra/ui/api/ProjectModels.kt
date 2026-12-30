package net.kigawa.kivra.ui.api

import kotlinx.serialization.Serializable

/*
 * プロジェクト・リポジトリ・既存データの振り分け(backfill)の応答の型。サーバー(kivra-app の ProjectRoutes.kt)の
 * @Serializable クラスを映す。読むフィールドだけを書く(ApiClient は未知のキーを無視する)。
 */

/**
 * `GET /api/projects/{id}/dashboard`(server `ProjectDashboardResponse`)。scope は "ALL"(運用者: 全 Run)か "OWN"(自分の Run だけ)。
 * recentRuns は Run の一覧と同じ形([ApiRun])。
 */
@Serializable
data class ApiProjectDashboard(
    val project: ApiProject,
    val scope: String,
    val tasks: ApiProjectTaskCounts,
    val recentRuns: List<ApiRun>,
    val spend: ApiProjectSpend,
    val activity: List<ApiProjectActivity>,
    /** 運用者(scope ALL)だけ。他の利用者は null。 */
    val budget: ApiProjectBudget? = null,
)

/**
 * 今月の予算(server `ProjectBudgetResponse`)。金額は十進の円の文字列。上限が無い月は [monthlyLimitJpy]・[softRatio]・
 * [softLimitJpy]・[remainingJpy] が null。[softExceeded] は警告だけ(止めない)。
 */
@Serializable
data class ApiProjectBudget(
    val projectId: String,
    val period: String,
    val monthlyLimitJpy: String? = null,
    val softRatio: String? = null,
    val softLimitJpy: String? = null,
    val committedJpy: String,
    val reservedJpy: String,
    val remainingJpy: String? = null,
    val softExceeded: Boolean,
)

/** `GET /api/projects/{id}/claude-account` の現在値と、proxy に登録された選択肢。 */
@Serializable
data class ApiProjectClaudeAccount(val accountId: String?, val available: List<ApiClaudeAccountOption>)

@Serializable
data class ApiClaudeAccountOption(val id: String, val label: String)

/** The operator's registry of named Claude accounts (`GET /api/claude-accounts`). The WIF ids are not secret. */
@Serializable
data class ApiClaudeAccountList(val accounts: List<ApiClaudeAccount>)

/**
 * One named account. [registered] is false for the environment seed (`KIVRA_CLAUDE_ACCOUNTS`), which the screen shows read-only.
 */
@Serializable
data class ApiClaudeAccount(
    val id: String,
    val label: String,
    val federationRuleId: String? = null,
    val organizationId: String? = null,
    val serviceAccountId: String? = null,
    val workspaceId: String? = null,
    val registered: Boolean = false,
)

/** The body of `PUT /api/claude-accounts/{id}` (the field names match the server). */
@Serializable
data class ClaudeAccountBody(
    val label: String,
    @kotlinx.serialization.SerialName("federation_rule_id") val federationRuleId: String,
    @kotlinx.serialization.SerialName("organization_id") val organizationId: String,
    @kotlinx.serialization.SerialName("service_account_id") val serviceAccountId: String,
    @kotlinx.serialization.SerialName("workspace_id") val workspaceId: String,
)

/** Run の件数(scope の中)。byState は出現した状態だけ。 */
@Serializable
data class ApiProjectTaskCounts(val total: Long, val byState: Map<String, Long>)

/** 費用(十進の円の文字列)。 */
@Serializable
data class ApiProjectSpend(
    val committedJpy: String,
    val reservedJpy: String,
    val lapsedJpy: String,
    val unpricedJpy: String,
    val totalJpy: String,
)

/** 活動の 1 件(固定の code だけ。担当者と自由文は無い)。[reasonCode] は状態遷移の理由か、自動マージの判定の理由。 */
@Serializable
data class ApiProjectActivity(
    val runId: String,
    val occurredAt: String,
    val action: String,
    val result: String,
    val toState: String? = null,
    val reasonCode: String? = null,
)

/** `GET /api/projects/{id}/repos` の 1 件(server `ProjectRepoResponse`)。 */
@Serializable
data class ApiProjectRepo(val repoKey: String)

/**
 * `POST /api/projects/{id}/drain`(server `ProjectDrainResponse`)。件数だけ: 種類ごとの行の数(repos、members、budget、tasks、orders、
 * memory、runs、assignees)。dryRun が true なら何も書いていない。
 */
@Serializable
data class ApiDrainReport(val dryRun: Boolean, val targetProjectId: String, val counts: Map<String, Long>)

/** `POST /api/projects/backfill`(server `BackfillResponse`)。 */
@Serializable
data class ApiBackfillReport(val dryRun: Boolean, val tables: List<ApiBackfillTable>)

/** 表ごとの件数: matched(振り分け先がある)、updated(書いた)、unmatched(対応なし、未設定のまま)。 */
@Serializable
data class ApiBackfillTable(val table: String, val matched: Long, val updated: Long, val unmatched: Long)

/** `GET /api/projects/{id}/members`(server `ProjectMemberResponse`)の一人分。state は ACTIVE か DISABLED。 */
@Serializable
data class ApiProjectMember(val assigneeId: String, /** The worker id (ADR 0033 stage 2 parallel naming). Absent on old payloads. */ val workerId: String? = null, val displayName: String, val role: String, val state: String, val assignable: Boolean = false) {
    /** The worker-basis identity (ADR 0033 stage 2): the worker id when the server sends one, else the assignee id. */
    val workerRef: String get() = workerId ?: assigneeId
}

/** `POST /api/projects/{id}/members/import-all`(server `ImportAllResponse`)。件数だけ。 */
@Serializable
data class ApiMemberImportReport(
    val dryRun: Boolean,
    val role: String,
    val candidates: Long,
    val added: Long,
    val alreadyMember: Long,
    val disabled: Long,
)

/** `POST /api/projects/{id}/chat` の応答の1件(server `ChatMessageResponse`)。 */
@Serializable
data class ApiChatMessage(
    val id: Long,
    val sessionId: String,
    val role: String,
    val content: String,
    val createdAt: String,
)

/** `GET /api/projects/{id}/chat` の応答(server `ChatSessionResponse`)。 */
@Serializable
data class ApiChatSession(
    val sessionId: String,
    val title: String,
    val updatedAt: String,
    val messages: List<ApiChatMessage>,
    val messageCount: Long,
    /** The open proposals (ADR 0023). Absent or empty for an operator who may not confirm, and for an older server. */
    val actions: List<ApiChatAction> = emptyList(),
)

/** One open proposal of the chat (server `ChatActionResponse`): the label is the server's fixed text. [detail] is set for an approval only. */
@Serializable
data class ApiChatAction(
    val actionId: String,
    val code: String,
    val label: String,
    val targetId: String? = null,
    val proposedAt: String = "",
    val detail: ApiChatActionDetail? = null,
    /** RULE (the server's rules) or AI (the chat's AI proposed it; ADR 0023 追補 5). Absent from an older server: RULE. */
    val origin: String = "RULE",
    /** The member of a member proposal (MEMBER_ADD, MEMBER_REMOVE). */
    val member: ApiChatActionMember? = null,
)

/** The member of a member proposal (server `ChatActionMember`). [displayName] is the operators' text; [role] is the add's fixed role code. */
@Serializable
data class ApiChatActionMember(val assigneeId: String, val displayName: String? = null, val role: String? = null)

/**
 * What an approval proposal is about (server `ChatActionDetail`). [taskTitle] is AI-written text: shown as plain text, never interpreted.
 * [reasonText] is the server's fixed text.
 */
@Serializable
data class ApiChatActionDetail(val taskTitle: String, val stateReason: String? = null, val reasonText: String = "")

/** The answer of a confirm or dismiss (server `ChatActionResolvedResponse`): the new state and a fixed result code. */
@Serializable
data class ApiChatActionResult(val actionId: String, val state: String, val resultCode: String)
