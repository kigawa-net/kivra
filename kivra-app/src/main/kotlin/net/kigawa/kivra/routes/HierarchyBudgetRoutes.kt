package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.time.Instant
import kotlinx.serialization.Serializable
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.AllocationId
import net.kigawa.kivra.core.hierarchy.Budget
import net.kigawa.kivra.core.hierarchy.BudgetAllocation
import net.kigawa.kivra.core.hierarchy.BudgetId
import net.kigawa.kivra.core.hierarchy.BudgetManager
import net.kigawa.kivra.core.hierarchy.BudgetPeriod
import net.kigawa.kivra.core.hierarchy.BudgetPolicy
import net.kigawa.kivra.core.hierarchy.BudgetRequest
import net.kigawa.kivra.core.hierarchy.BudgetRequestId
import net.kigawa.kivra.core.hierarchy.BudgetSummary
import net.kigawa.kivra.core.hierarchy.CostEntry
import net.kigawa.kivra.core.hierarchy.CostType
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.Money
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.OrderStore
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.ReservationId
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskStore
import net.kigawa.kivra.core.hierarchy.parseEntityRef
import net.kigawa.kivra.core.hierarchy.sumCostsByCurrency

/**
 * P3 S3: Activity 予算の REST API。
 *
 * 読み取りは READ、作成・割当・予約・精算・申請・決定は ORDER_MANAGE。
 * ID はサーバ採番 UUID。金額は最小通貨単位の整数 + 通貨 (既定 JPY)。
 * 上限の直接変更 API は無い (追加は申請→承認の経路のみ)。
 */
@Serializable
data class HierarchyBudgetJson(
    val id: String,
    val activityId: String,
    val limitMinor: Long,
    val currency: String,
    val period: String,
    val policy: List<String>,
    val revision: Long,
)

@Serializable
data class HierarchyCreateBudgetRequest(
    val limitMinor: Long,
    val currency: String = "JPY",
    val period: String,
    val policy: List<String>,
)

@Serializable
data class HierarchyAllocationJson(
    val id: String,
    val parentActivityId: String,
    val childActivityId: String,
    val amountMinor: Long,
    val currency: String,
    val period: String,
)

@Serializable
data class HierarchyCreateAllocationRequest(
    val childId: String,
    val amountMinor: Long,
    val currency: String = "JPY",
    val period: String,
)

@Serializable
data class HierarchyRevokeAllocationRequest(val childId: String, val period: String)

@Serializable
data class HierarchyReservationJson(
    val id: String,
    val activityId: String,
    val executorKind: String,
    val executorId: String,
    val estimatedMinor: Long,
    val currency: String,
    val expiresAt: String,
)

@Serializable
data class HierarchyCreateReservationRequest(
    val executorKind: String,
    val executorId: String,
    val estimatedMinor: Long,
    val currency: String = "JPY",
    val expiresAt: String,
)

@Serializable
data class HierarchySettleReservationRequest(val actualMinor: Long, val currency: String = "JPY")

@Serializable
data class HierarchyCostEntryJson(
    val id: String,
    val activityId: String,
    val executorKind: String,
    val executorId: String,
    val costType: String,
    val amountMinor: Long,
    val currency: String,
    val createdAt: String,
)

/** 通貨別の消費額の合計 (Order / Task 単位の集計、2026-12-19)。上限は持たない。 */
@Serializable
data class HierarchyCostTotalJson(val currency: String, val amountMinor: Long, val entries: Int)

/** Executor (Order / Task) 単位の消費額の集計。 */
@Serializable
data class HierarchyExecutorCostsJson(
    val executorKind: String,
    val executorId: String,
    val totals: List<HierarchyCostTotalJson>,
    val costs: List<HierarchyCostEntryJson>,
)

@Serializable
data class HierarchyBudgetRequestJson(
    val id: String,
    val activityId: String,
    val budgetId: String,
    val amountMinor: Long,
    val currency: String,
    val reason: String,
    val status: String,
)

@Serializable
data class HierarchyCreateBudgetRequestRequest(
    val budgetId: String,
    val amountMinor: Long,
    val currency: String = "JPY",
    val reason: String,
)

@Serializable
data class HierarchyDecideBudgetRequestRequest(val approverId: String, val approved: Boolean)

@Serializable
private data class HierarchyBudgetApiError(val error: String)

@Serializable
data class HierarchyBudgetSummaryJson(
    val budgetId: String,
    val activityId: String,
    val period: String,
    val currency: String,
    val limitMinor: Long,
    val allocatedMinor: Long,
    val reservedMinor: Long,
    val consumedMinor: Long,
    val availableMinor: Long,
)

@Serializable
data class HierarchyBudgetOverviewJson(
    val summaries: List<HierarchyBudgetSummaryJson>,
    val allocations: List<HierarchyAllocationJson>,
)

private fun Budget.toJson() = HierarchyBudgetJson(
    id = id.value,
    activityId = activityId.value,
    limitMinor = limit.amountMinor,
    currency = limit.currency,
    period = period.name,
    policy = policy.map { it.name },
    revision = revision,
)

private fun BudgetAllocation.toJson() = HierarchyAllocationJson(
    id = id.value,
    parentActivityId = parentActivityId.value,
    childActivityId = childActivityId.value,
    amountMinor = amount.amountMinor,
    currency = amount.currency,
    period = period.name,
)

private fun net.kigawa.kivra.core.hierarchy.BudgetReservation.toJson() = HierarchyReservationJson(
    id = id.value,
    activityId = activityId.value,
    executorKind = executor.kindName(),
    executorId = executor.entityId(),
    estimatedMinor = estimatedCost.amountMinor,
    currency = estimatedCost.currency,
    expiresAt = expiresAt.toString(),
)

private fun CostEntry.toJson() = HierarchyCostEntryJson(
    id = id.value,
    activityId = activityId.value,
    executorKind = executor.kindName(),
    executorId = executor.entityId(),
    costType = costType.name,
    amountMinor = amount.amountMinor,
    currency = amount.currency,
    createdAt = createdAt.toString(),
)

private fun BudgetSummary.toJson() = HierarchyBudgetSummaryJson(
    budgetId = budgetId.value,
    activityId = activityId.value,
    period = period.name,
    currency = currency,
    limitMinor = limitMinor,
    allocatedMinor = allocatedMinor,
    reservedMinor = reservedMinor,
    consumedMinor = consumedMinor,
    availableMinor = availableMinor,
)

private fun BudgetRequest.toJson() = HierarchyBudgetRequestJson(
    id = id.value,
    activityId = activityId.value,
    budgetId = budgetId.value,
    amountMinor = amount.amountMinor,
    currency = amount.currency,
    reason = reason,
    status = status.name,
)

private fun net.kigawa.kivra.core.hierarchy.EntityRef.kindName(): String = when (this) {
    is net.kigawa.kivra.core.hierarchy.EntityRef.Activity -> "ACTIVITY"
    is net.kigawa.kivra.core.hierarchy.EntityRef.Order -> "ORDER"
    is net.kigawa.kivra.core.hierarchy.EntityRef.Task -> "TASK"
}

private fun net.kigawa.kivra.core.hierarchy.EntityRef.entityId(): String = when (this) {
    is net.kigawa.kivra.core.hierarchy.EntityRef.Activity -> id.value
    is net.kigawa.kivra.core.hierarchy.EntityRef.Order -> id.value
    is net.kigawa.kivra.core.hierarchy.EntityRef.Task -> id.value
}

private fun Decision.Refused.httpStatus(): HttpStatusCode = when (reason) {
    Refusal.NOT_FOUND -> HttpStatusCode.NotFound
    else -> HttpStatusCode.BadRequest
}

private fun parsePeriod(raw: String): BudgetPeriod? = runCatching { BudgetPeriod.valueOf(raw) }.getOrNull()

private fun parsePolicies(raw: List<String>): Set<BudgetPolicy>? {
    if (raw.isEmpty()) return null
    return runCatching { raw.map { BudgetPolicy.valueOf(it) }.toSet() }.getOrNull()
}

internal fun Route.configureHierarchyBudgetRoutes(
    budgets: BudgetManager,
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
    /** Order / Task 単位の消費集計で実在を確認する。未配線 (既定) では確認しない。 */
    orders: OrderStore? = null,
    tasks: TaskStore? = null,
    operations: OperationContextService? = null,
) {
    get("/api/hierarchy/activities/{id}/budgets") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_activity_budgets")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@get
        }
        call.respond(HttpStatusCode.OK, budgets.forActivity(ActivityId(id)).map { it.toJson() })
    }

    get("/api/hierarchy/budget-overview") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_budget_overview")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val scope = call.operationScopeOrNull(operations, operation)
        call.respond(
            HttpStatusCode.OK,
            HierarchyBudgetOverviewJson(
                summaries = budgets.summarizeAll().filter { scope?.allowsActivity(it.activityId) ?: true }.map { it.toJson() },
                allocations = budgets.allAllocations()
                    .filter { scope?.let { s -> s.allowsActivity(it.parentActivityId) && s.allowsActivity(it.childActivityId) } ?: true }
                    .map { it.toJson() },
            ),
        )
    }

    post("/api/hierarchy/activities/{id}/budgets") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_budget_create")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@post
        }
        val body = runCatching { call.receive<HierarchyCreateBudgetRequest>() }.getOrNull()
        val period = body?.let { parsePeriod(it.period) }
        val policy = body?.let { parsePolicies(it.policy) }
        if (body == null || period == null || policy == null || body.limitMinor < 0 || body.currency.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid body"))
            return@post
        }
        val created = budgets.createBudget(ActivityId(id), Money(body.limitMinor, body.currency), period, policy)
        if (created == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyBudgetApiError("activity not found"))
            return@post
        }
        call.respond(HttpStatusCode.OK, created.toJson())
    }

    get("/api/hierarchy/activities/{id}/allocations") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_activity_allocations")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@get
        }
        val direction = call.request.queryParameters["direction"] ?: "out"
        val rows = when (direction) {
            "in" -> budgets.allocationsTo(ActivityId(id))
            "out" -> budgets.allocationsFrom(ActivityId(id))
            else -> {
                call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid direction"))
                return@get
            }
        }
        call.respond(HttpStatusCode.OK, rows.map { it.toJson() })
    }

    post("/api/hierarchy/activities/{id}/allocations") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_allocation_create")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@post
        }
        val body = runCatching { call.receive<HierarchyCreateAllocationRequest>() }.getOrNull()
        val period = body?.let { parsePeriod(it.period) }
        if (body == null || period == null || !HIERARCHY_ID_SHAPE.matches(body.childId) ||
            body.amountMinor < 0 || body.currency.isBlank()
        ) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid body"))
            return@post
        }
        when (val decision = budgets.allocate(ActivityId(id), ActivityId(body.childId), Money(body.amountMinor, body.currency), period)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, budgets.allocationsFrom(ActivityId(id)).map { it.toJson() })
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyBudgetApiError(decision.reason.name.lowercase()))
        }
    }

    delete("/api/hierarchy/activities/{id}/allocations") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_allocation_revoke")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@delete
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@delete
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@delete
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@delete
        }
        val body = runCatching { call.receive<HierarchyRevokeAllocationRequest>() }.getOrNull()
        val period = body?.let { parsePeriod(it.period) }
        if (body == null || period == null || !HIERARCHY_ID_SHAPE.matches(body.childId)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid body"))
            return@delete
        }
        when (val decision = budgets.reclaim(ActivityId(id), ActivityId(body.childId), period)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, budgets.allocationsFrom(ActivityId(id)).map { it.toJson() })
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyBudgetApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/activities/{id}/reservations") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_activity_reservations")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@get
        }
        call.respond(HttpStatusCode.OK, budgets.reservationsOf(ActivityId(id)).map { it.toJson() })
    }

    post("/api/hierarchy/activities/{id}/reservations") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_reservation_create")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@post
        }
        val body = runCatching { call.receive<HierarchyCreateReservationRequest>() }.getOrNull()
        val executor = body?.let { parseEntityRef(it.executorKind, it.executorId) }
        val expiresAt = body?.let { runCatching { Instant.parse(it.expiresAt) }.getOrNull() }
        if (body == null || executor == null || expiresAt == null || body.estimatedMinor < 0 || body.currency.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid body"))
            return@post
        }
        when (val decision = budgets.reserve(ActivityId(id), executor, Money(body.estimatedMinor, body.currency), expiresAt)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, budgets.reservationsOf(ActivityId(id)).map { it.toJson() })
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyBudgetApiError(decision.reason.name.lowercase()))
        }
    }

    delete("/api/hierarchy/reservations/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@delete
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_reservation_cancel")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@delete
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@delete
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@delete
        }
        val scopedReservation = budgets.reservation(ReservationId(id))
        if (!call.scopeAllows(operations, operation) { scopedReservation == null || it.allowsActivity(scopedReservation.activityId) }) return@delete
        when (val decision = budgets.cancelReservation(ReservationId(id))) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, HierarchyBudgetApiError("cancelled"))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyBudgetApiError(decision.reason.name.lowercase()))
        }
    }

    post("/api/hierarchy/reservations/{id}/settle") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_reservation_settle")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@post
        }
        val scopedReservation = budgets.reservation(ReservationId(id))
        if (!call.scopeAllows(operations, operation) { scopedReservation == null || it.allowsActivity(scopedReservation.activityId) }) return@post
        val body = runCatching { call.receive<HierarchySettleReservationRequest>() }.getOrNull()
        if (body == null || body.actualMinor < 0 || body.currency.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid body"))
            return@post
        }
        when (val decision = budgets.settle(ReservationId(id), Money(body.actualMinor, body.currency))) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, HierarchyBudgetApiError("settled"))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyBudgetApiError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/activities/{id}/costs") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_activity_costs")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@get
        }
        call.respond(HttpStatusCode.OK, budgets.costsOf(ActivityId(id)).map { it.toJson() })
    }

    // Order / Task 単位の消費額の集計 (2026-12-19 確定: 上限は Activity のみ、Order / Task は集計が可能)。
    get("/api/hierarchy/orders/{id}/costs") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_order_costs")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsOrderRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@get
        }
        if (orders != null && orders.get(OrderId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyBudgetApiError("order not found"))
            return@get
        }
        val executor = net.kigawa.kivra.core.hierarchy.EntityRef.Order(OrderId(id))
        val entries = budgets.costsOfExecutor(executor)
        call.respond(
            HttpStatusCode.OK,
            HierarchyExecutorCostsJson(
                executorKind = executor.kindName(),
                executorId = id,
                totals = sumCostsByCurrency(entries).map { HierarchyCostTotalJson(it.currency, it.amountMinor, it.entries) },
                costs = entries.map { it.toJson() },
            ),
        )
    }

    get("/api/hierarchy/tasks/{id}/costs") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_task_costs")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsTaskRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@get
        }
        if (tasks != null && tasks.get(TaskId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyBudgetApiError("task not found"))
            return@get
        }
        val executor = net.kigawa.kivra.core.hierarchy.EntityRef.Task(TaskId(id))
        val entries = budgets.costsOfExecutor(executor)
        call.respond(
            HttpStatusCode.OK,
            HierarchyExecutorCostsJson(
                executorKind = executor.kindName(),
                executorId = id,
                totals = sumCostsByCurrency(entries).map { HierarchyCostTotalJson(it.currency, it.amountMinor, it.entries) },
                costs = entries.map { it.toJson() },
            ),
        )
    }

    get("/api/hierarchy/activities/{id}/budget-requests") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_activity_budget_requests")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@get
        }
        call.respond(HttpStatusCode.OK, budgets.requestsOf(ActivityId(id)).map { it.toJson() })
    }

    post("/api/hierarchy/activities/{id}/budget-requests") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_activity_budget_request_create")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        if (!call.scopeAllows(operations, operation) { it.allowsActivityRaw(call.pathParam("id")) }) return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@post
        }
        val body = runCatching { call.receive<HierarchyCreateBudgetRequestRequest>() }.getOrNull()
        if (body == null || !HIERARCHY_ID_SHAPE.matches(body.budgetId) || body.amountMinor < 0 ||
            body.currency.isBlank() || body.reason.isBlank()
        ) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid body"))
            return@post
        }
        when (val decision = budgets.requestIncrease(ActivityId(id), BudgetId(body.budgetId), Money(body.amountMinor, body.currency), body.reason)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, budgets.requestsOf(ActivityId(id)).map { it.toJson() })
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyBudgetApiError(decision.reason.name.lowercase()))
        }
    }

    post("/api/hierarchy/budget-requests/{id}/decide") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyBudgetApiError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_budget_request_decide")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyBudgetApiError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid id"))
            return@post
        }
        val scopedBudgetRequest = budgets.request(BudgetRequestId(id))
        if (!call.scopeAllows(operations, operation) { scopedBudgetRequest == null || it.allowsActivity(scopedBudgetRequest.activityId) }) return@post
        val body = runCatching { call.receive<HierarchyDecideBudgetRequestRequest>() }.getOrNull()
        if (body == null || !HIERARCHY_ID_SHAPE.matches(body.approverId)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyBudgetApiError("invalid body"))
            return@post
        }
        // 通常モードでは承認者 (親 Activity / Root 自身) も選択中 User Activity の配下に限る。
        // 範囲外の承認者を名乗って自分の予算増額を承認することを防ぐ。特権モードだけが上書きできる。
        if (operation.mode == OperationMode.NORMAL &&
            !call.scopeAllows(operations, operation) { it.allowsActivity(ActivityId(body.approverId)) }
        ) return@post
        when (val decision = budgets.decideIncrease(BudgetRequestId(id), ActivityId(body.approverId), body.approved, privileged = operation.mode == OperationMode.PRIVILEGED)) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, HierarchyBudgetApiError("decided"))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyBudgetApiError(decision.reason.name.lowercase()))
        }
    }
}
