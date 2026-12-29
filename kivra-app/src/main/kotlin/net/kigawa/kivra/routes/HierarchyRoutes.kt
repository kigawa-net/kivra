package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.BindAssignment
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.DependencyService
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.ExecPerm
import net.kigawa.kivra.core.hierarchy.GrantDecision
import net.kigawa.kivra.core.hierarchy.GrantService
import net.kigawa.kivra.core.hierarchy.OperationController
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.OperationKind
import net.kigawa.kivra.core.hierarchy.Order
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.OrderStatus
import net.kigawa.kivra.core.hierarchy.PermissionBinding
import net.kigawa.kivra.core.hierarchy.PermissionManager
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.ResourceRef
import net.kigawa.kivra.core.hierarchy.RevocationService
import net.kigawa.kivra.core.hierarchy.parseEntityRef
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.hierarchy.Task
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.core.hierarchy.TaskStatus
import net.kigawa.kivra.hierarchy.HierarchyRunStopService
import net.kigawa.kivra.hierarchy.canDeleteActivityChild
import net.kigawa.kivra.hierarchy.canDeleteOrderChild
import net.kigawa.kivra.hierarchy.canDeleteTaskChild

/**
 * Hierarchy REST API (basic design spec §9): Activity / Order / Task reads, creations,
 * parent-to-child updates and deletions.
 *
 * Registered only when `KIVRA_AUTH_MODE` is set (the same condition as the Task API): every call needs an
 * authenticated principal (401 otherwise). Reads need [Permission.READ], creations, updates and deletions
 * need [Permission.ORDER_MANAGE]
 * (an operator-only management operation, as on `/mcp`). IDs of created entities are server-generated UUIDs.
 * Message sending and modification approval live in [configureHierarchyCommsRoutes];
 * run recording lives in [configureHierarchyRunRoutes].
 */
@Serializable
data class HierarchyPermJson(val resource: String, val actions: List<String>, val constraints: List<String> = emptyList())

@Serializable
data class HierarchyActivityJson(
    val id: String,
    val parentId: String? = null,
    val type: String,
    val name: String,
    val description: String,
    val operationKind: String,
    val operationConfig: Map<String, String>,
    val revision: Long,
    val status: String,
    val domainBinds: List<HierarchyPermJson> = emptyList(),
    val scopedBinds: List<HierarchyPermJson> = emptyList(),
    /** 所属プロジェクト (ULID)。null は無所属。V70。 */
    val projectId: String? = null,
    /** P3: 活動予算への参照 (V73)。 */
    val budgetIds: List<String> = emptyList(),
)

@Serializable
data class HierarchyOrderJson(
    val id: String,
    val activityId: String,
    val parentId: String? = null,
    val title: String,
    val description: String,
    val revision: Long,
    val status: String,
    val domainBinds: List<HierarchyPermJson> = emptyList(),
    val scopedBinds: List<HierarchyPermJson> = emptyList(),
)

@Serializable
data class HierarchyTaskJson(
    val id: String,
    val orderId: String,
    val parentId: String? = null,
    val title: String,
    val description: String,
    val revision: Long,
    val status: String,
    val execPerms: List<HierarchyPermJson> = emptyList(),
)

@Serializable
data class HierarchyCreateActivityRequest(
    val name: String,
    val description: String? = null,
    val type: String,
    val parentId: String? = null,
    val operationKind: String? = null,
    val operationConfig: Map<String, String>? = null,
    val domainBinds: List<HierarchyPermJson>? = null,
    val scopedBinds: List<HierarchyPermJson>? = null,
    /** 所属プロジェクト (ULID)。省略時は親から継承し、親が無ければ無所属。V70。 */
    val projectId: String? = null,
)

@Serializable
data class HierarchyCreateOrderRequest(
    val title: String,
    val description: String? = null,
    val activityId: String,
    val parentOrderId: String? = null,
    val domainBinds: List<HierarchyPermJson>? = null,
    val scopedBinds: List<HierarchyPermJson>? = null,
)

@Serializable
data class HierarchyCreateTaskRequest(
    val title: String,
    val description: String? = null,
    val orderId: String,
    val parentTaskId: String? = null,
    val execPerms: List<HierarchyPermJson>? = null,
)

@Serializable
data class HierarchyCreateResponse(val id: String)

@Serializable
data class HierarchyExecuteResponse(val id: String, val kind: String)

@Serializable
data class HierarchyUpdateOperationRequest(
    val operationKind: String? = null,
    val operationConfig: Map<String, String>? = null,
    val expectedRevision: Long? = null,
)

@Serializable
data class HierarchyUpdateActivityRequest(
    val name: String? = null,
    val description: String? = null,
    val status: String? = null,
    val expectedRevision: Long? = null,
)

@Serializable
data class HierarchyUpdateOrderRequest(
    val title: String? = null,
    val description: String? = null,
    val status: String? = null,
    val expectedRevision: Long? = null,
)

@Serializable
data class HierarchyUpdateTaskRequest(
    val title: String? = null,
    val description: String? = null,
    val status: String? = null,
    val expectedRevision: Long? = null,
)

@Serializable
data class HierarchyDependencyRequest(val dependsOnId: String)

@Serializable
data class HierarchyDependencyList(val dependsOn: List<String>, val dependents: List<String>)

@Serializable
data class HierarchyGrantRequest(
    val granter: EntityRefJson,
    val target: EntityRefJson,
    val assignment: String? = null,
    val execPerms: List<HierarchyPermJson>? = null,
    val expectedRevision: Long? = null,
)

@Serializable
data class HierarchyRevokeRequest(val granter: EntityRefJson, val target: EntityRefJson)

@Serializable
data class HierarchyRevokeResponse(val revoked: Int, val stripped: List<EntityRefJson>, val stoppedRuns: List<String> = emptyList())

@Serializable
data class HierarchyBindingJson(
    val granter: EntityRefJson,
    val target: EntityRefJson? = null,
    val assignment: String,
    val execPerms: List<HierarchyPermJson>,
)

@Serializable
private data class HierarchyApiError(val error: String)

internal fun Route.configureHierarchyRoutes(
    activities: ActivityManager,
    orders: OrderManager,
    tasks: TaskManager,
    dependencies: DependencyService,
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
    /**
     * プロジェクトの存在確認。Application が ProjectRepository で配線する。
     * 存在しないプロジェクトへの作成は 404 にする (fail-closed)。テストは直接注入する。
     */
    projectExists: (String) -> Boolean = { true },
    permissions: PermissionManager,
    revocations: RevocationService,
    grants: GrantService,
    /** Task 削除ガード用。Application が hierarchyRunManager と同じ物を渡す。 */
    taskRuns: TaskRunManager,
    /** Activity 駆動の共有ハンドラ表。未配線 (既定) では手動実行口は未配線 kind を拒否する。 */
    controller: OperationController = OperationController(),
    /**
     * 停止要求の送信・再試行・通知 (exkes 連携の呼び出し側)。失効で CANCELLING にした Run へ
     * 指示を送るのに使う。未配線 (既定) では状態遷移のみ (連携は別途)。
     */
    stops: HierarchyRunStopService? = null,
    /** 操作コンテキスト (V87)。Application が配線する。未配線 (既定) は従来の全対象アクセス。 */
    operations: OperationContextService? = null,
) {
    get("/api/hierarchy/activities") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_activity_list")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val parentId = call.request.queryParameters["parentId"]?.let {
            if (!HIERARCHY_ID_SHAPE.matches(it)) {
                call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid parentId"))
                return@get
            }
            ActivityId(it)
        }
        val projectId = call.request.queryParameters["projectId"]?.let {
            if (!HIERARCHY_PROJECT_ID_SHAPE.matches(it) && it != HIERARCHY_UNASSIGNED_PROJECT) {
                call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid projectId"))
                return@get
            }
            it
        }
        val rows = when {
            parentId != null && projectId != null ->
                activities.childrenOf(parentId).filter { it.projectId == projectId.takeUnless { p -> p == HIERARCHY_UNASSIGNED_PROJECT } }
            parentId != null -> activities.childrenOf(parentId)
            projectId != null ->
                if (projectId == HIERARCHY_UNASSIGNED_PROJECT) activities.all().filter { it.projectId == null }
                else activities.ofProject(projectId)
            else -> activities.all()
        }
        val scopedRows = call.operationScopeOrNull(operations, operation)?.let { s -> rows.filter { s.allowsActivityView(it.id) } } ?: rows
        call.respond(HttpStatusCode.OK, scopedRows.map { it.toJson() })
    }

    post("/api/hierarchy/activities") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_create")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val body = runCatching { call.receive<HierarchyCreateActivityRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@post
        }
        val name = validatedText(body.name, HIERARCHY_TEXT_MAX)
        val description = body.description?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (name == null || (body.description != null && description == null)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid text"))
            return@post
        }
        val type = try {
            ActivityType.valueOf(body.type)
        } catch (_: IllegalArgumentException) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid type"))
            return@post
        }
        if (body.parentId != null && !HIERARCHY_ID_SHAPE.matches(body.parentId)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid parentId"))
            return@post
        }
        if (body.projectId != null && !HIERARCHY_PROJECT_ID_SHAPE.matches(body.projectId)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid projectId"))
            return@post
        }
        val parent = body.parentId?.let { activities.get(ActivityId(it)) }
        if (body.parentId != null && parent == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("parent not found"))
            return@post
        }
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(body.parentId) }) return@post
        // projectId の解決: 明示があればそれ、無ければ親から継承。プロジェクトに属する
        // 親と異なる明示は木の一貫性違反 (無所属の親の子は新規に名乗れる)。
        val projectId = body.projectId ?: parent?.projectId
        if (body.projectId != null && parent != null && parent.projectId != null && body.projectId != parent.projectId) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("project_mismatch"))
            return@post
        }
        if (projectId != null && !projectExists(projectId)) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("project not found"))
            return@post
        }
        val operationKind = body.operationKind?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.operationKind != null && operationKind == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid operation_kind"))
            return@post
        }
        val operationConfig = body.operationConfig?.let { config ->
            if (config.size > 50) {
                call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid operation_config"))
                return@post
            }
            config.entries.associate { (key, value) ->
                val validKey = validatedText(key, HIERARCHY_TEXT_MAX)
                val validValue = validatedText(value, HIERARCHY_TEXT_MAX)
                if (validKey == null || validValue == null) {
                    call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid operation_config"))
                    return@post
                }
                validKey to validValue
            }
        }.orEmpty()
        val domainBinds = body.domainBinds?.toBinds<DomainBindPerm> { DomainBindPerm(it) }
        val scopedBinds = body.scopedBinds?.toBinds<ScopedBindPerm> { ScopedBindPerm(it) }
        if ((body.domainBinds != null && domainBinds == null) || (body.scopedBinds != null && scopedBinds == null)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid binds"))
            return@post
        }
        val activity = Activity(
            id = ActivityId(java.util.UUID.randomUUID().toString()),
            parentId = body.parentId?.let { ActivityId(it) },
            type = type,
            name = name,
            description = description.orEmpty(),
            operation = OperationDefinition(kind = operationKind ?: OperationKind.Noop.name, config = operationConfig),
            domainBindPerms = domainBinds.orEmpty(),
            scopedBindPerms = scopedBinds.orEmpty(),
            revision = 0,
            status = ActivityStatus.ACTIVE,
            projectId = projectId,
        )
        when (val decision = activities.create(activity)) {
            is Decision.Allowed -> {
                if (type == ActivityType.USER) operations?.addUserMember(activity.id, principal)
                call.respond(HttpStatusCode.Created, HierarchyCreateResponse(activity.id.value))
            }
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/activities/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_activity_get")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsActivityViewRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        val found = activities.get(ActivityId(id))
        if (found == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("activity not found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, found.toJson())
    }

    get("/api/hierarchy/activities/{id}/children") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_activity_children")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsActivityViewRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        if (activities.get(ActivityId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("activity not found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, activities.childrenOf(ActivityId(id)).map { it.toJson() })
    }

    get("/api/hierarchy/activities/{id}/bindings") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_activity_bindings")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsActivityViewRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        if (activities.get(ActivityId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("activity not found"))
            return@get
        }
        call.respond(
            HttpStatusCode.OK,
            (if (call.request.queryParameters["role"] == "granter") permissions.bindingsGrantedBy(EntityRef.Activity(ActivityId(id)))
            else permissions.bindingsFor(EntityRef.Activity(ActivityId(id)))).map { it.toJson() },
        )
    }

    patch("/api/hierarchy/activities/{id}/operation") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@patch
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_operation_update")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@patch
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@patch
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@patch
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@patch
        }
        val body = runCatching { call.receive<HierarchyUpdateOperationRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@patch
        }
        if (body.operationKind == null && body.operationConfig == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("nothing to update"))
            return@patch
        }
        if (body.expectedRevision == null || body.expectedRevision < 0) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid expected_revision"))
            return@patch
        }
        val operationKind = body.operationKind?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.operationKind != null && operationKind == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid operation_kind"))
            return@patch
        }
        val operationConfig = body.operationConfig?.let { config ->
            if (config.size > 50) {
                call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid operation_config"))
                return@patch
            }
            config.entries.associate { (key, value) ->
                val validKey = validatedText(key, HIERARCHY_TEXT_MAX)
                val validValue = validatedText(value, HIERARCHY_TEXT_MAX)
                if (validKey == null || validValue == null) {
                    call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid operation_config"))
                    return@patch
                }
                validKey to validValue
            }
        }
        when (val decision = activities.updateOperation(ActivityId(id), operationKind, operationConfig, body.expectedRevision)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, activities.get(ActivityId(id))!!.toJson())
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    /**
     * 手動駆動の実行口 (Activity 実行方式の確定 2026-12-11、§19 の一部)。
     * 運営者が対象 Activity をその場で1回駆動する。poller (polling)・到着 push (reactive)
     * と同じ controller で解決するため、未配線の kind は同じく拒否する。
     * 対象は ACTIVE のみ (SUSPENDED/ARCHIVED は WRONG_STATUS)。実行結果ではなく
     * 駆動の成否を返す (副作用はハンドラ側に閉じる)。
     */
    post("/api/hierarchy/activities/{id}/execute") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_execute")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@post
        }
        val activity = activities.get(ActivityId(id))
        if (activity == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("not_found"))
            return@post
        }
        if (activity.status != ActivityStatus.ACTIVE) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("wrong_status"))
            return@post
        }
        when (val decision = controller.execute(activity)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, HierarchyExecuteResponse(id, activity.operation.kind))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    patch("/api/hierarchy/activities/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@patch
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_update")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@patch
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@patch
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@patch
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@patch
        }
        val body = runCatching { call.receive<HierarchyUpdateActivityRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@patch
        }
        if (body.name == null && body.description == null && body.status == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("nothing to update"))
            return@patch
        }
        if (body.expectedRevision == null || body.expectedRevision < 0) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid expected_revision"))
            return@patch
        }
        val name = body.name?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.name != null && name == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid name"))
            return@patch
        }
        val description = body.description?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.description != null && description == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid description"))
            return@patch
        }
        val status = body.status?.let {
            try {
                ActivityStatus.valueOf(it)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        if (body.status != null && status == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid status"))
            return@patch
        }
        val current = activities.get(ActivityId(id))
        if (current == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("activity not found"))
            return@patch
        }
        val parentId = current.parentId
        if (parentId == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("not child"))
            return@patch
        }
        if (activities.get(parentId) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("parent not found"))
            return@patch
        }
        val updated = current.copy(
            name = name ?: current.name,
            description = description ?: current.description,
            status = status ?: current.status,
        )
        when (val decision = activities.updateChild(parentId, updated, body.expectedRevision)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, activities.get(ActivityId(id))!!.toJson())
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    delete("/api/hierarchy/activities/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_delete")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@delete
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@delete
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@delete
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@delete
        }
        val current = activities.get(ActivityId(id))
        if (current == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("activity not found"))
            return@delete
        }
        val parentId = current.parentId
        if (parentId == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("not child"))
            return@delete
        }
        if (activities.get(parentId) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("parent not found"))
            return@delete
        }
        when (val guardDecision = canDeleteActivityChild(ActivityId(id), orders)) {
            is Decision.Refused -> {
                call.respond(guardDecision.httpStatus(), HierarchyApiError(guardDecision.reason.name.lowercase()))
                return@delete
            }
            else -> {}
        }
        when (val decision = activities.deleteChild(parentId, ActivityId(id))) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, HierarchyCreateResponse(id))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/orders") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_order_list")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val activityId = call.request.queryParameters["activityId"]?.let {
            if (!HIERARCHY_ID_SHAPE.matches(it)) {
                call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid activityId"))
                return@get
            }
            ActivityId(it)
        }
        val rows = if (activityId == null) orders.all() else orders.ofActivity(activityId)
        val scopedRows = call.operationScopeOrNull(operations, operation)?.let { s -> rows.filter { s.allowsOrder(it) } } ?: rows
        call.respond(HttpStatusCode.OK, scopedRows.map { it.toJson() })
    }

    post("/api/hierarchy/orders") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_order_create")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val body = runCatching { call.receive<HierarchyCreateOrderRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@post
        }
        val title = validatedText(body.title, HIERARCHY_TEXT_MAX)
        val description = body.description?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (title == null || (body.description != null && description == null)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid text"))
            return@post
        }
        if (!HIERARCHY_ID_SHAPE.matches(body.activityId) || (body.parentOrderId != null && !HIERARCHY_ID_SHAPE.matches(body.parentOrderId))) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@post
        }
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(body.activityId) && (body.parentOrderId == null || it.allowsOrderRaw(body.parentOrderId)) }) return@post
        val domainBinds = body.domainBinds?.toBinds<DomainBindPerm> { DomainBindPerm(it) }
        val scopedBinds = body.scopedBinds?.toBinds<ScopedBindPerm> { ScopedBindPerm(it) }
        if ((body.domainBinds != null && domainBinds == null) || (body.scopedBinds != null && scopedBinds == null)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid binds"))
            return@post
        }
        val order = Order(
            id = OrderId(java.util.UUID.randomUUID().toString()),
            activityId = ActivityId(body.activityId),
            parentId = body.parentOrderId?.let { OrderId(it) },
            title = title,
            description = description.orEmpty(),
            acceptanceCriteria = emptyList(),
            domainBindPerms = domainBinds.orEmpty(),
            scopedBindPerms = scopedBinds.orEmpty(),
            revision = 0,
            status = OrderStatus.OPEN,
        )
        val decision = if (body.parentOrderId == null) {
            val activity = activities.get(ActivityId(body.activityId))
            if (activity == null) {
                call.respond(HttpStatusCode.NotFound, HierarchyApiError("activity not found"))
                return@post
            }
            orders.createTopLevel(activity, order)
        } else {
            val parent = orders.get(OrderId(body.parentOrderId))
            if (parent == null) {
                call.respond(HttpStatusCode.NotFound, HierarchyApiError("order not found"))
                return@post
            }
            orders.createChild(parent, order)
        }
        when (decision) {
            is Decision.Allowed -> call.respond(HttpStatusCode.Created, HierarchyCreateResponse(order.id.value))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/orders/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_order_get")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        val found = orders.get(OrderId(id))
        if (found == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("order not found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, found.toJson())
    }

    patch("/api/hierarchy/orders/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@patch
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_order_update")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@patch
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@patch
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(call.pathParam("id")) }) return@patch
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@patch
        }
        val body = runCatching { call.receive<HierarchyUpdateOrderRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@patch
        }
        if (body.title == null && body.description == null && body.status == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("nothing to update"))
            return@patch
        }
        if (body.expectedRevision == null || body.expectedRevision < 0) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid expected_revision"))
            return@patch
        }
        val title = body.title?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.title != null && title == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid title"))
            return@patch
        }
        val description = body.description?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.description != null && description == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid description"))
            return@patch
        }
        val status = body.status?.let {
            try {
                OrderStatus.valueOf(it)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        if (body.status != null && status == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid status"))
            return@patch
        }
        val current = orders.get(OrderId(id))
        if (current == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("order not found"))
            return@patch
        }
        val parentId = current.parentId
        if (parentId == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("not child"))
            return@patch
        }
        if (orders.get(parentId) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("parent not found"))
            return@patch
        }
        val updated = current.copy(
            title = title ?: current.title,
            description = description ?: current.description,
            status = status ?: current.status,
        )
        when (val decision = orders.updateChild(parentId, updated, body.expectedRevision)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, orders.get(OrderId(id))!!.toJson())
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    delete("/api/hierarchy/orders/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_order_delete")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@delete
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@delete
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(call.pathParam("id")) }) return@delete
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@delete
        }
        val current = orders.get(OrderId(id))
        if (current == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("order not found"))
            return@delete
        }
        val parentId = current.parentId
        if (parentId == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("not child"))
            return@delete
        }
        if (orders.get(parentId) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("parent not found"))
            return@delete
        }
        when (val guardDecision = canDeleteOrderChild(OrderId(id), tasks, dependencies)) {
            is Decision.Refused -> {
                call.respond(guardDecision.httpStatus(), HierarchyApiError(guardDecision.reason.name.lowercase()))
                return@delete
            }
            else -> {}
        }
        when (val decision = orders.deleteChild(parentId, OrderId(id))) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, HierarchyCreateResponse(id))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/orders/{id}/children") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_order_children")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        if (orders.get(OrderId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("order not found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, orders.childrenOf(OrderId(id)).map { it.toJson() })
    }

    get("/api/hierarchy/orders/{id}/bindings") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_order_bindings")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        if (orders.get(OrderId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("order not found"))
            return@get
        }
        call.respond(
            HttpStatusCode.OK,
            (if (call.request.queryParameters["role"] == "granter") permissions.bindingsGrantedBy(EntityRef.Order(OrderId(id)))
            else permissions.bindingsFor(EntityRef.Order(OrderId(id)))).map { it.toJson() },
        )
    }

    get("/api/hierarchy/tasks") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_task_list")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val orderId = call.request.queryParameters["orderId"]?.let {
            if (!HIERARCHY_ID_SHAPE.matches(it)) {
                call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid orderId"))
                return@get
            }
            OrderId(it)
        }
        val rows = if (orderId == null) tasks.all() else tasks.ofOrder(orderId)
        val scopedRows = call.operationScopeOrNull(operations, operation)?.let { s -> rows.filter { s.allowsTask(it) } } ?: rows
        call.respond(HttpStatusCode.OK, scopedRows.map { it.toJson() })
    }

    post("/api/hierarchy/tasks") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_task_create")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val body = runCatching { call.receive<HierarchyCreateTaskRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@post
        }
        val title = validatedText(body.title, HIERARCHY_TEXT_MAX)
        val description = body.description?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (title == null || (body.description != null && description == null)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid text"))
            return@post
        }
        if (!HIERARCHY_ID_SHAPE.matches(body.orderId) || (body.parentTaskId != null && !HIERARCHY_ID_SHAPE.matches(body.parentTaskId))) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@post
        }
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(body.orderId) && (body.parentTaskId == null || it.allowsTaskRaw(body.parentTaskId)) }) return@post
        val execPerms = body.execPerms?.toExecPerms()
        if (body.execPerms != null && execPerms == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid exec_perms"))
            return@post
        }
        val task = Task(
            id = TaskId(java.util.UUID.randomUUID().toString()),
            orderId = OrderId(body.orderId),
            parentId = body.parentTaskId?.let { TaskId(it) },
            title = title,
            description = description.orEmpty(),
            execPerms = execPerms.orEmpty(),
            revision = 0,
            status = TaskStatus.PENDING,
        )
        val decision = if (body.parentTaskId == null) {
            val order = orders.get(OrderId(body.orderId))
            if (order == null) {
                call.respond(HttpStatusCode.NotFound, HierarchyApiError("order not found"))
                return@post
            }
            tasks.create(order, task)
        } else {
            val parent = tasks.get(TaskId(body.parentTaskId))
            if (parent == null) {
                call.respond(HttpStatusCode.NotFound, HierarchyApiError("task not found"))
                return@post
            }
            tasks.createChild(parent, task)
        }
        when (decision) {
            is Decision.Allowed -> call.respond(HttpStatusCode.Created, HierarchyCreateResponse(task.id.value))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/tasks/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_task_get")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        val found = tasks.get(TaskId(id))
        if (found == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("task not found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, found.toJson())
    }

    patch("/api/hierarchy/tasks/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@patch
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_task_update")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@patch
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@patch
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@patch
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@patch
        }
        val body = runCatching { call.receive<HierarchyUpdateTaskRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@patch
        }
        if (body.title == null && body.description == null && body.status == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("nothing to update"))
            return@patch
        }
        if (body.expectedRevision == null || body.expectedRevision < 0) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid expected_revision"))
            return@patch
        }
        val title = body.title?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.title != null && title == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid title"))
            return@patch
        }
        val description = body.description?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.description != null && description == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid description"))
            return@patch
        }
        val status = body.status?.let {
            try {
                TaskStatus.valueOf(it)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        if (body.status != null && status == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid status"))
            return@patch
        }
        val current = tasks.get(TaskId(id))
        if (current == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("task not found"))
            return@patch
        }
        val parentId = current.parentId
        if (parentId == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("not child"))
            return@patch
        }
        if (tasks.get(parentId) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("parent not found"))
            return@patch
        }
        val updated = current.copy(
            title = title ?: current.title,
            description = description ?: current.description,
            status = status ?: current.status,
        )
        when (val decision = tasks.updateChild(parentId, updated, body.expectedRevision)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, tasks.get(TaskId(id))!!.toJson())
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    delete("/api/hierarchy/tasks/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_task_delete")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@delete
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@delete
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@delete
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@delete
        }
        val current = tasks.get(TaskId(id))
        if (current == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("task not found"))
            return@delete
        }
        val parentId = current.parentId
        if (parentId == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("not child"))
            return@delete
        }
        if (tasks.get(parentId) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("parent not found"))
            return@delete
        }
        when (val guardDecision = canDeleteTaskChild(TaskId(id), taskRuns, dependencies)) {
            is Decision.Refused -> {
                call.respond(guardDecision.httpStatus(), HierarchyApiError(guardDecision.reason.name.lowercase()))
                return@delete
            }
            else -> {}
        }
        when (val decision = tasks.deleteChild(parentId, TaskId(id))) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, HierarchyCreateResponse(id))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/tasks/{id}/children") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_task_children")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        if (tasks.get(TaskId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("task not found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, tasks.childrenOf(TaskId(id)).map { it.toJson() })
    }

    get("/api/hierarchy/tasks/{id}/bindings") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_task_bindings")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        if (tasks.get(TaskId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("task not found"))
            return@get
        }
        call.respond(
            HttpStatusCode.OK,
            (if (call.request.queryParameters["role"] == "granter") permissions.bindingsGrantedBy(EntityRef.Task(TaskId(id)))
            else permissions.bindingsFor(EntityRef.Task(TaskId(id)))).map { it.toJson() },
        )
    }

    post("/api/hierarchy/orders/{id}/dependencies") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_order_dependency_add")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(call.pathParam("id")) }) return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@post
        }
        val body = runCatching { call.receive<HierarchyDependencyRequest>() }.getOrNull()
        if (body == null || !HIERARCHY_ID_SHAPE.matches(body.dependsOnId)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@post
        }
        when (val decision = dependencies.addOrderDependency(OrderId(id), OrderId(body.dependsOnId))) {
            is Decision.Allowed -> call.respond(HttpStatusCode.Created, HierarchyCreateResponse(id))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/orders/{id}/dependencies") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_order_dependency_list")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        if (orders.get(OrderId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("order not found"))
            return@get
        }
        call.respond(
            HttpStatusCode.OK,
            HierarchyDependencyList(
                dependsOn = dependencies.orderDependenciesOf(OrderId(id)).map { it.value },
                dependents = dependencies.orderDependentsOf(OrderId(id)).map { it.value },
            ),
        )
    }

    delete("/api/hierarchy/orders/{id}/dependencies") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_order_dependency_remove")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@delete
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@delete
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(call.pathParam("id")) }) return@delete
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@delete
        }
        val body = runCatching { call.receive<HierarchyDependencyRequest>() }.getOrNull()
        if (body == null || !HIERARCHY_ID_SHAPE.matches(body.dependsOnId)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@delete
        }
        if (orders.get(OrderId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("order not found"))
            return@delete
        }
        if (dependencies.removeOrderDependency(OrderId(id), OrderId(body.dependsOnId))) {
            call.respond(HttpStatusCode.OK, HierarchyCreateResponse(id))
        } else {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("dependency not found"))
        }
    }

    post("/api/hierarchy/tasks/{id}/dependencies") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_task_dependency_add")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@post
        }
        val body = runCatching { call.receive<HierarchyDependencyRequest>() }.getOrNull()
        if (body == null || !HIERARCHY_ID_SHAPE.matches(body.dependsOnId)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@post
        }
        when (val decision = dependencies.addTaskDependency(TaskId(id), TaskId(body.dependsOnId))) {
            is Decision.Allowed -> call.respond(HttpStatusCode.Created, HierarchyCreateResponse(id))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/tasks/{id}/dependencies") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_task_dependency_list")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@get
        }
        if (tasks.get(TaskId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("task not found"))
            return@get
        }
        call.respond(
            HttpStatusCode.OK,
            HierarchyDependencyList(
                dependsOn = dependencies.taskDependenciesOf(TaskId(id)).map { it.value },
                dependents = dependencies.taskDependentsOf(TaskId(id)).map { it.value },
            ),
        )
    }

    delete("/api/hierarchy/tasks/{id}/dependencies") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_task_dependency_remove")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@delete
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@delete
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@delete
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid id"))
            return@delete
        }
        val body = runCatching { call.receive<HierarchyDependencyRequest>() }.getOrNull()
        if (body == null || !HIERARCHY_ID_SHAPE.matches(body.dependsOnId)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@delete
        }
        if (tasks.get(TaskId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("task not found"))
            return@delete
        }
        if (dependencies.removeTaskDependency(TaskId(id), TaskId(body.dependsOnId))) {
            call.respond(HttpStatusCode.OK, HierarchyCreateResponse(id))
        } else {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("dependency not found"))
        }
    }

    get("/api/hierarchy/bindings/impact") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_binding_impact")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val granter = parseEntityRef(
            call.request.queryParameters["granterKind"].orEmpty(),
            call.request.queryParameters["granterId"].orEmpty(),
        )
        val target = parseEntityRef(
            call.request.queryParameters["targetKind"].orEmpty(),
            call.request.queryParameters["targetId"].orEmpty(),
        )
        if (granter == null || target == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid entity"))
            return@get
        }
        if (!call.scopeAllows(operations, operation) { it.allowsEntity(granter) && it.allowsEntity(target) }) return@get
        // 失効影響のプレビュー (変更しない)。実際の失効は DELETE /api/hierarchy/bindings。
        val preview = revocations.preview(granter, target)
        call.respond(
            HttpStatusCode.OK,
            HierarchyRevokeResponse(
                revoked = preview.revoked.size,
                stripped = preview.stripped.map {
                    when (it) {
                        is EntityRef.Activity -> EntityRefJson("ACTIVITY", it.id.value)
                        is EntityRef.Order -> EntityRefJson("ORDER", it.id.value)
                        is EntityRef.Task -> EntityRefJson("TASK", it.id.value)
                    }
                },
                stoppedRuns = preview.stoppedRuns.map { it.value },
            ),
        )
    }

    post("/api/hierarchy/bindings") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_binding_grant")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val body = runCatching { call.receive<HierarchyGrantRequest>() }.getOrNull()
        val granter = body?.let { parseEntityRef(it.granter.kind, it.granter.id) }
        val target = body?.let { parseEntityRef(it.target.kind, it.target.id) }
        if (granter == null || target == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@post
        }
        if (!call.scopeAllows(operations, operation) { it.allowsEntity(granter) && it.allowsEntity(target) }) return@post
        val assignment = body.assignment?.let {
            try {
                BindAssignment.valueOf(it)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        if (assignment == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid assignment"))
            return@post
        }
        val perms = body.execPerms?.toExecPerms()
        if (perms == null || perms.isEmpty()) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid exec_perms"))
            return@post
        }
        if (body.expectedRevision == null || body.expectedRevision < 0) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid expected_revision"))
            return@post
        }
        when (val decision = grants.grant(granter, target, assignment, perms, body.expectedRevision)) {
            is GrantDecision.Granted -> call.respond(HttpStatusCode.Created, HierarchyCreateResponse(decision.binding.id!!.value.toString()))
            is GrantDecision.Refused -> call.respond(decision.httpStatus(), HierarchyApiError(decision.reason.name.lowercase()))
        }
    }

    delete("/api/hierarchy/bindings") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyApiError("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_binding_revoke")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyApiError("forbidden"))
            return@delete
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@delete
        val body = runCatching { call.receive<HierarchyRevokeRequest>() }.getOrNull()
        val granter = body?.let { parseEntityRef(it.granter.kind, it.granter.id) }
        val target = body?.let { parseEntityRef(it.target.kind, it.target.id) }
        if (granter == null || target == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid body"))
            return@delete
        }
        if (!call.scopeAllows(operations, operation) { it.allowsEntity(granter) && it.allowsEntity(target) }) return@delete
        val result = revocations.revoke(granter, target)
        if (result.revoked.isEmpty()) {
            call.respond(HttpStatusCode.NotFound, HierarchyApiError("binding not found"))
            return@delete
        }
        // 停止要求 (CANCELLING) にした Run へ実行者への指示を送る (未配線なら遷移のみ)。
        result.stoppedRuns.forEach { stops?.dispatchStop(it) }
        call.respond(
            HttpStatusCode.OK,
            HierarchyRevokeResponse(
                revoked = result.revoked.size,
                stripped = result.stripped.map {
                    when (it) {
                        is EntityRef.Activity -> EntityRefJson("ACTIVITY", it.id.value)
                        is EntityRef.Order -> EntityRefJson("ORDER", it.id.value)
                        is EntityRef.Task -> EntityRefJson("TASK", it.id.value)
                    }
                },
                stoppedRuns = result.stoppedRuns.map { it.value },
            ),
        )
    }
}

internal val HIERARCHY_ID_SHAPE = Regex("[A-Za-z0-9_\\-.]{1,64}")
internal const val HIERARCHY_TEXT_MAX = 256
/** プロジェクトの形 (ULID)。サーバーの PROJECT_ID_SHAPE と同じ。 */
internal val HIERARCHY_PROJECT_ID_SHAPE = Regex("[0-9A-Z]{26}")
/** 無所属の projectId フィルタ値 (サーバーの `unassigned` と同じ)。一覧のみ。 */
internal const val HIERARCHY_UNASSIGNED_PROJECT = "unassigned"

private fun Decision.Refused.httpStatus(): HttpStatusCode = when (reason) {
    Refusal.NOT_FOUND -> HttpStatusCode.NotFound
    Refusal.ALREADY_EXISTS -> HttpStatusCode.Conflict
    Refusal.REVISION_MISMATCH -> HttpStatusCode.Conflict
    else -> HttpStatusCode.BadRequest
}

private fun GrantDecision.Refused.httpStatus(): HttpStatusCode = when (reason) {
    Refusal.NOT_FOUND -> HttpStatusCode.NotFound
    Refusal.REVISION_MISMATCH -> HttpStatusCode.Conflict
    else -> HttpStatusCode.BadRequest
}

private fun List<HierarchyPermJson>.toExecPerms(): Set<ExecPerm>? {
    if (size > 50) return null
    return map { perm ->
        val resource = validatedText(perm.resource, HIERARCHY_TEXT_MAX) ?: return null
        if (perm.actions.isEmpty() || perm.actions.size > 50) return null
        val actions = perm.actions.map { validatedText(it, HIERARCHY_TEXT_MAX) ?: return null }.toSet()
        if (perm.constraints.size > 50) return null
        val constraints = perm.constraints.map { validatedText(it, HIERARCHY_TEXT_MAX) ?: return null }.toSet()
        ExecPerm(ResourceRef(resource), actions, constraints)
    }.toSet()
}

private fun <T> List<HierarchyPermJson>.toBinds(wrap: (Set<ExecPerm>) -> T): Set<T>? {
    val perms = toExecPerms() ?: return null
    if (perms.isEmpty()) return emptySet()
    return setOf(wrap(perms))
}

private fun Activity.toJson() = HierarchyActivityJson(
    id = id.value,
    parentId = parentId?.value,
    type = type.name,
    name = name,
    description = description,
    operationKind = operation.kind,
    operationConfig = operation.config,
    revision = revision,
    status = status.name,
    domainBinds = domainBindPerms.flatMap { it.permissions }.map { it.toJson() },
    scopedBinds = scopedBindPerms.flatMap { it.permissions }.map { it.toJson() },
    projectId = projectId,
    budgetIds = budgetIds.map { it.value },
)

private fun Order.toJson() = HierarchyOrderJson(
    id = id.value,
    activityId = activityId.value,
    parentId = parentId?.value,
    title = title,
    description = description,
    revision = revision,
    status = status.name,
    domainBinds = domainBindPerms.flatMap { it.permissions }.map { it.toJson() },
    scopedBinds = scopedBindPerms.flatMap { it.permissions }.map { it.toJson() },
)

private fun EntityRef.toJson(): EntityRefJson = when (this) {
    is EntityRef.Activity -> EntityRefJson("ACTIVITY", id.value)
    is EntityRef.Order -> EntityRefJson("ORDER", id.value)
    is EntityRef.Task -> EntityRefJson("TASK", id.value)
}

private fun PermissionBinding.toJson(): HierarchyBindingJson {
    return HierarchyBindingJson(
        granter = granter.toJson(),
        target = target.toJson(),
        assignment = assignment.name,
        execPerms = perms.map { HierarchyPermJson(it.resource.value, it.actions.toList(), it.constraints.toList()) },
    )
}

private fun Task.toJson() = HierarchyTaskJson(
    id = id.value,
    orderId = orderId.value,
    parentId = parentId?.value,
    title = title,
    description = description,
    revision = revision,
    status = status.name,
    execPerms = execPerms.map { it.toJson() },
)

private fun ExecPerm.toJson() = HierarchyPermJson(resource.value, actions.toList(), constraints.toList())
