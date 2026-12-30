package net.kigawa.kivra.routes

import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.Serializable
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.PermissionMode
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityStore
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.OrderStore
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskRun
import net.kigawa.kivra.core.hierarchy.TaskStore
import net.kigawa.kivra.core.plan.ProjectStore
import net.kigawa.kivra.db.ProjectFilter
import net.kigawa.kivra.db.SelfDevAssigneeRepository
import net.kigawa.kivra.hierarchy.OperationAuditEvent
import net.kigawa.kivra.hierarchy.OperationAuditStore
import net.kigawa.kivra.hierarchy.OperationModeGrant
import net.kigawa.kivra.hierarchy.OperationModeGrantStore
import net.kigawa.kivra.hierarchy.UserActivityMemberStore
import org.slf4j.LoggerFactory

/** 操作コンテキストの HTTP ヘッダ。UI は通常モードで selected User Activity を常に送る。 */
internal const val OPERATION_MODE_HEADER = "X-Kivra-Operation-Mode"
internal const val OPERATION_ACTING_HEADER = "X-Acting-Activity"
internal const val OPERATION_PRIVILEGED_TOKEN_HEADER = "X-Kivra-Privileged-Token"

/**
 * 操作モード。NORMAL は選択した User Activity としてのみ動く。PRIVILEGED は認証済みユーザーが
 * 特権トークンを提示したときだけ全対象・全管理操作を許す。LEGACY は権限 OFF の開発用互換で、
 * 明示ヘッダの無い従来リクエストだけに使う (本番 ENFORCE では現れない)。
 */
enum class OperationMode(val wire: String) {
    NORMAL("normal"),
    PRIVILEGED("privileged"),
    LEGACY("legacy"),
}

data class OperationContext(
    val principal: String,
    val mode: OperationMode,
    /** NORMAL のときだけ非 null。PRIVILEGED / LEGACY は User Activity を偽装しない。 */
    val actingActivity: Activity? = null,
) {
    val isNormal: Boolean get() = mode == OperationMode.NORMAL
    val isPrivileged: Boolean get() = mode == OperationMode.PRIVILEGED || mode == OperationMode.LEGACY
    val auditMode: String get() = if (mode == OperationMode.LEGACY) "LEGACY" else mode.wire.uppercase()
}

sealed interface OperationResolution {
    data class Ok(val context: OperationContext) : OperationResolution
    data class Denied(val status: HttpStatusCode, val code: String) : OperationResolution
}

@Serializable
internal data class OperationErrorBody(val error: String, val code: String? = null)

/** リクエストの操作コンテキストを解決・検査し、スコープ判定と監査記録を持つ。 */
class OperationContextService(
    private val activities: ActivityStore,
    private val orders: OrderStore,
    private val tasks: TaskStore,
    private val userMembers: UserActivityMemberStore,
    private val grants: OperationModeGrantStore,
    private val audit: OperationAuditStore,
    private val clock: Clock = Clock.systemUTC(),
    private val privilegedTtl: Duration = Duration.ofMinutes(30),
    private val random: () -> ByteArray = { ByteArray(32).also { SecureRandom().nextBytes(it) } },
    /** Plan が作った Project の親 Activity (`projects.parent_activity_id`) も範囲に含めるために読む。未配線は Activity.projectId だけ。 */
    private val planProjects: ProjectStore? = null,
) {
    /**
     * 認証済みの [principal] とリクエストヘッダから操作コンテキストを解決する。
     * 不明・未認可・期限切れ・メンバー不一致はすべて fail-closed で Denied を返す。
     */
    fun resolve(principal: String, guard: PermissionGuard, headers: Headers): OperationResolution {
        val rawMode = headers[OPERATION_MODE_HEADER]?.trim()?.lowercase()
        val rawActing = headers[OPERATION_ACTING_HEADER]?.trim()?.takeIf { it.isNotEmpty() }
        val mode = when {
            rawMode.isNullOrEmpty() -> if (guard.mode == PermissionMode.OFF && rawActing == null) {
                OperationMode.LEGACY
            } else {
                OperationMode.NORMAL
            }
            rawMode == OperationMode.NORMAL.wire -> OperationMode.NORMAL
            rawMode == OperationMode.PRIVILEGED.wire -> OperationMode.PRIVILEGED
            else -> return OperationResolution.Denied(HttpStatusCode.BadRequest, "invalid_operation_mode")
        }
        return when (mode) {
            OperationMode.LEGACY -> OperationResolution.Ok(OperationContext(principal, mode))
            OperationMode.NORMAL -> resolveNormal(principal, rawActing)
            OperationMode.PRIVILEGED -> resolvePrivileged(principal, guard, headers[OPERATION_PRIVILEGED_TOKEN_HEADER])
        }
    }

    private fun resolveNormal(principal: String, rawActing: String?): OperationResolution {
        if (rawActing == null) return OperationResolution.Denied(HttpStatusCode.Forbidden, "acting_required")
        if (!ACTIVITY_ID_SHAPE.matches(rawActing)) {
            return OperationResolution.Denied(HttpStatusCode.Forbidden, "acting_forbidden")
        }
        val activity = activities.get(ActivityId(rawActing))
            ?: return OperationResolution.Denied(HttpStatusCode.Forbidden, "acting_forbidden")
        if (activity.type != ActivityType.USER || activity.status != ActivityStatus.ACTIVE) {
            return OperationResolution.Denied(HttpStatusCode.Forbidden, "acting_forbidden")
        }
        if (!userMembers.isMember(activity.id, principal)) {
            return OperationResolution.Denied(HttpStatusCode.Forbidden, "acting_forbidden")
        }
        return OperationResolution.Ok(OperationContext(principal, OperationMode.NORMAL, activity))
    }

    private fun resolvePrivileged(principal: String, guard: PermissionGuard, rawToken: String?): OperationResolution {
        val token = rawToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: return OperationResolution.Denied(HttpStatusCode.Forbidden, "privileged_token_required")
        val hash = sha256Hex(token)
        val grant = grants.find(hash)
            ?: return OperationResolution.Denied(HttpStatusCode.Forbidden, "privileged_token_invalid")
        val now = clock.instant()
        if (grant.principal != principal || grant.revokedAt != null || !grant.expiresAt.isAfter(now)) {
            return OperationResolution.Denied(HttpStatusCode.Forbidden, "privileged_token_invalid")
        }
        // ロール剥奪・無効化は即時に反映する (トークンが残っていてもサーバ側の現在の権限で判定する)。
        val access = guard.resolve(principal, legacyAdmin = true)
        if (!guard.permitsEffective(access, Permission.PRIVILEGED_MODE)) {
            return OperationResolution.Denied(HttpStatusCode.Forbidden, "privileged_forbidden")
        }
        return OperationResolution.Ok(OperationContext(principal, OperationMode.PRIVILEGED))
    }

    fun canStartPrivileged(principal: String, guard: PermissionGuard): Boolean =
        guard.permitsEffective(guard.resolve(principal, legacyAdmin = true), Permission.PRIVILEGED_MODE)

    /** 特権モードの開始。呼び出し側で [canStartPrivileged] を確認してから呼ぶ。 */
    fun issuePrivileged(principal: String): IssuedPrivilegedGrant {
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(random())
        val now = clock.instant()
        val expiresAt = now.plus(privilegedTtl)
        grants.create(OperationModeGrant(sha256Hex(token), principal, now, expiresAt))
        return IssuedPrivilegedGrant(token, expiresAt, privilegedTtl.seconds)
    }

    /** 特権モードの終了。token が指定されればその付与だけ、無ければ本人の有効な付与を全て失効させる。 */
    fun stopPrivileged(principal: String, token: String?): Int {
        val now = clock.instant()
        if (!token.isNullOrBlank()) {
            val hash = sha256Hex(token.trim())
            val grant = grants.find(hash) ?: return 0
            if (grant.principal != principal) return 0
            return if (grants.revoke(hash, now)) 1 else 0
        }
        return grants.revokeAll(principal, now)
    }

    fun revokeAllPrivileged(principal: String): Int = grants.revokeAll(principal, clock.instant())

    /** 通常モードで選択できる User Activity (ACTIVE な USER かつ認証ユーザーに対応するもの)。 */
    fun selectableUserActivities(principal: String): List<Activity> =
        userMembers.activityIdsFor(principal)
            .mapNotNull { activities.get(it) }
            .filter { it.type == ActivityType.USER && it.status == ActivityStatus.ACTIVE }
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.name }, { it.id.value }))

    fun addUserMember(activityId: ActivityId, principal: String): Boolean {
        val activity = activities.get(activityId) ?: return false
        if (activity.type != ActivityType.USER) return false
        userMembers.add(activityId, principal, clock.instant())
        return true
    }

    fun removeUserMember(activityId: ActivityId, principal: String): Boolean =
        userMembers.remove(activityId, principal)

    /** 対応付け済み owner key の一覧 (応答では memberRef に変換する。owner key 自体は返さない)。USER Activity でなければ null。 */
    fun membersOf(activityId: ActivityId): List<String>? {
        val activity = activities.get(activityId) ?: return null
        if (activity.type != ActivityType.USER) return null
        return userMembers.membersFor(activityId)
    }

    /** memberRef (owner key の SHA-256 先頭 16 hex) で対応付けを解除する。 */
    fun removeUserMemberByRef(activityId: ActivityId, memberRef: String): Boolean {
        val activity = activities.get(activityId) ?: return false
        if (activity.type != ActivityType.USER) return false
        val ownerKey = userMembers.membersFor(activityId)
            .firstOrNull { SelfDevAssigneeRepository.memberRef(it) == memberRef } ?: return false
        return userMembers.remove(activityId, ownerKey)
    }

    fun scope(context: OperationContext): OperationScope = OperationScope(context, this)

    /**
     * 通常モードで見える Project。選択中 User Activity の部分木に属する Activity の `projectId` と、
     * その部分木の Activity または Root Activity を親に持つ Project (`parentActivityId`) の和。
     * Root 直下は既存 Project の移行先および共有 Project の置き場。特権 / LEGACY は null (全対象)。
     * 通常モードで 1 つも無ければ空集合。
     */
    internal fun visibleProjectIds(context: OperationContext): Set<String>? {
        if (context.isPrivileged) return null
        val ids = visibleActivityIds(context) ?: return null
        val result = mutableSetOf<String>()
        activities.all().forEach { activity ->
            if (activity.id in ids) activity.projectId?.let { result.add(it) }
        }
        // Root 直下の Project は移行済みの既存 Project と Root に紐づく共有 Project。Root は選択中の User Activity の
        // 祖先であり部分木には入らないため、parentActivityId == Root を別に共有範囲として扱う。
        val rootId = activities.findRoot()?.id
        planProjects?.all()?.forEach { project ->
            val parentActivity = project.parentActivityId
            if (parentActivity != null && (parentActivity in ids || parentActivity == rootId)) result.add(project.id.value)
        }
        return result
    }

    internal fun visibleActivityIds(context: OperationContext): Set<ActivityId>? {
        if (context.isPrivileged) return null
        val root = context.actingActivity ?: return emptySet()
        val all = activities.all()
        val children = all.groupBy { it.parentId }
        val result = mutableSetOf<ActivityId>()
        val queue = ArrayDeque<ActivityId>()
        queue.add(root.id)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (!result.add(id)) continue
            children[id]?.forEach { queue.add(it.id) }
        }
        return result
    }

    internal fun logAudit(context: OperationContext, action: String, target: String?, result: String, detail: String? = null) {
        try {
            audit.append(
                OperationAuditEvent(
                    occurredAt = clock.instant(),
                    actorRef = SelfDevAssigneeRepository.actorRef(context.principal),
                    mode = context.auditMode,
                    actingActivityId = context.actingActivity?.id?.value,
                    action = action.take(128),
                    target = target?.take(255),
                    result = result.take(32),
                    detail = detail?.take(255),
                ),
            )
        } catch (e: Exception) {
            // 監査ストアの障害で応答処理を壊さない。ログには固定文言と例外種別だけを出す。
            auditLog.warn("operation audit write failed: {}", e.javaClass.simpleName)
        }
    }

    /**
     * スコープ判定。PRIVILEGED / LEGACY は全対象を許すが、参照整合性・循環禁止・Revision などの
     * ドメイン不変条件は各 Manager が引き続き検証する。
     */
    class OperationScope internal constructor(
        val context: OperationContext,
        private val service: OperationContextService,
    ) {
        val fullAccess: Boolean get() = context.isPrivileged
        val actingActivityId: ActivityId? get() = context.actingActivity?.id

        private val activityIds: Set<ActivityId>? by lazy { service.visibleActivityIds(context) }
        private val projectIds: Set<String>? by lazy { service.visibleProjectIds(context) }

        fun allowsProject(projectId: String?): Boolean {
            val ids = projectIds ?: return true
            return projectId != null && projectId in ids
        }

        /** 通常モードの Project 絞り込み。特権 / LEGACY は [ProjectFilter.All]。 */
        fun projectFilter(): ProjectFilter = projectIds?.let { ProjectFilter.Within(it) } ?: ProjectFilter.All

        /** 通常モードで操作・変更できる Activity の範囲 (選択中 User Activity の部分木)。 */
        fun allowsActivity(id: ActivityId): Boolean {
            val ids = activityIds ?: return true
            return id in ids
        }

        /**
         * Activity の閲覧。通常モードでもすべての Activity を閲覧できる (docs/design/23)。
         * 変更・操作は [allowsActivity] の部分木に限る。存在確認はルート側で行う。
         */
        @Suppress("UNUSED_PARAMETER")
        fun allowsActivityView(id: ActivityId): Boolean = true

        fun allowsOrder(id: OrderId): Boolean {
            val ids = activityIds ?: return true
            val order = service.orders.get(id) ?: return false
            return order.activityId in ids
        }

        fun allowsOrder(order: net.kigawa.kivra.core.hierarchy.Order): Boolean {
            val ids = activityIds ?: return true
            return order.activityId in ids
        }

        fun allowsTask(id: TaskId): Boolean {
            val ids = activityIds ?: return true
            val task = service.tasks.get(id) ?: return false
            val order = service.orders.get(task.orderId) ?: return false
            return order.activityId in ids
        }

        fun allowsTask(task: net.kigawa.kivra.core.hierarchy.Task): Boolean {
            val ids = activityIds ?: return true
            val order = service.orders.get(task.orderId) ?: return false
            return order.activityId in ids
        }

        fun allowsRun(run: TaskRun?): Boolean {
            if (activityIds == null) return true
            if (run == null) return false
            return allowsTask(run.taskId)
        }

        fun allowsEntity(ref: EntityRef): Boolean = when (ref) {
            is EntityRef.Activity -> allowsActivity(ref.id)
            is EntityRef.Order -> allowsOrder(ref.id)
            is EntityRef.Task -> allowsTask(ref.id)
        }

        /** 通常モードで、選択中 User Activity 自身かその配下に属する対象だけを操作・閲覧できる。 */
        fun allowsMessageRead(sender: EntityRef, recipient: EntityRef): Boolean =
            fullAccess || allowsEntity(sender) || allowsEntity(recipient)

        fun actsAs(activityId: ActivityId): Boolean = actingActivityId == activityId

        fun allowsActivityRaw(raw: String?): Boolean {
            if (activityIds == null) return true
            val id = raw?.takeIf { ACTIVITY_ID_SHAPE.matches(it) }?.let(::ActivityId) ?: return false
            return allowsActivity(id)
        }

        /** Activity 閲覧の raw ID 検査。形式が正しければ全 Activity を閲覧できる (存在はルートが 404 にする)。 */
        fun allowsActivityViewRaw(raw: String?): Boolean {
            if (activityIds == null) return true
            return raw != null && ACTIVITY_ID_SHAPE.matches(raw)
        }

        fun allowsOrderRaw(raw: String?): Boolean {
            if (activityIds == null) return true
            val id = raw?.takeIf { ACTIVITY_ID_SHAPE.matches(it) }?.let(::OrderId) ?: return false
            return allowsOrder(id)
        }

        fun allowsTaskRaw(raw: String?): Boolean {
            if (activityIds == null) return true
            val id = raw?.takeIf { ACTIVITY_ID_SHAPE.matches(it) }?.let(::TaskId) ?: return false
            return allowsTask(id)
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(OperationContextService::class.java)
        private val ACTIVITY_ID_SHAPE = Regex("[A-Za-z0-9_\\-.]{1,64}")
    }
}

private val auditLog = LoggerFactory.getLogger("net.kigawa.kivra.operation.audit")

data class IssuedPrivilegedGrant(val token: String, val expiresAt: Instant, val ttlSeconds: Long) {
    override fun toString(): String = "IssuedPrivilegedGrant(token=<redacted>, expiresAt=$expiresAt)"
}

internal fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private val OperationContextKey = AttributeKey<OperationContext>("KivraOperationContext")
private val OperationAuditServiceKey = AttributeKey<OperationContextService>("KivraOperationAuditService")
private val AuditLoggedKey = AttributeKey<Unit>("KivraOperationAuditLogged")
private val AuditTargetKey = AttributeKey<String>("KivraOperationAuditTarget")
private val MUTATING_METHODS = setOf(HttpMethod.Post, HttpMethod.Patch, HttpMethod.Put, HttpMethod.Delete)

/**
 * 変更メソッドの応答完了後に 1 行だけ監査を追記する Application プラグイン。
 * `Application.kt` が全ルートに適用する。ルート単体テストも必要なら install する。
 */
internal val OperationAuditPlugin = createApplicationPlugin("KivraOperationAudit") {
    onCallRespond { call, _ ->
        if (call.request.httpMethod in MUTATING_METHODS && call.attributes.getOrNull(AuditLoggedKey) == null) {
            val context = call.attributes.getOrNull(OperationContextKey)
            val operations = call.attributes.getOrNull(OperationAuditServiceKey)
            if (context != null && operations != null) {
                call.attributes.put(AuditLoggedKey, Unit)
                val target = call.attributes.getOrNull(AuditTargetKey) ?: call.request.path()
                val result = call.response.status()?.value?.toString() ?: "UNKNOWN"
                operations.logAudit(
                    context,
                    "${call.request.httpMethod.value} ${call.request.path()}",
                    target,
                    result,
                )
            }
        }
    }
}

/**
 * ハンドラの先頭で操作コンテキストを解決する。operations が未配線 (既存のルート単体テスト) のときは
 * 従来どおりの全対象アクセスを返す。本番は Application が必ず配線する。
 */
internal suspend fun ApplicationCall.resolveOperation(
    principal: String,
    guard: PermissionGuard,
    operations: OperationContextService?,
): OperationContext? {
    val context = if (operations == null) {
        OperationContext(principal, OperationMode.LEGACY)
    } else {
        when (val resolved = operations.resolve(principal, guard, request.headers)) {
            is OperationResolution.Denied -> {
                respond(resolved.status, OperationErrorBody(resolved.code, resolved.code.uppercase()))
                return null
            }
            is OperationResolution.Ok -> resolved.context
        }
    }
    attributes.put(OperationContextKey, context)
    if (operations != null) attributes.put(OperationAuditServiceKey, operations)
    return context
}

internal fun ApplicationCall.operationContextOrLegacy(): OperationContext =
    attributes.getOrNull(OperationContextKey) ?: OperationContext("unknown", OperationMode.LEGACY)

internal fun ApplicationCall.setAuditTarget(target: String) {
    attributes.put(AuditTargetKey, target)
}

internal suspend fun ApplicationCall.denyScope() {
    respond(HttpStatusCode.Forbidden, OperationErrorBody("forbidden_scope", "FORBIDDEN_SCOPE"))
}

/** 通常モードの対象範囲を検査する。外れていれば 403 を返して false。operations 未配線の旧テストは常に true。 */
internal suspend fun ApplicationCall.scopeAllows(
    operations: OperationContextService?,
    operation: OperationContext,
    predicate: (OperationContextService.OperationScope) -> Boolean,
): Boolean {
    if (operations == null) return true
    if (!predicate(operations.scope(operation))) {
        denyScope()
        return false
    }
    return true
}

internal fun ApplicationCall.operationScopeOrNull(
    operations: OperationContextService?,
    operation: OperationContext,
): OperationContextService.OperationScope? = if (operations == null) null else operations.scope(operation)

internal fun OperationContextService?.scopeOf(context: OperationContext): OperationContextService.OperationScope? =
    this?.scope(context)

/**
 * 通常モードでは Project に紐づかない全対象の管理操作を拒否する (fail-closed)。特権 / LEGACY は許可。
 * operations 未配線の旧テストは従来どおり許可する。
 */
internal suspend fun ApplicationCall.requireFullOperationScope(operations: OperationContextService?): Boolean {
    if (operations == null) return true
    if (operationContextOrLegacy().isNormal) {
        denyScope()
        return false
    }
    return true
}

/** 通常モードで [projectId] が選択中 User Activity の部分木に属する Project かを検査する。null も範囲外。 */
internal suspend fun ApplicationCall.requireProjectScope(
    operations: OperationContextService?,
    projectId: String?,
): Boolean {
    if (operations == null) return true
    if (!operations.scope(operationContextOrLegacy()).allowsProject(projectId)) {
        denyScope()
        return false
    }
    return true
}

internal fun OperationContextService?.projectFilterFor(context: OperationContext): ProjectFilter =
    this?.scope(context)?.projectFilter() ?: ProjectFilter.All

/** 認証済み操作主体が特権トークンを送らずに特権ルートを呼んだ場合などの固定エラー。 */
@Serializable
internal data class OperationModeStatus(val allowed: Boolean, val mode: String = OperationMode.NORMAL.wire)

internal fun OperationContextService.auditModeEvent(context: OperationContext, action: String, result: String, detail: String? = null) {
    logAudit(context, action, null, result, detail)
}

internal fun OperationContextService.hasSelectableUserActivity(principal: String): Boolean =
    selectableUserActivities(principal).isNotEmpty()
