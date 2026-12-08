package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.DependencyService
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.ExecPerm
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.OperationKind
import net.kigawa.kivra.core.hierarchy.Order
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.OrderStatus
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.ResourceRef
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.hierarchy.Task
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.core.hierarchy.TaskStatus

/**
 * Hierarchy REST API (basic design spec §9): Activity / Order / Task reads and creations.
 *
 * Registered only when `KIVRA_AUTH_MODE` is set (the same condition as the Task API): every call needs an
 * authenticated principal (401 otherwise). Reads need [Permission.READ], creations need [Permission.ORDER_MANAGE]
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
)

@Serializable
data class HierarchyTaskJson(
    val id: String,
    val orderId: String,
    val parentId: String? = null,
    val title: String,
    val description: String,
    val status: String,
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
data class HierarchyDependencyRequest(val dependsOnId: String)

@Serializable
data class HierarchyDependencyList(val dependsOn: List<String>, val dependents: List<String>)

@Serializable
private data class HierarchyApiError(val error: String)

internal fun Route.configureHierarchyRoutes(
    activities: ActivityManager,
    orders: OrderManager,
    tasks: TaskManager,
    dependencies: DependencyService,
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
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
        val parentId = call.request.queryParameters["parentId"]?.let {
            if (!HIERARCHY_ID_SHAPE.matches(it)) {
                call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid parentId"))
                return@get
            }
            ActivityId(it)
        }
        val rows = if (parentId == null) activities.all() else activities.childrenOf(parentId)
        call.respond(HttpStatusCode.OK, rows.map { it.toJson() })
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
        )
        when (val decision = activities.create(activity)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.Created, HierarchyCreateResponse(activity.id.value))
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
        val activityId = call.request.queryParameters["activityId"]?.let {
            if (!HIERARCHY_ID_SHAPE.matches(it)) {
                call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid activityId"))
                return@get
            }
            ActivityId(it)
        }
        val rows = if (activityId == null) orders.all() else orders.ofActivity(activityId)
        call.respond(HttpStatusCode.OK, rows.map { it.toJson() })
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
        val orderId = call.request.queryParameters["orderId"]?.let {
            if (!HIERARCHY_ID_SHAPE.matches(it)) {
                call.respond(HttpStatusCode.BadRequest, HierarchyApiError("invalid orderId"))
                return@get
            }
            OrderId(it)
        }
        val rows = if (orderId == null) tasks.all() else tasks.ofOrder(orderId)
        call.respond(HttpStatusCode.OK, rows.map { it.toJson() })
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
}

internal val HIERARCHY_ID_SHAPE = Regex("[A-Za-z0-9_\\-.]{1,64}")
internal const val HIERARCHY_TEXT_MAX = 256

private fun Decision.Refused.httpStatus(): HttpStatusCode = when (reason) {
    Refusal.NOT_FOUND -> HttpStatusCode.NotFound
    Refusal.ALREADY_EXISTS -> HttpStatusCode.Conflict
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
)

private fun Order.toJson() = HierarchyOrderJson(
    id = id.value,
    activityId = activityId.value,
    parentId = parentId?.value,
    title = title,
    description = description,
    revision = revision,
    status = status.name,
)

private fun Task.toJson() = HierarchyTaskJson(
    id = id.value,
    orderId = orderId.value,
    parentId = parentId?.value,
    title = title,
    description = description,
    status = status.name,
)
