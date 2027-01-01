package net.kigawa.kivra.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import net.kigawa.kivra.auth.KeycloakUserDirectory
import net.kigawa.kivra.auth.KeycloakUserSearcher
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.oidcOwnerKey
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.db.SelfDevAssigneeRepository
import net.kigawa.kivra.mcp.McpRateLimiter
import org.slf4j.LoggerFactory

/** `GET /api/operation-context/user-activities` の 1 行。通常モードで選べる User Activity。 */
@Serializable
data class OperationUserActivityJson(
    val id: String,
    val name: String,
    val parentId: String? = null,
    val status: String,
)

/** 特権モード開始の応答。トークンはこの応答でのみ返す (ログ・監査には残さない)。 */
@Serializable
data class PrivilegedGrantJson(val token: String, val expiresAt: String, val expiresInSeconds: Long) {
    override fun toString(): String = "PrivilegedGrantJson(token=<redacted>, expiresAt=$expiresAt)"
}

/**
 * 対応付けの本文。次のどれか 1 つだけ指定する (2 つ以上・どれも無しは 400)。
 * - `principal`: owner key (または旧来の principal 文字列) をそのまま使う
 * - `sub`: Keycloak の sub。設定済みの OIDC issuer から owner key を組み立てる (issuer 未設定は 503)
 * - `memberRef`: 候補一覧 (`GET /api/operation-context/member-candidates`) の memberRef。担当の紐付けから owner key に戻す
 */
@Serializable
data class UserActivityMemberRequest(val principal: String? = null, val sub: String? = null, val memberRef: String? = null)

/** 対応付け 1 件。owner key は返さず、ハッシュ由来の memberRef だけを返す。 */
@Serializable
data class OperationUserActivityMemberJson(val memberRef: String)

/**
 * 対応付け候補 1 件 (担当に紐付く認証ユーザーと、要求している本人)。owner key は返さない。
 * [self] は要求している認証ユーザー自身の候補 (担当に未紐付けでも常に含める)。
 */
@Serializable
data class OperationMemberCandidateJson(
    val memberRef: String,
    val displayName: String,
    val role: String,
    val state: String,
    val self: Boolean,
)

/** Keycloak ユーザー検索の候補 1 件。owner key / email は返さず、選択に必要な最小項目だけを返す。 */
@Serializable
data class KeycloakUserCandidateJson(
    val sub: String,
    val displayName: String,
    val username: String? = null,
)

private val OPERATION_CONTEXT_ID_SHAPE = Regex("[A-Za-z0-9_\\-.]{1,64}")
private val OPERATION_MEMBER_REF_SHAPE = Regex("[0-9a-f]{16}")
private val MAX_PRINCIPAL_CHARS = 256
private const val KEYCLOAK_SEARCH_PER_MINUTE = 30
private val operationContextLog = LoggerFactory.getLogger("net.kigawa.kivra.operation.context")

/** 対応付けの `principal` 入力の解決結果。 */
internal sealed interface MemberPrincipalResolution {
    data class Ok(val ownerKey: String) : MemberPrincipalResolution
    /** 入力が owner key でも sub の形でもない (400)。 */
    data object Invalid : MemberPrincipalResolution
    /** sub 単体の入力だが issuer 未設定で owner key を組み立てられない (503、推測しない)。 */
    data object Unavailable : MemberPrincipalResolution
}

private val MEMBER_SUB_SHAPE = Regex("[A-Za-z0-9._:-]{1,255}")

private fun validMemberText(raw: String?): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_PRINCIPAL_CHARS && it.none { ch -> ch.isISOControl() } }

/** 対応付けの `principal` 入力をそのまま owner key (または旧来の principal 文字列) として使う。空白のみ・長すぎ・制御文字は 400。 */
internal fun resolveMemberPrincipal(raw: String?): MemberPrincipalResolution {
    val value = validMemberText(raw) ?: return MemberPrincipalResolution.Invalid
    return MemberPrincipalResolution.Ok(value)
}

/**
 * 対応付けの `sub` (Keycloak の sub) を、設定済み issuer から owner key に組み立てる (担当者の紐付けと同じ規約)。
 * 形が sub でなければ 400、issuer 未設定なら 503 (fail closed、推測しない)。
 */
internal fun resolveMemberSub(raw: String?, oidcIssuer: String?): MemberPrincipalResolution {
    val value = validMemberText(raw) ?: return MemberPrincipalResolution.Invalid
    val issuer = oidcIssuer?.trim()?.takeIf { it.isNotEmpty() } ?: return MemberPrincipalResolution.Unavailable
    if (!MEMBER_SUB_SHAPE.matches(value)) return MemberPrincipalResolution.Invalid
    val ownerKey = oidcOwnerKey(issuer, value) ?: return MemberPrincipalResolution.Invalid
    return MemberPrincipalResolution.Ok(ownerKey)
}

/**
 * 対応付け管理 (候補一覧・Keycloak 検索・member 操作) の操作コンテキスト。ASSIGNEE_MANAGE に加えて特権モードを要求する。
 * 通常モードは User Activity の配下スコープであり、対応付けの管理操作は User Activity を偽装しない特権だけが行う。
 * 権限モード OFF の開発用は従来どおり LEGACY を許す。
 */
private suspend fun ApplicationCall.requirePrivilegedMemberOperation(
    principal: String,
    guard: PermissionGuard,
    operations: OperationContextService,
): OperationContext? {
    val operation = resolveOperation(principal, guard, operations) ?: return null
    if (!operation.isPrivileged) {
        respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden"))
        return null
    }
    return operation
}

/**
 * 操作コンテキスト (通常の User Activity 選択・特権モード開始/終了・User Activity の対応付け) の API (V87)。
 *
 * - 選択候補は認証ユーザーが対応付けられた ACTIVE な USER Activity だけ。
 * - 特権モード開始はサーバ側で PRIVILEGED_MODE を持つ者 (ENFORCE では ADMIN) のみ。開始のたびに短期トークンを発行し、
 *   終了・失効・ログアウトで無効になる。トークンはハッシュだけを保存する。
 * - User Activity の対応付けは特権モード + ASSIGNEE_MANAGE のみ。応答に owner key は返さない。追加/解除は
 *   `principal` (owner key をそのまま)・`sub` (Keycloak の sub。設定済み OIDC issuer から owner key を組み立てる。issuer 未設定は
 *   503 で fail closed)・`memberRef` (候補一覧の ref を担当の紐付けから戻す。assignee ストア未設定は 503) のどれか 1 つ。
 * - Keycloak 検索は同じ権限で Keycloak Admin API の service account を使う。応答は sub / displayName / username のみ。
 */
internal fun Route.configureOperationContextRoutes(
    operations: OperationContextService,
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
    /** `KIVRA_OIDC_ISSUER`。`sub` のみの入力を owner key に組み立てるために使う。null は未設定。 */
    oidcIssuer: String? = null,
    /**
     * 対応付け候補 (担当に紐付く認証ユーザー) の取得元と `memberRef` からの owner key 解決。roles off では null
     * (候補は空、memberRef での対応付けは 503 で fail closed)。
     */
    assignees: SelfDevAssigneeRepository? = null,
    /** Keycloak Admin API のユーザー検索。未配線なら検索 API は 503 (他の対応付け経路には影響しない)。 */
    keycloakUsers: KeycloakUserSearcher? = null,
    keycloakSearchLimiter: McpRateLimiter = McpRateLimiter(KEYCLOAK_SEARCH_PER_MINUTE),
) {
    fun resolveTarget(principal: String, body: UserActivityMemberRequest?): MemberPrincipalResolution {
        if (body == null) return MemberPrincipalResolution.Invalid
        val given = listOf(body.principal, body.sub, body.memberRef).count { it != null }
        if (given != 1) return MemberPrincipalResolution.Invalid
        body.principal?.let { return resolveMemberPrincipal(it) }
        body.sub?.let { return resolveMemberSub(it, oidcIssuer) }
        val ref = body.memberRef.orEmpty().trim()
        if (!OPERATION_MEMBER_REF_SHAPE.matches(ref)) return MemberPrincipalResolution.Invalid
        // 自分自身の memberRef は assignee ストアに依存せず本人の principal に解決する (自分を対応付ける導線)。
        if (ref == SelfDevAssigneeRepository.memberRef(principal)) return MemberPrincipalResolution.Ok(principal)
        val repo = assignees ?: return MemberPrincipalResolution.Unavailable
        val ownerKey = try {
            repo.findOwnerKeyByMemberRef(ref)
        } catch (_: Exception) {
            return MemberPrincipalResolution.Unavailable
        }
        return if (ownerKey == null) MemberPrincipalResolution.Invalid else MemberPrincipalResolution.Ok(ownerKey)
    }

    get("/api/operation-context/user-activities") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, OperationErrorBody("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "operation_user_activities")) {
            call.respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden"))
            return@get
        }
        call.respond(
            HttpStatusCode.OK,
            operations.selectableUserActivities(principal).map {
                OperationUserActivityJson(it.id.value, it.name, it.parentId?.value, it.status.name)
            },
        )
    }

    // 対応付け候補: 担当に紐付く認証ユーザー (memberRef と担当の表示名・ロール・状態)。owner key は返さない。
    get("/api/operation-context/member-candidates") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, OperationErrorBody("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.ASSIGNEE_MANAGE, "operation_member_candidates")) {
            call.respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden"))
            return@get
        }
        call.requirePrivilegedMemberOperation(principal, guard, operations) ?: return@get
        val rows = try {
            assignees?.memberCandidates().orEmpty()
        } catch (_: Exception) {
            call.respond(HttpStatusCode.ServiceUnavailable, OperationErrorBody("member candidates unavailable"))
            return@get
        }
        // 要求している本人の候補を常に含める (担当に紐付いていない認証ユーザーでも自分を選べるように)。
        val selfRef = SelfDevAssigneeRepository.memberRef(principal)
        val selfRole = try {
            guard.resolve(principal, legacyAdmin = true).effective.role?.name ?: "NONE"
        } catch (_: Exception) {
            "NONE"
        }
        val mapped = rows.map {
            OperationMemberCandidateJson(it.memberRef, it.displayName, it.role, it.state, self = it.memberRef == selfRef)
        }
        val candidates = if (mapped.any { it.self }) {
            mapped
        } else {
            listOf(OperationMemberCandidateJson(selfRef, "自分", selfRole, "ACTIVE", self = true)) + mapped
        }
        call.respond(HttpStatusCode.OK, candidates)
    }

    // Keycloak のユーザーを表示名・ユーザー名で検索する。担当に紐付いていない認証ユーザーも対応付けられる。
    get("/api/operation-context/keycloak-users") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, OperationErrorBody("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.ASSIGNEE_MANAGE, "operation_user_activity_member_search")) {
            call.respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden"))
            return@get
        }
        call.requirePrivilegedMemberOperation(principal, guard, operations) ?: return@get
        // 認証ユーザーの検索結果は個人情報を含むためキャッシュさせない。
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val directory = keycloakUsers
        if (directory == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, OperationErrorBody("keycloak unavailable", "KEYCLOAK_UNAVAILABLE"))
            return@get
        }
        val query = call.request.queryParameters["query"]?.trim()
        if (query == null || query.isEmpty() || query.length > KeycloakUserDirectory.QUERY_MAX_CHARS ||
            query.any { it.isISOControl() }
        ) {
            call.respond(HttpStatusCode.BadRequest, OperationErrorBody("invalid query"))
            return@get
        }
        if (!keycloakSearchLimiter.allow(principal)) {
            call.respond(HttpStatusCode.TooManyRequests, OperationErrorBody("rate limited", "RATE_LIMITED"))
            return@get
        }
        val candidates = try {
            directory.search(query, KeycloakUserDirectory.MAX_RESULTS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 上流の応答本文や設定値は返さない。ログには例外種別だけを残す。
            operationContextLog.warn("keycloak user search failed: {}", e.javaClass.simpleName)
            call.respond(HttpStatusCode.ServiceUnavailable, OperationErrorBody("keycloak unavailable", "KEYCLOAK_UNAVAILABLE"))
            return@get
        }
        call.respond(
            HttpStatusCode.OK,
            candidates.take(KeycloakUserDirectory.MAX_RESULTS).map {
                KeycloakUserCandidateJson(it.sub, it.displayName, it.username)
            },
        )
    }

    get("/api/operation-context/activities/{id}/members") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, OperationErrorBody("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.ASSIGNEE_MANAGE, "operation_user_activity_member_list")) {
            call.respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden"))
            return@get
        }
        call.requirePrivilegedMemberOperation(principal, guard, operations) ?: return@get
        val id = call.pathParam("id").orEmpty()
        if (!OPERATION_CONTEXT_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, OperationErrorBody("invalid id"))
            return@get
        }
        val members = operations.membersOf(ActivityId(id))
        if (members == null) {
            call.respond(HttpStatusCode.NotFound, OperationErrorBody("user activity not found"))
            return@get
        }
        call.respond(
            HttpStatusCode.OK,
            members.map { OperationUserActivityMemberJson(SelfDevAssigneeRepository.memberRef(it)) },
        )
    }

    post("/api/operation-context/activities/{id}/members") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, OperationErrorBody("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ASSIGNEE_MANAGE, "operation_user_activity_member_add")) {
            call.respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden"))
            return@post
        }
        val memberOperation = call.requirePrivilegedMemberOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!OPERATION_CONTEXT_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, OperationErrorBody("invalid id"))
            return@post
        }
        val body = runCatching { call.receive<UserActivityMemberRequest>() }.getOrNull()
        val target = resolveTarget(principal, body)
        when (target) {
            is MemberPrincipalResolution.Invalid, null -> {
                call.respond(HttpStatusCode.BadRequest, OperationErrorBody("invalid principal"))
                return@post
            }
            MemberPrincipalResolution.Unavailable -> {
                call.respond(HttpStatusCode.ServiceUnavailable, OperationErrorBody("binding unavailable"))
                return@post
            }
            is MemberPrincipalResolution.Ok -> {}
        }
        val ownerKey = (target as MemberPrincipalResolution.Ok).ownerKey
        if (!operations.addUserMember(ActivityId(id), ownerKey)) {
            call.respond(HttpStatusCode.NotFound, OperationErrorBody("user activity not found"))
            return@post
        }
        operations.logAudit(
            memberOperation,
            "USER_ACTIVITY_MEMBER_ADD",
            "ACTIVITY/$id",
            "CREATED",
            SelfDevAssigneeRepository.memberRef(ownerKey),
        )
        call.respond(HttpStatusCode.Created, OperationErrorBody("ok"))
    }

    delete("/api/operation-context/activities/{id}/members") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, OperationErrorBody("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ASSIGNEE_MANAGE, "operation_user_activity_member_remove")) {
            call.respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden"))
            return@delete
        }
        val removeOperation = call.requirePrivilegedMemberOperation(principal, guard, operations) ?: return@delete
        val id = call.pathParam("id").orEmpty()
        if (!OPERATION_CONTEXT_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, OperationErrorBody("invalid id"))
            return@delete
        }
        val body = runCatching { call.receive<UserActivityMemberRequest>() }.getOrNull()
        val target = resolveTarget(principal, body)
        when (target) {
            is MemberPrincipalResolution.Invalid, null -> {
                call.respond(HttpStatusCode.BadRequest, OperationErrorBody("invalid principal"))
                return@delete
            }
            MemberPrincipalResolution.Unavailable -> {
                call.respond(HttpStatusCode.ServiceUnavailable, OperationErrorBody("binding unavailable"))
                return@delete
            }
            is MemberPrincipalResolution.Ok -> {}
        }
        val ownerKey = (target as MemberPrincipalResolution.Ok).ownerKey
        val removed = operations.removeUserMember(ActivityId(id), ownerKey)
        operations.logAudit(
            removeOperation,
            "USER_ACTIVITY_MEMBER_REMOVE",
            "ACTIVITY/$id",
            if (removed) "REMOVED" else "NOT_FOUND",
            SelfDevAssigneeRepository.memberRef(ownerKey),
        )
        if (!removed) {
            call.respond(HttpStatusCode.NotFound, OperationErrorBody("member not found"))
            return@delete
        }
        call.respond(HttpStatusCode.NoContent)
    }

    delete("/api/operation-context/activities/{id}/members/{memberRef}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, OperationErrorBody("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ASSIGNEE_MANAGE, "operation_user_activity_member_remove_ref")) {
            call.respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden"))
            return@delete
        }
        val removeOperation = call.requirePrivilegedMemberOperation(principal, guard, operations) ?: return@delete
        val id = call.pathParam("id").orEmpty()
        if (!OPERATION_CONTEXT_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, OperationErrorBody("invalid id"))
            return@delete
        }
        val memberRef = call.pathParam("memberRef").orEmpty()
        if (!OPERATION_MEMBER_REF_SHAPE.matches(memberRef)) {
            call.respond(HttpStatusCode.BadRequest, OperationErrorBody("invalid memberRef"))
            return@delete
        }
        val removed = operations.removeUserMemberByRef(ActivityId(id), memberRef)
        operations.logAudit(
            removeOperation,
            "USER_ACTIVITY_MEMBER_REMOVE",
            "ACTIVITY/$id",
            if (removed) "REMOVED" else "NOT_FOUND",
            "memberRef=$memberRef",
        )
        if (!removed) {
            call.respond(HttpStatusCode.NotFound, OperationErrorBody("member not found"))
            return@delete
        }
        call.respond(HttpStatusCode.NoContent)
    }

    post("/api/operation-context/privileged/start") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, OperationErrorBody("unauthorized"))
            return@post
        }
        // 開始可否は利用時と同じ基準 (現在の実効権限 PRIVILEGED_MODE、AI は不可) で判定する。
        // SHADOW でも legacy 権限で開始だけ通ってトークンが使えない、という食い違いを避ける。
        if (!guard.permitsEffective(guard.resolve(principal, legacyAdmin = true), Permission.PRIVILEGED_MODE)) {
            call.respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden"))
            return@post
        }
        val issued = operations.issuePrivileged(principal)
        operations.logAudit(
            OperationContext(principal, OperationMode.PRIVILEGED),
            "PRIVILEGED_MODE_START",
            null,
            "STARTED",
        )
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(HttpStatusCode.OK, PrivilegedGrantJson(issued.token, issued.expiresAt.toString(), issued.ttlSeconds))
    }

    post("/api/operation-context/privileged/stop") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, OperationErrorBody("unauthorized"))
            return@post
        }
        val token = call.request.headers[OPERATION_PRIVILEGED_TOKEN_HEADER]
        val revoked = operations.stopPrivileged(principal, token)
        operations.logAudit(
            OperationContext(principal, OperationMode.PRIVILEGED),
            "PRIVILEGED_MODE_STOP",
            null,
            if (revoked > 0) "STOPPED" else "NO_ACTIVE_GRANT",
            "revoked=$revoked",
        )
        call.respond(HttpStatusCode.NoContent)
    }
}
