package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.delete
import kotlinx.serialization.SerialName
import net.kigawa.kivra.db.InvalidOrderAssignment
import net.kigawa.kivra.db.OrderAssignment
import io.ktor.server.routing.post
import java.time.ZoneOffset
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import net.kigawa.kivra.auth.OperatorAuth
import net.kigawa.kivra.auth.OperatorAuthenticator
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.PermissionMode
import net.kigawa.kivra.auth.PermissionService
import net.kigawa.kivra.auth.RolesDefault
import net.kigawa.kivra.core.autopilot.OrderActor
import net.kigawa.kivra.core.autopilot.OrderState
import net.kigawa.kivra.core.chat.ChatActionCode
import net.kigawa.kivra.core.chat.ChatActionState
import net.kigawa.kivra.core.chat.ChatResultCode
import net.kigawa.kivra.core.chat.ChatTargetKind
import net.kigawa.kivra.core.chat.MEMBER_ABSENT
import net.kigawa.kivra.core.chat.MEMBER_PRESENT
import net.kigawa.kivra.core.autopilot.StopRequestReason
import net.kigawa.kivra.db.AbandonResult
import net.kigawa.kivra.db.ChildCreateResult
import net.kigawa.kivra.db.ChildLimits
import net.kigawa.kivra.db.DEFAULT_CYCLE_BUDGET_JPY
import net.kigawa.kivra.db.ChildProposalState
import net.kigawa.kivra.db.ChildRefusal
import net.kigawa.kivra.db.CycleStarted
import net.kigawa.kivra.db.CreateRootResult
import net.kigawa.kivra.db.EXTEND_DAYS_LIMIT
import net.kigawa.kivra.db.ExtendInvalid
import net.kigawa.kivra.db.ExtendResult
import net.kigawa.kivra.db.OrderConflict
import net.kigawa.kivra.db.CurrentCycle
import net.kigawa.kivra.db.OrderCycle
import net.kigawa.kivra.db.OrderResult
import net.kigawa.kivra.db.ProjectChatActionRepository
import net.kigawa.kivra.db.ProjectChatActionRow
import net.kigawa.kivra.db.MemberPutResult
import net.kigawa.kivra.db.MemberRemoveResult
import net.kigawa.kivra.db.PROJECT_MEMBER_ROLES
import net.kigawa.kivra.db.ProjectMemberRepository
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.SelfDevOperatorRepository
import net.kigawa.kivra.db.SelfDevOrder
import net.kigawa.kivra.db.SelfDevOrderRepository
import net.kigawa.kivra.db.SelfDevOrderStopRequest
import net.kigawa.kivra.db.SplitProposal
import net.kigawa.kivra.db.SplitProposalMark
import net.kigawa.kivra.db.StopEnd
import net.kigawa.kivra.db.TaskTransition
import net.kigawa.kivra.selfdev.AutopilotSettings
import net.kigawa.kivra.selfdev.OrderSettings
import net.kigawa.kivra.selfdev.stopCycleGoalOf
import org.slf4j.LoggerFactory

/*
 * The self-development orders' API (ADR 0015 stage 1, Issue #273). Authentication is the operator's, as for the autopilot routes
 * ([OperatorAuthenticator]: the OIDC token with the required role, and an agent token is refused).
 *
 * Two kinds of caller are told apart by [PermissionGuard] (ADR 0020, PR 3a): the AI and every other operator (a human). With the roles off
 * (the default) the guard applies today's rules: the AI principal (`KIVRA_SELFDEV_AI_PRINCIPAL`) may read and request a stop, and nothing
 * else (ADR 0015 section 4.6), and the root approver (`KIVRA_SELFDEV_ROOT_APPROVER`) is the only one who approves, rejects a stop or sees
 * the list of pending requests. With the roles on, the role table decides. For the root's stop
 * the approver is never the requester (the repository and the schema check it); a child's stop is the parent's decision, so the root
 * approver may decide a child's stop it requested itself (ADR 0015 section 4.2 (a)).
 *
 * Everything answers 503 while the feature is off. Errors use fixed text, and a refusal names its fixed code (an enum name); no request
 * value is echoed. A title, a policy, and a request's text are returned only by the detail view, and never logged.
 */
class SelfDevOrderRouteDeps(
    val operators: OperatorAuthenticator,
    val autopilot: AutopilotSettings,
    val orderSettings: OrderSettings,
    /** The AI principal's owner key (`KIVRA_SELFDEV_AI_PRINCIPAL`), or null when it is not configured. Read whatever the order switch says. */
    val aiPrincipal: String?,
    /** `owner/repo` of the target. Stored with the order at creation (fixed). */
    val targetRepo: String?,
    val orders: SelfDevOrderRepository,
    val operations: SelfDevOperatorRepository,
    /** The projects a new root order may be assigned to (ADR 0022). */
    val projects: ProjectRepository,
    /** The permission entrance. The default is the roles off and no store: today's rules, from [aiPrincipal] and the root approver. */
    val guard: PermissionGuard = PermissionGuard(
        PermissionService(PermissionMode.OFF, RolesDefault.OPERATOR, aiPrincipal, orderSettings.rootApprover, null),
    ),
    /** The project chat's action proposals (ADR 0023): `/api/projects/{id}/chat/actions/...`. Null: those routes answer 503. */
    val chatActions: ProjectChatActionRepository? = null,
    /**
     * The members of a project, for the confirmation of a member proposal (MEMBER_ADD, MEMBER_REMOVE; ADR 0023 追補 5). The same repository
     * calls as the members routes. Null: a member proposal fails with UNKNOWN_ACTION (nothing runs).
     */
    val members: ProjectMemberRepository? = null,
)

@Serializable
data class CreateOrderRequest(
    val title: String,
    val policy: String,
    /** The most cycles the order may run (ADR 0015 section 3.2). Absent means 1. Checked against 1..`KIVRA_SELFDEV_ORDER_MAX_CYCLES_CAP`. */
    val maxCycles: Int? = null,
    /** The project the root order belongs to (ADR 0022). Required on creation; a child takes its parent's. Checked by the route. */
    val projectId: String? = null,
    @SerialName("assignee_id") val assigneeId: String? = null,
)

@Serializable
data class OrderVersionRequest(val version: Long)

/**
 * An operator's extension of the root order (ADR 0015 addendum 2026-11-10, section 2.6). At least one of [addCycles] (1 to the cap) and
 * [extendDays] (1 to 14) is given.
 */
@Serializable
data class ExtendOrderRequest(val version: Long, val addCycles: Int? = null, val extendDays: Int? = null)

/**
 * An operator's abandonment of the cycle in progress (ADR 0015 addendum 2026-11-11, section 3). [reason] is 1 to 500 characters; it goes to the
 * audit payload only (cut to fit the column), and is never logged or echoed.
 */
@Serializable
data class AbandonCycleRequest(val expectedVersion: Long, val reason: String)

/** A child order (ADR 0015 section 2.7). The same title and policy rules as the root; the budget is whole yen. */
@Serializable
data class CreateChildRequest(val title: String, val policy: String, val orderBudgetJpy: Long, val idempotencyKey: String, @SerialName("assignee_id") val assigneeId: String? = null)

@Serializable
data class RequestStopRequest(val version: Long, val reasonCode: String)

@Serializable
data class ApproveStopRequest(val digest: String)

@Serializable
data class OrderSummaryResponse(
    val orderId: String,
    val parentOrderId: String?,
    val depth: Int,
    val state: String,
    val stateReason: String?,
    val cyclesStarted: Int,
    val maxCycles: Int,
    val currentGoalId: String?,
    val consecutiveFailedCycles: Int,
    val expiresAt: String,
    val version: Long,
    val createdAt: String,
    val updatedAt: String,
    val orderBudgetJpy: Long,
    val allocatedJpy: Long,
    val childCount: Int,
    val spentJpy: Long,
    val cycleBudgetJpy: Long,
    /** orderBudgetJpy - spentJpy. */
    val remainingJpy: Long,
    /** Optional project grouping (V42). Null means unassigned. */
    val projectId: String?,
    val assigneeId: String? = null,
    val assignedAt: String? = null,
)

@Serializable
data class OrderDetailResponse(
    val order: OrderSummaryResponse,
    val title: String,
    val policy: String,
    val pendingStopRequest: StopRequestResponse?,
    /** The cycle in progress read from its Task (added 2026-11-11), or null when the order has none (`currentGoalId` is null). */
    val currentCycle: CurrentCycleResponse? = null,
)

/** The state of the cycle in progress. [taskMissing] is true when no Task has the ID in `currentGoalId` (an old goal); then both state fields are null. */
@Serializable
data class CurrentCycleResponse(val taskId: String, val taskState: String?, val taskReason: String?, val taskMissing: Boolean)

@Serializable
data class StopRequestResponse(
    val requestId: String,
    val orderId: String,
    val requesterKind: String,
    val reasonCode: String,
    val state: String,
    val orderVersion: Long,
    /** Shown to the root approver only: the value the approval must echo. */
    val digest: String?,
    val expiresAt: String,
    val createdAt: String,
    /** True when the request stops the root; false for a child, which its direct parent (the root approver) decides. */
    val targetIsRoot: Boolean,
    /** The project of the order the request is for (ADR 0022). Null when it has none. */
    val projectId: String? = null,
)

@Serializable
data class CycleResponse(val cycleNo: Int, val goalId: String, val goalState: String, val stateReason: String?, val createdAt: String)

/**
 * A child order the Planner proposed (V60, ADR 0015 addendum 2026-11-22 PR2). [title] and [instruction] are the Planner's output: data, shown to
 * the operator and never executed. [createdChildOrderId] is set once the proposal is APPROVED.
 */
@Serializable
data class SplitProposalResponse(
    val proposalId: String,
    val planId: String,
    val ordinal: Int,
    val title: String,
    val instruction: String,
    val maxCycles: Int,
    val state: String,
    val createdAt: String,
    val createdChildOrderId: String?,
)

@Serializable
data class CycleStartedResponse(val orderId: String, val goalId: String, val cycleNo: Int, val version: Long)

@Serializable
private data class OrderError(val error: String, val code: String? = null, val orderId: String? = null)

/** Who is calling: the owner key and its access (looked up once). */
private class OrderCaller(val principal: String, val access: GuardAccess) {
    val kind: OrderActor get() = if (access.isAi) OrderActor.AI else OrderActor.HUMAN
}

private val strictJson = Json { ignoreUnknownKeys = false }
private val ORDER_ID_SHAPE = Regex("[0-9A-Z]{26}")
private val DIGEST_SHAPE = Regex("[0-9a-f]{64}")
private const val LIST_LIMIT = 50
/** A root order's title: 1 to this many code points, shared by the REST routes and `/mcp` (`kivra_order_create`). */
internal const val MAX_TITLE_CODE_POINTS = 200
/** An order's policy (V58, ADR 0023 追補 7): the limit of the Task body it becomes. Shared by the REST routes and the chat's child order. */
internal const val MAX_POLICY_CODE_POINTS = 8_000
private const val MAX_CHILD_KEY_CODE_POINTS = 128
/** The largest value of DECIMAL(12,0), the budget columns' type. */
private const val MAX_BUDGET_JPY = 999_999_999_999L

/** GET the orders of a project: the old route (its `projectId` query) or the alias (the path's project). */
private suspend fun listOrders(deps: SelfDevOrderRouteDeps, call: ApplicationCall) {
    val caller = deps.caller(call) ?: return
    if (!deps.requireEnabled(call)) return
    val pinned = call.pathProjectId()
    if (pinned != null && !deps.projects.projectExistsForPath(pinned)) return call.respond(HttpStatusCode.NotFound, OrderError(PROJECT_NOT_FOUND))
    if (!deps.permit(call, caller, Permission.READ, "order.list")) return
    // The alias answers 404 for a project the caller may not read, as for an unknown one (ADR 0022 PR-D3). READ is held by every project role.
    val scope = deps.guard.readScope(caller.access)
    if (pinned != null && !scope.sees(pinned)) return call.respond(HttpStatusCode.NotFound, OrderError(PROJECT_NOT_FOUND))
    val project = when (val s = listScopeOf(pinned, call.request.queryParameters["projectId"])) {
        is ListScope.Refused -> return call.respond(s.status, OrderError(s.error))
        is ListScope.Filtered -> scope.narrow(s.filter)
    }
    val assigneeId = call.request.queryParameters["assignee_id"]
    val unassignedRaw = call.request.queryParameters["unassigned"]
    if ((assigneeId != null && !ORDER_ID_SHAPE.matches(assigneeId)) ||
        (unassignedRaw != null && unassignedRaw !in setOf("true", "false")) || (assigneeId != null && unassignedRaw == "true")) {
        return call.respond(HttpStatusCode.BadRequest, OrderError(INVALID_BODY))
    }
    val rows = deps.orders.list(LIST_LIMIT, project, assigneeId, unassignedRaw == "true")
    deps.guard.recordReadShadow(caller.access, rows.map { it.projectId }, "order.list")
    call.respond(rows.map { it.summary() })
}

/** POST a root order: the old route (the body's projectId) or the alias (the path's project; a body projectId must match). */
private suspend fun createOrder(deps: SelfDevOrderRouteDeps, call: ApplicationCall) {
    val pinned = call.pathProjectId()
    val caller = deps.caller(call) ?: return
    if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return
    if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.create")) return
    val request = decodeOr<CreateOrderRequest>(call) ?: return
    val fields = when (val check = checkRootOrderFields(request.title, request.policy, request.maxCycles ?: 1, deps.orderSettings.maxCyclesCap)) {
        is RootOrderCheck.Valid -> check.fields
        is RootOrderCheck.Invalid -> return call.respond(HttpStatusCode.BadRequest, check.field.restError())
    }
    val title = fields.title
    val policy = fields.policy
    val maxCycles = fields.maxCycles
    val repo = deps.targetRepo ?: return call.respond(HttpStatusCode.ServiceUnavailable, OrderError(ORDERS_DISABLED))
    // The alias (ADR 0022 PR-E) takes the path's project; the body's projectId, when given, must be the same.
    val projectId = when (val scope = pinned?.let { deps.projects.scopeOfPath(it, request.projectId) } ?: deps.projects.scopeOf(request.projectId)) {
        is ProjectScope.Refused -> return call.respond(scope.status, OrderError(scope.error))
        is ProjectScope.Assigned -> scope.projectId
    }
    if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.create", projectId = projectId)) return
    if (request.assigneeId != null && !deps.permit(call, caller, Permission.ORDER_ASSIGN, "order.create.assign", projectId = projectId)) return
    val created = try {
        deps.orders.assignments.atomic {
            val result = deps.orders.createRoot(caller.principal, title, policy, repo, maxCycles, projectId) as CreateRootResult.Created
            request.assigneeId?.let { deps.orders.assignments.assign(result.order.orderId, it, operatorTag(caller.principal), deps.orders.workerIdOf(caller.principal)) }
            result
        }
    } catch (e: InvalidOrderAssignment) { return call.respondAssignmentError(e) }
    operatorLog.info("order operator action: action=ORDER_CREATED actor={} orderId={} result=ACTIVE", operatorTag(caller.principal), created.order.orderId)
    call.respond(HttpStatusCode.Created, deps.orders.get(created.order.orderId)!!.summary())
}

/** GET the pending stop requests of a project: the old route or the alias (the path's project). */
private suspend fun listApprovals(deps: SelfDevOrderRouteDeps, call: ApplicationCall) {
    val caller = deps.caller(call) ?: return
    if (!deps.requireEnabled(call)) return
    val pinned = call.pathProjectId()
    if (pinned != null && !deps.projects.projectExistsForPath(pinned)) return call.respond(HttpStatusCode.NotFound, OrderError(PROJECT_NOT_FOUND))
    // The alias answers 404 for a project the caller may not read (ADR 0022 PR-D3). The approver's role in the project is still checked after it.
    val scope = deps.guard.readScope(caller.access)
    if (pinned != null && !scope.sees(pinned)) return call.respond(HttpStatusCode.NotFound, OrderError(PROJECT_NOT_FOUND))
    if (!deps.permit(call, caller, Permission.STOP_DECIDE, "order.stop.list", projectId = pinned)) return
    val state = call.request.queryParameters["state"]
    if (state != "PENDING") return call.respond(HttpStatusCode.BadRequest, OrderError(STATE_INVALID))
    // The rows are those of the projects where the caller's role holds STOP_DECIDE (ADR 0022 PR-D3). The old route has no project role
    // check of its own, so this keeps an OPERATOR member of a project from seeing its stop requests.
    val rowScope = deps.guard.readScope(caller.access, Permission.STOP_DECIDE)
    val project = when (val s = listScopeOf(pinned, call.request.queryParameters["projectId"])) {
        is ListScope.Refused -> return call.respond(s.status, OrderError(s.error))
        is ListScope.Filtered -> rowScope.narrow(s.filter)
    }
    val rows = deps.orders.pendingStopRequests(LIST_LIMIT, project)
    deps.guard.recordReadShadow(caller.access, rows.map { it.projectId }, "order.stop.list", permission = Permission.STOP_DECIDE)
    call.respond(rows.map { it.response(true) })
}

private const val MAX_ABANDON_REASON_CODE_POINTS = 500
private const val ORDERS_DISABLED = "self-development orders are disabled"
private const val INVALID_BODY = "invalid request body"
private const val TITLE_INVALID = "title must be 1-200 characters without control characters"
private const val POLICY_INVALID = "policy must be 1-8000 characters, and may contain line breaks but no other control characters"
private const val ORDER_NOT_FOUND = "order not found"
private const val REQUEST_NOT_FOUND = "stop request not found"
private const val FORBIDDEN = "forbidden"
private const val STALE = "the order changed; reload and try again"
private const val REASON_INVALID = "reasonCode is not one of the fixed codes"
private const val DIGEST_INVALID = "digest must be 64 lowercase hex characters"
private const val STATE_INVALID = "state must be PENDING"
private const val CHILDREN_DISABLED = "child orders are disabled"
private const val CHILDREN_DISABLED_TEXT = CHILDREN_DISABLED
private const val CHILD_FIELDS_INVALID = "title and policy as for an order, and idempotencyKey 1-128 characters without control characters"
private const val MAX_CYCLES_INVALID = "maxCycles must be a whole number from 1 to the configured cap"
private const val MAX_CYCLES_INVALID_CODE = "MAX_CYCLES_INVALID"
private const val BUDGET_INVALID = "orderBudgetJpy must be a whole number of yen from 1 to 999999999999"
private const val BUDGET_BELOW_CYCLE = "orderBudgetJpy must be at least the cycle budget of 1000 yen"
private const val PARENT_NOT_ACTIVE = "the parent order is not active; a child needs an active parent"
private const val KEY_CONFLICT = "idempotency key was already used with a different request"
private const val PROPOSAL_NOT_FOUND = "split proposal not found"
private const val PROPOSAL_STATE_INVALID = "state must be one of PROPOSED, APPROVED, REJECTED, EXPIRED"
private const val PROPOSAL_STATE_CHANGED = "the proposal changed while its child was made; the child is in the operator log"
private const val SPLIT_PROPOSAL_STATE_CHANGED = "SPLIT_PROPOSAL_STATE_CHANGED"

private val operatorLog = LoggerFactory.getLogger("net.kigawa.kivra.selfdev.order.operator")

internal fun Route.configureSelfDevOrderRoutes(deps: SelfDevOrderRouteDeps) {

    // The old list keeps its answer and announces the alias (ADR 0022 PR-E). The old creation is retired (PR-G): 410 with the alias in Link.
    // It still checks the caller and the write permission first, so the answers to a caller without them do not change.
    get("/api/selfdev/orders") {
        call.deprecatedBy("/api/projects/{projectId}/orders", call.request.queryParameters["projectId"])
        listOrders(deps, call)
    }
    post("/api/selfdev/orders") {
        val caller = deps.caller(call) ?: return@post
        if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.create")) return@post
        call.retiredBy("/api/projects/{projectId}/orders")
        call.respond(HttpStatusCode.Gone, OrderError(ROUTE_RETIRED))
    }
    // The alias of the list and the creation under a project (ADR 0022 PR-E). The same handlers; the path's project is the project.
    get("/api/projects/{projectId}/orders") { listOrders(deps, call) }
    post("/api/projects/{projectId}/orders") { createOrder(deps, call) }

    put("/api/projects/{projectId}/orders/{orderId}/assignee") {
        val caller = deps.caller(call) ?: return@put
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@put
        if (!deps.permit(call, caller, Permission.ORDER_ASSIGN, "order.assign")) return@put
        val order = deps.assignmentOrder(call, caller) ?: return@put
        if (!deps.permit(call, caller, Permission.ORDER_ASSIGN, "order.assign", projectId = order.projectId)) return@put
        val body = decodeOr<AssignOrderRequest>(call) ?: return@put
        try {
            deps.orders.assignments.reassign(order.orderId, body.assigneeId, operatorTag(caller.principal), deps.orders.workerIdOf(caller.principal))
        } catch (e: InvalidOrderAssignment) { return@put call.respondAssignmentError(e) }
        call.respond(deps.orders.get(order.orderId)!!.summary())
    }
    delete("/api/projects/{projectId}/orders/{orderId}/assignee") {
        val caller = deps.caller(call) ?: return@delete
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@delete
        if (!deps.permit(call, caller, Permission.ORDER_ASSIGN, "order.unassign")) return@delete
        val order = deps.assignmentOrder(call, caller) ?: return@delete
        if (!deps.permit(call, caller, Permission.ORDER_ASSIGN, "order.unassign", projectId = order.projectId)) return@delete
        if (!call.readEmptyBody()) return@delete
        deps.orders.assignments.unassign(order.orderId, operatorTag(caller.principal))
        call.respond(deps.orders.get(order.orderId)!!.summary())
    }
    get("/api/projects/{projectId}/orders/{orderId}/assignments") {
        val caller = deps.caller(call) ?: return@get
        if (!deps.requireEnabled(call)) return@get
        if (!deps.permit(call, caller, Permission.READ, "order.assignments")) return@get
        val order = deps.assignmentOrder(call, caller) ?: return@get
        call.respond(deps.orders.assignments.listForOrder(order.orderId).map { it.response() })
    }

    get("/api/selfdev/orders/{id}") {
        val caller = deps.caller(call) ?: return@get
        if (!deps.requireEnabled(call)) return@get
        if (!deps.permit(call, caller, Permission.READ, "order.detail")) return@get
        val order = orderIdOf(call)?.let { deps.orders.get(it) }
        // An order of a project the caller may not read is the same 404 as a missing one (ADR 0022 PR-D3).
        if (order != null) deps.guard.recordReadShadow(caller.access, listOf(order.projectId), "order.detail")
        if (order == null || !deps.guard.readScope(caller.access).sees(order.projectId)) {
            return@get call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        }
        val pending = deps.orders.pendingStopRequestOf(order.orderId)
        // The title and the policy are the operators' text: returned here only, to every operator.
        call.respond(
            OrderDetailResponse(
                order = order.summary(),
                title = order.title,
                policy = order.policy,
                pendingStopRequest = pending?.response(deps.guard.can(caller.access, Permission.STOP_DECIDE))?.copy(projectId = order.projectId),
                currentCycle = deps.orders.currentCycleOf(order)?.response(),
            ),
        )
    }

    get("/api/selfdev/orders/{id}/cycles") {
        val caller = deps.caller(call) ?: return@get
        if (!deps.requireEnabled(call)) return@get
        if (!deps.permit(call, caller, Permission.READ, "order.cycles")) return@get
        val order = orderIdOf(call)?.let { deps.orders.get(it) }
        // An order of a project the caller may not read is the same 404 as a missing one (ADR 0022 PR-D3).
        if (order != null) deps.guard.recordReadShadow(caller.access, listOf(order.projectId), "order.cycles")
        if (order == null || !deps.guard.readScope(caller.access).sees(order.projectId)) {
            return@get call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        }
        call.respond(deps.orders.cyclesOf(order.orderId).map { it.response() })
    }

    post("/api/selfdev/orders/{id}/cycles") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.cycle.start")) return@post
        val orderId = orderIdOf(call)
        val version = call.readVersion() ?: return@post
        if (orderId == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        when (val r = deps.startCycleAsOperator(orderId, version, caller.principal)) {
            is OrderResult.Moved -> {
                call.respond(
                    HttpStatusCode.Created,
                    CycleStartedResponse(orderId, r.value.goalId, r.value.cycleNo, r.value.order.version),
                )
            }
            else -> call.respondOutcome(r)
        }
    }

    post("/api/selfdev/orders/{id}/children") { createChildOrder(deps, call) }
    post("/api/projects/{projectId}/orders/{id}/children") { createChildOrder(deps, call) }

    // The child order proposals of a root order (ADR 0015 addendum 2026-11-22, PR2). Reading needs READ, as the cycles do. Approving and rejecting
    // need ORDER_MANAGE: approving creates the child, and only an operator creates one (U-19). The AI principal is refused before anything is read.
    get("/api/selfdev/orders/{id}/split-proposals") {
        val caller = deps.caller(call) ?: return@get
        if (!deps.requireEnabled(call)) return@get
        if (!deps.permit(call, caller, Permission.READ, "order.split_proposals")) return@get
        val order = orderIdOf(call)?.let { deps.orders.get(it) }
        if (order != null) deps.guard.recordReadShadow(caller.access, listOf(order.projectId), "order.split_proposals")
        if (order == null || !deps.guard.readScope(caller.access).sees(order.projectId)) {
            return@get call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        }
        val state = call.request.queryParameters["state"]?.let { name ->
            ChildProposalState.entries.firstOrNull { it.name == name }
                ?: return@get call.respond(HttpStatusCode.BadRequest, OrderError(PROPOSAL_STATE_INVALID))
        }
        call.respond(deps.operations.splitProposalsOf(order.orderId, LIST_LIMIT, state).map { it.response() })
    }

    post("/api/selfdev/orders/{id}/split-proposals/{proposalId}/approve") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        val orderId = orderIdOf(call)
        if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.split_proposal.approve", projectId = deps.projectOfOrder(orderId))) return@post
        // Nothing is taken from the body: the title, the instruction and maxCycles are the proposal's (ADR 0015 addendum 2026-11-22).
        if (!call.readEmptyBody()) return@post
        val proposalId = proposalIdOf(call)
        if (orderId == null || proposalId == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(PROPOSAL_NOT_FOUND))
        when (val r = deps.approveSplitProposalAsOperator(orderId, proposalId, caller.principal)) {
            is SplitApproval.Created -> call.respond(HttpStatusCode.Created, r.order.summary())
            is SplitApproval.Replayed -> call.respond(HttpStatusCode.OK, r.order.summary())
            SplitApproval.NotFound -> call.respond(HttpStatusCode.NotFound, OrderError(PROPOSAL_NOT_FOUND))
            is SplitApproval.Refused -> call.respond(HttpStatusCode.Conflict, OrderError(r.error, r.code))
        }
    }

    post("/api/selfdev/orders/{id}/split-proposals/{proposalId}/reject") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        val orderId = orderIdOf(call)
        if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.split_proposal.reject", projectId = deps.projectOfOrder(orderId))) return@post
        if (!call.readEmptyBody()) return@post
        val proposalId = proposalIdOf(call)
        if (orderId == null || proposalId == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(PROPOSAL_NOT_FOUND))
        when (val r = deps.operations.rejectSplitProposal(orderId, proposalId)) {
            is SplitProposalMark.Moved -> {
                operatorLog.info("order operator action: action=SPLIT_PROPOSAL_REJECTED actor={} orderId={} proposalId={} result=REJECTED", operatorTag(caller.principal), orderId, proposalId)
                call.respond(r.proposal.response())
            }
            is SplitProposalMark.Same -> call.respond(r.proposal.response())
            is SplitProposalMark.Refused -> proposalRefusal(r.proposal.state).let { call.respond(HttpStatusCode.Conflict, it) }
            SplitProposalMark.NotFound -> call.respond(HttpStatusCode.NotFound, OrderError(PROPOSAL_NOT_FOUND))
        }
    }

    post("/api/selfdev/orders/{id}/pause") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.pause")) return@post
        val orderId = orderIdOf(call)
        val version = call.readVersion() ?: return@post
        if (orderId == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        when (val r = deps.pauseAsOperator(orderId, version, caller.principal)) {
            is OrderResult.Moved -> {
                call.respond(r.value.summary())
            }
            else -> call.respondOutcome(r)
        }
    }

    post("/api/selfdev/orders/{id}/resume") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.resume")) return@post
        val orderId = orderIdOf(call)
        val version = call.readVersion() ?: return@post
        if (orderId == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        when (val r = deps.resumeAsOperator(orderId, version, caller.principal)) {
            is OrderResult.Moved -> {
                call.respond(r.value.summary())
            }
            else -> call.respondOutcome(r)
        }
    }

    post("/api/selfdev/orders/{id}/extend") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        // The operator only, as for the resume: the AI principal is refused before the body is read (ADR 0015 section 4.6).
        if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.extend")) return@post
        val orderId = orderIdOf(call) ?: return@post call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        val request = decodeOr<ExtendOrderRequest>(call) ?: return@post
        val cap = deps.orderSettings.maxCyclesCap
        if (request.version < 0 || (request.addCycles == null && request.extendDays == null)) {
            return@post call.respond(HttpStatusCode.BadRequest, OrderError(INVALID_BODY))
        }
        if (request.addCycles != null && request.addCycles !in 1..cap) {
            return@post call.respond(HttpStatusCode.BadRequest, OrderError(MAX_CYCLES_INVALID, MAX_CYCLES_INVALID_CODE))
        }
        // The days are an input check (EXTEND_DAYS_LIMIT), not a limit on the lifetime: any expiry the operator sets is allowed.
        if (request.extendDays != null && request.extendDays !in 1..EXTEND_DAYS_LIMIT) {
            return@post call.respond(HttpStatusCode.BadRequest, OrderError(INVALID_BODY))
        }
        when (val r = deps.orders.extendByOperator(orderId, request.version, caller.principal, request.addCycles, request.extendDays, cap)) {
            is ExtendResult.Moved -> {
                // The log holds the IDs and the fixed codes only: no title, no policy, and not the numbers of the extension.
                operatorLog.info("order operator action: action=EXTENDED actor={} orderId={} result={}", operatorTag(caller.principal), orderId, r.order.state.name)
                call.respond(r.order.summary())
            }
            ExtendResult.NotFound -> call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
            ExtendResult.StaleVersion -> call.respond(HttpStatusCode.Conflict, OrderError(STALE))
            is ExtendResult.Refused -> call.respond(HttpStatusCode.Conflict, OrderError(refusedText(r.reason), r.reason.name))
            is ExtendResult.Invalid -> when (r.reason) {
                ExtendInvalid.MAX_CYCLES_OVER_CAP -> call.respond(HttpStatusCode.BadRequest, OrderError(MAX_CYCLES_INVALID, MAX_CYCLES_INVALID_CODE))
            }
        }
    }

    post("/api/selfdev/orders/{id}/cycles/abandon") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        // The operator only, as for the extension: the AI principal is refused before the body is read (ADR 0015 section 4.6).
        if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.cycle.abandon")) return@post
        val orderId = orderIdOf(call) ?: return@post call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        val request = decodeOr<AbandonCycleRequest>(call) ?: return@post
        val reason = request.reason.trim()
        if (request.expectedVersion < 0 || reason.isEmpty() || reason.codePointCount(0, reason.length) > MAX_ABANDON_REASON_CODE_POINTS ||
            reason.any { it.isISOControl() }
        ) {
            return@post call.respond(HttpStatusCode.BadRequest, OrderError(INVALID_BODY))
        }
        when (val r = deps.abandonCycleAsOperator(orderId, request.expectedVersion, caller.principal, reason)) {
            is CycleAbandonOutcome.Moved -> call.respond(r.order.summary())
            CycleAbandonOutcome.NotFound -> call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
            CycleAbandonOutcome.Stale -> call.respond(HttpStatusCode.Conflict, OrderError(STALE))
            is CycleAbandonOutcome.Refused -> call.respond(HttpStatusCode.Conflict, OrderError(refusedText(r.reason), r.reason.name))
            is CycleAbandonOutcome.TaskStopRefused -> call.respond(HttpStatusCode.Conflict, OrderError(refusedText(OrderConflict.CYCLE_IN_PROGRESS), r.code))
        }
    }

    post("/api/selfdev/orders/{id}/stop-requests") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        val orderId = orderIdOf(call)
        if (!deps.permit(call, caller, Permission.STOP_REQUEST, "order.stop.request", projectId = deps.projectOfOrder(orderId))) return@post
        val request = decodeOr<RequestStopRequest>(call) ?: return@post
        val reason = StopRequestReason.REQUESTABLE.firstOrNull { it.name == request.reasonCode }
            ?: return@post call.respond(HttpStatusCode.BadRequest, OrderError(REASON_INVALID))
        if (request.version < 0) return@post call.respond(HttpStatusCode.BadRequest, OrderError(INVALID_BODY))
        if (orderId == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        when (val r = deps.requestStopAs(orderId, request.version, caller.principal, caller.kind, reason)) {
            is OrderResult.Moved -> {
                call.respond(HttpStatusCode.Created, r.value.response(deps.guard.can(caller.access, Permission.STOP_DECIDE)))
            }
            else -> call.respondOutcome(r)
        }
    }

    // The old route keeps its answer and announces the alias (ADR 0022 PR-E): the pending stop requests of a project.
    get("/api/selfdev/stop-requests") {
        call.deprecatedBy("/api/projects/{projectId}/approvals", call.request.queryParameters["projectId"])
        listApprovals(deps, call)
    }
    get("/api/projects/{projectId}/approvals") { listApprovals(deps, call) }

    // The project chat's action proposals (ADR 0023). Confirm runs the same operation as the REST route; dismiss only records the operator's
    // refusal. Each wrapper checks the same things as the REST route it stands for, in the same order, before anything is read.
    post("/api/projects/{projectId}/chat/actions/{actionId}/confirm") { confirmChatAction(deps, call) }
    post("/api/projects/{projectId}/chat/actions/{actionId}/dismiss") { dismissChatAction(deps, call) }

    post("/api/selfdev/stop-requests/{id}/approve") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        val requestId = requestIdOf(call)
        if (!deps.permit(call, caller, Permission.STOP_DECIDE, "order.stop.approve", projectId = deps.projectOfStopRequest(requestId))) return@post
        val body = decodeOr<ApproveStopRequest>(call) ?: return@post
        if (!DIGEST_SHAPE.matches(body.digest)) return@post call.respond(HttpStatusCode.BadRequest, OrderError(DIGEST_INVALID))
        if (requestId == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(REQUEST_NOT_FOUND))
        when (val r = deps.orders.approveStop(requestId, caller.principal, body.digest)) {
            is OrderResult.Moved -> {
                operatorLog.info("order operator action: action=STOP_APPROVED actor={} requestId={} result=STOPPED", operatorTag(caller.principal), requestId)
                // Every order of the stopped part: its cycle in progress, if any, is stopped too.
                deps.orders.subtreeOf(r.value.orderId).forEach { deps.stopCurrentGoal(it) }
                call.respond(r.value.summary())
            }
            else -> call.respondOutcome(r)
        }
    }

    post("/api/selfdev/stop-requests/{id}/reject") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        val requestId = requestIdOf(call)
        if (!deps.permit(call, caller, Permission.STOP_DECIDE, "order.stop.reject", projectId = deps.projectOfStopRequest(requestId))) return@post
        if (!call.readEmptyBody()) return@post
        if (requestId == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(REQUEST_NOT_FOUND))
        when (val r = deps.orders.endStopRequest(requestId, StopEnd.REJECTED, caller.principal, OrderActor.HUMAN)) {
            is OrderResult.Moved -> {
                operatorLog.info("order operator action: action=STOP_REJECTED actor={} requestId={} result=PAUSED", operatorTag(caller.principal), requestId)
                call.respond(r.value.summary())
            }
            else -> call.respondOutcome(r)
        }
    }

    post("/api/selfdev/stop-requests/{id}/cancel") {
        val caller = deps.caller(call) ?: return@post
        if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return@post
        // The AI may not cancel: it may only request (ADR 0015 section 4.6). Anyone else needs the stop-request permission, and is then
        // the requester, or holds the permission to decide (below).
        val requestId = requestIdOf(call)
        val project = deps.projectOfStopRequest(requestId)
        if (!deps.permit(call, caller, Permission.STOP_REQUEST, "order.stop.cancel", humanOnly = true, projectId = project)) return@post
        if (!call.readEmptyBody()) return@post
        if (requestId == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(REQUEST_NOT_FOUND))
        val request = deps.orders.stopRequest(requestId)
        if (request == null) return@post call.respond(HttpStatusCode.NotFound, OrderError(REQUEST_NOT_FOUND))
        if (request.requestedBy != caller.principal &&
            !deps.permit(call, caller, Permission.STOP_DECIDE, "order.stop.cancel.other", projectId = project)
        ) {
            return@post
        }
        when (val r = deps.orders.endStopRequest(requestId, StopEnd.CANCELLED, caller.principal, OrderActor.HUMAN)) {
            is OrderResult.Moved -> {
                operatorLog.info("order operator action: action=STOP_CANCELLED actor={} requestId={} result=PAUSED", operatorTag(caller.principal), requestId)
                call.respond(r.value.summary())
            }
            else -> call.respondOutcome(r)
        }
    }
}

/** Authenticates the caller. Responds 401 (no valid operator token) or 403 (an agent token), and returns the caller otherwise. */
private suspend fun SelfDevOrderRouteDeps.caller(call: ApplicationCall): OrderCaller? =
    when (val auth = operators.authenticate(call.request.headers)) {
        // The authenticator accepts operators only, so the caller is an operator by today's rule (legacyAdmin).
        is OperatorAuth.Authenticated -> OrderCaller(auth.principal, guard.resolve(auth.principal, legacyAdmin = true))
        OperatorAuth.Unauthenticated -> {
            call.respond(HttpStatusCode.Unauthorized, OrderError("unauthorized"))
            null
        }
        OperatorAuth.AgentRefused -> {
            call.respond(HttpStatusCode.Forbidden, OrderError(FORBIDDEN))
            null
        }
    }

/** 503 while the feature is off. Returns false after responding. */
private suspend fun SelfDevOrderRouteDeps.requireEnabled(call: ApplicationCall): Boolean {
    if (ordersEnabled()) return true
    call.respond(HttpStatusCode.ServiceUnavailable, OrderError(ORDERS_DISABLED))
    return false
}

/** The permission check. Responds 403 with the fixed body and returns false when refused. The check's order in each route is the old one. */
private suspend fun SelfDevOrderRouteDeps.permit(
    call: ApplicationCall,
    caller: OrderCaller,
    permission: Permission,
    route: String,
    humanOnly: Boolean = false,
    /** The request's project (ADR 0022 PR-D). Null: the plain check. */
    projectId: String? = null,
): Boolean {
    // Without a project this is the plain check; with one, the project check of ADR 0022 PR-D is added to it (the same answer when off).
    val result = if (projectId == null) {
        guard.check(caller.access, permission, route, humanOnly = humanOnly)
    } else {
        guard.checkInProject(caller.access, projectId, permission, route, humanOnly = humanOnly)
    }
    if (result is GuardResult.Allow) return true
    call.respond(HttpStatusCode.Forbidden, OrderError(FORBIDDEN))
    return false
}

/** The project of an order, for the project check (ADR 0022 PR-D). Read only while the project check is on; otherwise null, nothing read. */
private fun SelfDevOrderRouteDeps.projectOfOrder(orderId: String?): String? =
    if (orderId == null || !guard.projectScopeOn) null else orders.get(orderId)?.projectId

/** The project of a stop request's order, for the project check (ADR 0022 PR-D). As [projectOfOrder]. */
private fun SelfDevOrderRouteDeps.projectOfStopRequest(requestId: String?): String? =
    if (requestId == null || !guard.projectScopeOn) null else orders.projectIdOfStopRequest(requestId)

/**
 * After a stop is approved, the cycle in progress of each stopped order is stopped too: its root Task moves to STOPPED (ADR 0015 section 4.5,
 * V49). The order is already STOPPED, and the dispatcher will not submit a Run for its tasks, so a refusal here is logged as a code and
 * left for the operator.
 */
private fun SelfDevOrderRouteDeps.stopCurrentGoal(order: SelfDevOrder) {
    when (stopCycleGoalOf(order, operations)) {
        true -> operatorLog.info("order operator action: action=GOAL_STOPPED_WITH_ORDER orderId={} result=STOPPED", order.orderId)
        false -> operatorLog.warn("order operator action: action=GOAL_STOPPED_WITH_ORDER orderId={} result=REFUSED", order.orderId)
        null -> Unit
    }
}

/** The outcome of an operator's cycle abandonment, shared by the REST route and a project chat action (ADR 0023). */
internal sealed interface CycleAbandonOutcome {
    data class Moved(val order: SelfDevOrder) : CycleAbandonOutcome
    data object NotFound : CycleAbandonOutcome
    data object Stale : CycleAbandonOutcome
    data class Refused(val reason: OrderConflict) : CycleAbandonOutcome

    /** The cycle's Task could not be stopped; [code] is the Task transition's fixed reason name. */
    data class TaskStopRefused(val code: String) : CycleAbandonOutcome
}

/**
 * An operator's cycle start (ADR 0015 section 4.1). The REST route and a project chat confirmation both run it, so the checks and the audit line
 * are the same. The caller authenticated and passed the permission check.
 */
internal fun SelfDevOrderRouteDeps.startCycleAsOperator(orderId: String, expectedVersion: Long, principal: String): OrderResult<CycleStarted> {
    val result = orders.startCycle(orderId, expectedVersion, principal)
    if (result is OrderResult.Moved) {
        operatorLog.info("order operator action: action=CYCLE_STARTED actor={} orderId={} cycleNo={}", operatorTag(principal), orderId, result.value.cycleNo)
    }
    return result
}

/**
 * A stop request (ADR 0015 section 4), shared by the REST route and a project chat confirmation (ADR 0023 追補 5), so the repository call and the
 * audit line are the same. The caller authenticated and passed the permission check (STOP_REQUEST).
 */
internal fun SelfDevOrderRouteDeps.requestStopAs(
    orderId: String,
    expectedVersion: Long,
    principal: String,
    kind: OrderActor,
    reason: StopRequestReason,
): OrderResult<SelfDevOrderStopRequest> {
    val r = orders.requestStop(orderId, expectedVersion, principal, kind, reason)
    if (r is OrderResult.Moved) {
        operatorLog.info(
            "order operator action: action=STOP_REQUESTED actor={} orderId={} reason={} result=STOP_REQUESTED",
            operatorTag(principal), orderId, reason.name,
        )
    }
    return r
}

/**
 * An operator's pause (ADR 0015), shared by the REST route and the project chat's immediate tool (ADR 0023 追補 5): the same repository call and
 * the same audit line. The caller authenticated and passed the permission check (ORDER_MANAGE).
 */
internal fun SelfDevOrderRouteDeps.pauseAsOperator(orderId: String, expectedVersion: Long, principal: String): OrderResult<SelfDevOrder> {
    val r = orders.pauseByOperator(orderId, expectedVersion, principal)
    if (r is OrderResult.Moved) operatorLog.info("order operator action: action=PAUSE actor={} orderId={} result=PAUSED", operatorTag(principal), orderId)
    return r
}

/** An operator's resume, shared as [pauseAsOperator] is. */
internal fun SelfDevOrderRouteDeps.resumeAsOperator(orderId: String, expectedVersion: Long, principal: String): OrderResult<SelfDevOrder> {
    val r = orders.resumeByOperator(orderId, expectedVersion, principal)
    if (r is OrderResult.Moved) operatorLog.info("order operator action: action=RESUME actor={} orderId={} result=ACTIVE", operatorTag(principal), orderId)
    return r
}

/**
 * An operator's child order (ADR 0015 section 2.7), shared by `POST /api/selfdev/orders/{id}/children` and the chat's `order_create_child`
 * (ADR 0023 追補 6): the same repository call, the same limits from the settings (depth, children, tree, the parent's budget) and the same audit
 * line. The caller authenticated, passed ORDER_MANAGE and validated the fields. [maxCycles] is 1 for the REST route.
 */
internal fun SelfDevOrderRouteDeps.createChildAsOperator(
    parentId: String,
    title: String,
    policy: String,
    orderBudgetJpy: Long,
    idempotencyKey: String,
    principal: String,
    maxCycles: Int = 1,
    assigneeId: String? = null,
): ChildCreateResult = orders.assignments.atomic {
    val limits = ChildLimits(maxDepth = orderSettings.maxDepth, maxChildren = orderSettings.maxChildren, maxTree = orderSettings.maxTree)
    val r = orders.createChild(parentId, title, policy, orderBudgetJpy, idempotencyKey, principal, limits, maxCycles)
    if (r is ChildCreateResult.Created) {
        assigneeId?.let { orders.assignments.assign(r.order.orderId, it, operatorTag(principal), orders.workerIdOf(principal)) }
        operatorLog.info(
            "order operator action: action=CHILD_CREATED actor={} orderId={} parentOrderId={} depth={} result=ACTIVE",
            operatorTag(principal), r.order.orderId, parentId, r.order.depth,
        )
    }
    when (r) {
        is ChildCreateResult.Created -> r.copy(order = orders.get(r.order.orderId)!!)
        else -> r
    }
}

/** The outcome of an approval (PR2). [Replayed] is a child made before: an earlier approval, or a repeat after a stop between the two writes. */
internal sealed interface SplitApproval {
    data class Created(val order: SelfDevOrder) : SplitApproval
    data class Replayed(val order: SelfDevOrder) : SplitApproval
    data object NotFound : SplitApproval
    data class Refused(val error: String, val code: String?) : SplitApproval
}

/**
 * Approves a proposal (ADR 0015 addendum 2026-11-22 PR2). The child is created with the operator's principal by [createChildAsOperator], from the
 * proposal's own title, instruction and maxCycles, with the key `plan-split:{planId}:{ordinal}` and the budget the chat tool uses
 * (DEFAULT_CYCLE_BUDGET_JPY per cycle). The child is written in its own transaction; then the proposal is marked APPROVED with the child's ID, as a
 * conditional write. If the process stops between the two, a repeat finds the same key and gets the same child (Replayed), so no second child is
 * made. An APPROVED proposal returns its child, so the approval is idempotent.
 */
internal fun SelfDevOrderRouteDeps.approveSplitProposalAsOperator(orderId: String, proposalId: String, principal: String): SplitApproval {
    // The same answer as POST .../children while the children are off (KIVRA_SELFDEV_ORDER_MAX_DEPTH below 1).
    if (orderSettings.maxDepth < 1) return SplitApproval.Refused(CHILDREN_DISABLED_TEXT, "CHILDREN_DISABLED")
    val proposal = operations.splitProposal(orderId, proposalId) ?: return SplitApproval.NotFound
    when (proposal.state) {
        ChildProposalState.APPROVED -> {
            val child = proposal.createdChildOrderId?.let { orders.get(it) }
                ?: return SplitApproval.Refused(PROPOSAL_STATE_CHANGED, SPLIT_PROPOSAL_STATE_CHANGED)
            return SplitApproval.Replayed(child)
        }
        ChildProposalState.REJECTED, ChildProposalState.EXPIRED -> return proposalRefusal(proposal.state).let { SplitApproval.Refused(it.error, it.code) }
        ChildProposalState.PROPOSED -> Unit
    }
    val created = createChildAsOperator(
        parentId = orderId,
        title = proposal.title,
        policy = proposal.instruction,
        orderBudgetJpy = DEFAULT_CYCLE_BUDGET_JPY * proposal.maxCycles,
        idempotencyKey = "plan-split:${proposal.planId}:${proposal.ordinal}",
        principal = principal,
        maxCycles = proposal.maxCycles,
    )
    val child = when (created) {
        is ChildCreateResult.Created -> created.order
        is ChildCreateResult.Replayed -> created.order
        is ChildCreateResult.Refused -> return SplitApproval.Refused(refusedChildText(created.reason), created.reason.name)
        ChildCreateResult.KeyConflict -> return SplitApproval.Refused(KEY_CONFLICT, "KEY_CONFLICT")
    }
    return when (operations.markSplitProposalApproved(orderId, proposalId, child.orderId)) {
        is SplitProposalMark.Moved -> {
            operatorLog.info(
                "order operator action: action=SPLIT_PROPOSAL_APPROVED actor={} orderId={} proposalId={} childOrderId={} result=APPROVED",
                operatorTag(principal), orderId, proposalId, child.orderId,
            )
            if (created is ChildCreateResult.Created) SplitApproval.Created(child) else SplitApproval.Replayed(child)
        }
        // A concurrent approval wrote the mark first. Whether this call made the child is still what decides Created or Replayed.
        is SplitProposalMark.Same -> if (created is ChildCreateResult.Created) SplitApproval.Created(child) else SplitApproval.Replayed(child)
        // The proposal left PROPOSED while its child was made (a concurrent reject). The child exists; its ID is in the log for the operator.
        is SplitProposalMark.Refused -> {
            operatorLog.warn(
                "order operator action: action=SPLIT_PROPOSAL_APPROVED actor={} orderId={} proposalId={} childOrderId={} result=STATE_CHANGED",
                operatorTag(principal), orderId, proposalId, child.orderId,
            )
            SplitApproval.Refused(PROPOSAL_STATE_CHANGED, SPLIT_PROPOSAL_STATE_CHANGED)
        }
        SplitProposalMark.NotFound -> SplitApproval.NotFound
    }
}

/** The fixed refusal of a proposal that is not PROPOSED: its text and code (`PROPOSAL_{STATE}`). */
private fun proposalRefusal(state: ChildProposalState): OrderError = when (state) {
    ChildProposalState.APPROVED -> OrderError("the proposal was already approved", "PROPOSAL_APPROVED")
    ChildProposalState.REJECTED -> OrderError("the proposal was rejected", "PROPOSAL_REJECTED")
    ChildProposalState.EXPIRED -> OrderError("the proposal has expired: its plan was superseded or its order is no longer active", "PROPOSAL_EXPIRED")
    ChildProposalState.PROPOSED -> OrderError("the proposal is still open", "PROPOSAL_OPEN")
}

private fun SplitProposal.response() = SplitProposalResponse(
    proposalId = proposalId,
    planId = planId,
    ordinal = ordinal,
    title = title,
    instruction = instruction,
    maxCycles = maxCycles,
    state = state.name,
    createdAt = createdAt.utc(),
    createdChildOrderId = createdChildOrderId,
)

private fun proposalIdOf(call: ApplicationCall): String? = call.pathParam("proposalId")?.takeIf { ORDER_ID_SHAPE.matches(it) }

/** True while the order routes answer (the orders and the autopilot are on): the same condition as each route's 503. */
internal fun SelfDevOrderRouteDeps.ordersEnabled(): Boolean = orderSettings.enabled && autopilot.enabled && autopilot.config != null

/**
 * An operator's abandonment of the cycle in progress (ADR 0015 addendum 2026-11-11, section 3). The checks that decide before anything is written
 * (the order, the version, the state, the cycle) come first; the repository checks them again under the lock. A Task that still runs is stopped
 * first. Shared by the REST route and a project chat confirmation.
 */
internal fun SelfDevOrderRouteDeps.abandonCycleAsOperator(orderId: String, expectedVersion: Long, principal: String, reason: String): CycleAbandonOutcome {
    val order = orders.get(orderId) ?: return CycleAbandonOutcome.NotFound
    if (order.version != expectedVersion) return CycleAbandonOutcome.Stale
    when (order.state) {
        OrderState.ACTIVE, OrderState.PAUSED -> Unit
        OrderState.STOP_REQUESTED -> return CycleAbandonOutcome.Refused(OrderConflict.STOP_ALREADY_PENDING)
        OrderState.STOPPED -> return CycleAbandonOutcome.Refused(OrderConflict.TERMINAL)
    }
    val taskId = order.currentGoalId ?: return CycleAbandonOutcome.Refused(OrderConflict.NO_CYCLE_IN_PROGRESS)
    // A Task that still runs is stopped first (by stopTask, the same transition the operator's stop uses); a missing or ended one is left.
    val task = operations.task(taskId)
    if (task != null && !orders.isCycleTaskEnded(task.state.name)) {
        when (val stopped = operations.stopTask(taskId, task.version)) {
            is TaskTransition.Moved -> operatorLog.info("order operator action: action=CYCLE_TASK_STOPPED actor={} orderId={} result=STOPPED", operatorTag(principal), orderId)
            TaskTransition.NotFound, TaskTransition.StaleVersion -> return CycleAbandonOutcome.Stale
            is TaskTransition.Refused -> return CycleAbandonOutcome.TaskStopRefused(stopped.reason.name)
        }
    }
    return when (val r = orders.abandonCycle(orderId, expectedVersion, principal, reason)) {
        is AbandonResult.Moved -> {
            operatorLog.info("order operator action: action=CYCLE_ABANDONED actor={} orderId={} result={}", operatorTag(principal), orderId, r.order.state.name)
            CycleAbandonOutcome.Moved(r.order)
        }
        AbandonResult.NotFound -> CycleAbandonOutcome.NotFound
        AbandonResult.StaleVersion -> CycleAbandonOutcome.Stale
        is AbandonResult.Refused -> CycleAbandonOutcome.Refused(r.reason)
    }
}

private const val CHAT_ACTION_NOT_FOUND = "action not found"
private const val CHAT_ACTION_RESOLVED = "the action is already resolved; reload the chat"

/** The reason the chat's confirmation gives the abandonment. Fixed server text: the operator's chat text never reaches the audit. */
private const val CHAT_ABANDON_REASON = "confirmed from the project chat"

/** The answer of a resolved chat action: its state and its fixed result code. */
@Serializable
data class ChatActionResolvedResponse(val actionId: String, val state: String, val resultCode: String)

/**
 * The permission an operator needs for an action of [this] code (ADR 0023 section 4). Each code names one REST operation, and that route's
 * permission is the one it needs: the order's cycle is ORDER_MANAGE, the Task's replan is GOAL_WRITE (the same transition the MCP `kivra_task_replan` runs).
 * Exhaustive on purpose: a new code does not compile until it names its permission.
 */
internal fun ChatActionCode.permission(): Permission = when (this) {
    ChatActionCode.ORDER_START_CYCLE, ChatActionCode.ORDER_ABANDON_CYCLE -> Permission.ORDER_MANAGE
    // The stop request is the REST route's permission (STOP_REQUEST), not ORDER_MANAGE.
    ChatActionCode.ORDER_STOP_REQUEST -> Permission.STOP_REQUEST
    ChatActionCode.TASK_REPLAN, ChatActionCode.TASK_APPROVE, ChatActionCode.TASK_REJECT -> Permission.GOAL_WRITE
    // The members routes' permission (ADR 0022 PR-D2): ORDER_MANAGE.
    ChatActionCode.MEMBER_ADD, ChatActionCode.MEMBER_REMOVE -> Permission.ORDER_MANAGE
}

/** The permission a stored action needs: its code's, or ORDER_MANAGE for a code this build does not know (the chat's former check). */
internal fun permissionOfChatAction(code: String): Permission =
    ChatActionCode.entries.firstOrNull { it.name == code }?.permission() ?: Permission.ORDER_MANAGE

/** `POST .../chat/actions/{actionId}/confirm`: the operator's confirmation. Runs the REST operation of the action's code, once. */
private suspend fun confirmChatAction(deps: SelfDevOrderRouteDeps, call: ApplicationCall) {
    val caller = deps.caller(call) ?: return
    if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return
    deps.resolveChatAction(call, caller, confirm = true)
}

/** `POST .../chat/actions/{actionId}/dismiss`: the operator's refusal. Nothing runs. */
private suspend fun dismissChatAction(deps: SelfDevOrderRouteDeps, call: ApplicationCall) {
    val caller = deps.caller(call) ?: return
    if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return
    deps.resolveChatAction(call, caller, confirm = false)
}

/**
 * The shared part of a chat confirm and dismiss. The client sends nothing the server trusts but the action ID: the code, the target and the
 * expected version are the proposal's, read from the row. The project must be one the caller may read (a 404 otherwise, as the chat routes).
 * The permission is the action code's (see [permissionOfChatAction]), checked in the project's scope once the row is known. A PROPOSED row is
 * resolved once, with a fixed result code; a second answer is 409.
 */
private suspend fun SelfDevOrderRouteDeps.resolveChatAction(call: ApplicationCall, caller: OrderCaller, confirm: Boolean) {
    if (!call.readEmptyBody()) return
    val repo = chatActions ?: return call.respond(HttpStatusCode.ServiceUnavailable, OrderError(ORDERS_DISABLED))
    val projectId = call.pathParam("projectId")?.takeIf { ORDER_ID_SHAPE.matches(it) }
    val actionId = call.pathParam("actionId")?.takeIf { ORDER_ID_SHAPE.matches(it) }
    if (projectId == null || actionId == null || !guard.readScope(caller.access).sees(projectId)) {
        return call.respond(HttpStatusCode.NotFound, OrderError(CHAT_ACTION_NOT_FOUND))
    }
    val action = repo.find(projectId, actionId) ?: return call.respond(HttpStatusCode.NotFound, OrderError(CHAT_ACTION_NOT_FOUND))
    val route = if (confirm) "chat.action.confirm" else "chat.action.dismiss"
    if (!permit(call, caller, permissionOfChatAction(action.code), route, projectId = projectId)) return
    if (action.state != ChatActionState.PROPOSED.name) {
        return call.respond(HttpStatusCode.Conflict, OrderError(CHAT_ACTION_RESOLVED, "ACTION_RESOLVED"))
    }
    val code = ChatActionCode.entries.firstOrNull { it.name == action.code }
    val (state, resultCode) = when {
        !confirm -> ChatActionState.DISMISSED to ChatResultCode.OPERATOR_DISMISSED
        code == null -> ChatActionState.FAILED to ChatResultCode.UNKNOWN_ACTION
        else -> runChatAction(code, action, projectId, caller.principal)
    }
    if (!repo.resolve(actionId, state, resultCode, caller.principal)) {
        return call.respond(HttpStatusCode.Conflict, OrderError(CHAT_ACTION_RESOLVED, "ACTION_RESOLVED"))
    }
    chatLog.info(
        "project chat action: action={} actor={} actionId={} result={}",
        code?.name ?: "UNKNOWN", operatorTag(caller.principal), actionId, resultCode,
    )
    call.respond(ChatActionResolvedResponse(actionId, state.name, resultCode))
}

/**
 * Runs the REST operation of [code] for the proposal. The mapping of its outcome to a state and a fixed code is the only logic here. The target
 * must belong to this project (an order or a Task, by the code's [ChatTargetKind]); another project's row is not found, whatever the proposal says.
 */
private fun SelfDevOrderRouteDeps.runChatAction(
    code: ChatActionCode,
    action: ProjectChatActionRow,
    projectId: String,
    principal: String,
): Pair<ChatActionState, String> {
    val targetId = action.targetId ?: return ChatActionState.FAILED to ChatResultCode.UNKNOWN_ACTION
    val expected = action.expectedVersion ?: return ChatActionState.FAILED to ChatResultCode.UNKNOWN_ACTION
    when (code.targetKind) {
        ChatTargetKind.ORDER -> if (orders.get(targetId)?.projectId != projectId) {
            return ChatActionState.FAILED to ChatResultCode.ORDER_NOT_FOUND
        }
        ChatTargetKind.TASK -> if (operations.task(targetId)?.projectId != projectId) {
            return ChatActionState.FAILED to ChatResultCode.TASK_NOT_FOUND
        }
        // A member proposal has no version: its expected value is the membership when proposed. A change since then expires it unrun.
        ChatTargetKind.ASSIGNEE -> {
            val repo = chatActions ?: return ChatActionState.FAILED to ChatResultCode.UNKNOWN_ACTION
            if (repo.membership(projectId, targetId) != expected) return ChatActionState.EXPIRED to ChatResultCode.STALE_VERSION
        }
    }
    return when (code) {
        ChatActionCode.ORDER_START_CYCLE -> when (val r = startCycleAsOperator(targetId, expected, principal)) {
            is OrderResult.Moved -> ChatActionState.EXECUTED to ChatResultCode.OK
            OrderResult.NotFound -> ChatActionState.FAILED to ChatResultCode.ORDER_NOT_FOUND
            OrderResult.StaleVersion -> ChatActionState.EXPIRED to ChatResultCode.STALE_VERSION
            is OrderResult.Refused -> ChatActionState.FAILED to r.reason.name
        }
        ChatActionCode.ORDER_ABANDON_CYCLE -> when (val r = abandonCycleAsOperator(targetId, expected, principal, CHAT_ABANDON_REASON)) {
            is CycleAbandonOutcome.Moved -> ChatActionState.EXECUTED to ChatResultCode.OK
            CycleAbandonOutcome.NotFound -> ChatActionState.FAILED to ChatResultCode.ORDER_NOT_FOUND
            CycleAbandonOutcome.Stale -> ChatActionState.EXPIRED to ChatResultCode.STALE_VERSION
            is CycleAbandonOutcome.Refused -> ChatActionState.FAILED to r.reason.name
            is CycleAbandonOutcome.TaskStopRefused -> ChatActionState.FAILED to ChatResultCode.TASK_STOP_REFUSED
        }
        // The REST stop request, as the operator (the same repository call and the same reason as a human's stop request).
        ChatActionCode.ORDER_STOP_REQUEST -> when (val r = requestStopAs(targetId, expected, principal, OrderActor.HUMAN, StopRequestReason.OPERATOR_REQUEST)) {
            is OrderResult.Moved -> ChatActionState.EXECUTED to ChatResultCode.OK
            OrderResult.NotFound -> ChatActionState.FAILED to ChatResultCode.ORDER_NOT_FOUND
            OrderResult.StaleVersion -> ChatActionState.EXPIRED to ChatResultCode.STALE_VERSION
            is OrderResult.Refused -> ChatActionState.FAILED to r.reason.name
        }
        // The replan, on the Task the proposal names. Any refusal of the Task's transition is one fixed code: the operator
        // sees the Task is not in a replannable state, and nothing is retried.
        ChatActionCode.TASK_REPLAN -> when (val r = operations.replanAsOperator(targetId, expected, principal)) {
            is TaskTransition.Moved -> ChatActionState.EXECUTED to ChatResultCode.OK
            TaskTransition.NotFound -> ChatActionState.FAILED to ChatResultCode.TASK_NOT_FOUND
            TaskTransition.StaleVersion -> ChatActionState.EXPIRED to ChatResultCode.STALE_VERSION
            is TaskTransition.Refused -> ChatActionState.FAILED to ChatResultCode.TASK_NOT_REPLANNABLE
        }
        // The approval and rejection of a waiting child Task (ADR 0023 stage 2). A refused transition is one fixed code per
        // operation; nothing is retried, and the sibling proposal of the same Task is expired by the repository's resolve.
        ChatActionCode.TASK_APPROVE -> when (val r = operations.approveAsOperator(targetId, expected, principal)) {
            is TaskTransition.Moved -> ChatActionState.EXECUTED to ChatResultCode.OK
            TaskTransition.NotFound -> ChatActionState.FAILED to ChatResultCode.TASK_NOT_FOUND
            TaskTransition.StaleVersion -> ChatActionState.EXPIRED to ChatResultCode.STALE_VERSION
            is TaskTransition.Refused -> ChatActionState.FAILED to ChatResultCode.TASK_NOT_APPROVABLE
        }
        ChatActionCode.TASK_REJECT -> when (val r = operations.rejectAsOperator(targetId, expected, principal)) {
            is TaskTransition.Moved -> ChatActionState.EXECUTED to ChatResultCode.OK
            TaskTransition.NotFound -> ChatActionState.FAILED to ChatResultCode.TASK_NOT_FOUND
            TaskTransition.StaleVersion -> ChatActionState.EXPIRED to ChatResultCode.STALE_VERSION
            is TaskTransition.Refused -> ChatActionState.FAILED to ChatResultCode.TASK_NOT_REJECTABLE
        }
        // The members routes' add and removal, as the operator (ADR 0023 追補 5). The role is the row's fixed parameter, checked as the route
        // checks its body. The membership was checked above; the repository checks the last ADMIN under the project's lock.
        ChatActionCode.MEMBER_ADD -> {
            val repo = members ?: return ChatActionState.FAILED to ChatResultCode.UNKNOWN_ACTION
            val role = action.paramCode?.takeIf { it in PROJECT_MEMBER_ROLES } ?: return ChatActionState.FAILED to ChatResultCode.INVALID_ROLE
            if (expected != MEMBER_ABSENT) return ChatActionState.FAILED to ChatResultCode.UNKNOWN_ACTION
            when (repo.addAsOperator(projectId, targetId, role, principal)) {
                MemberPutResult.CREATED -> ChatActionState.EXECUTED to ChatResultCode.OK
                // A member already (added since the check): its role may have changed, but the add itself did not run as proposed.
                MemberPutResult.UPDATED, MemberPutResult.UNCHANGED -> ChatActionState.EXPIRED to ChatResultCode.STALE_VERSION
                MemberPutResult.PROJECT_NOT_FOUND -> ChatActionState.FAILED to ChatResultCode.PROJECT_NOT_FOUND
                MemberPutResult.ASSIGNEE_NOT_FOUND -> ChatActionState.FAILED to ChatResultCode.ASSIGNEE_NOT_FOUND
                MemberPutResult.LAST_ADMIN -> ChatActionState.FAILED to ChatResultCode.LAST_ADMIN
            }
        }
        ChatActionCode.MEMBER_REMOVE -> {
            val repo = members ?: return ChatActionState.FAILED to ChatResultCode.UNKNOWN_ACTION
            if (expected != MEMBER_PRESENT) return ChatActionState.FAILED to ChatResultCode.UNKNOWN_ACTION
            when (repo.removeAsOperator(projectId, targetId, principal)) {
                MemberRemoveResult.REMOVED -> ChatActionState.EXECUTED to ChatResultCode.OK
                MemberRemoveResult.NOT_MEMBER -> ChatActionState.EXPIRED to ChatResultCode.STALE_VERSION
                MemberRemoveResult.PROJECT_NOT_FOUND -> ChatActionState.FAILED to ChatResultCode.PROJECT_NOT_FOUND
                MemberRemoveResult.LAST_ADMIN -> ChatActionState.FAILED to ChatResultCode.LAST_ADMIN
            }
        }
    }
}

private val chatLog = LoggerFactory.getLogger("net.kigawa.kivra.project.chat")

private fun orderIdOf(call: ApplicationCall): String? = call.pathParam("id")?.takeIf { ORDER_ID_SHAPE.matches(it) }

private fun requestIdOf(call: ApplicationCall): String? = call.pathParam("id")?.takeIf { ORDER_ID_SHAPE.matches(it) }

/** Decodes a strict JSON body or responds 400. */
private suspend inline fun <reified T> decodeOr(call: ApplicationCall): T? {
    val text = call.receiveText()
    return try {
        strictJson.decodeFromString<T>(text)
    } catch (_: Exception) {
        call.respond(HttpStatusCode.BadRequest, OrderError(INVALID_BODY))
        null
    }
}

/** `{"version": n}`, strictly. Responds 400 and returns null when it is malformed or negative. */
private suspend fun ApplicationCall.readVersion(): Long? {
    val parsed = try {
        strictJson.decodeFromString(OrderVersionRequest.serializer(), receiveText())
    } catch (_: Exception) {
        null
    }
    if (parsed == null || parsed.version < 0) {
        respond(HttpStatusCode.BadRequest, OrderError(INVALID_BODY))
        return null
    }
    return parsed.version
}

/** Accepts an empty body or `{}`. Responds 400 and returns false otherwise. */
private suspend fun ApplicationCall.readEmptyBody(): Boolean {
    val text = receiveText()
    if (text.isBlank()) return true
    val ok = try {
        strictJson.decodeFromString(EmptyOrderBody.serializer(), text)
        true
    } catch (_: Exception) {
        false
    }
    if (!ok) respond(HttpStatusCode.BadRequest, OrderError(INVALID_BODY))
    return ok
}

@Serializable
private class EmptyOrderBody

/** A refusal or a miss: the fixed code of the refusal, and a fixed text. Never a request value. */
private suspend fun ApplicationCall.respondOutcome(outcome: OrderResult<*>) {
    when (outcome) {
        OrderResult.NotFound -> respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        OrderResult.StaleVersion -> respond(HttpStatusCode.Conflict, OrderError(STALE))
        is OrderResult.Refused -> when (outcome.reason) {
            OrderConflict.SAME_PRINCIPAL -> respond(HttpStatusCode.Forbidden, OrderError(FORBIDDEN))
            else -> respond(HttpStatusCode.Conflict, OrderError(refusedText(outcome.reason), outcome.reason.name, outcome.orderId))
        }
        is OrderResult.Moved<*> -> respond(HttpStatusCode.OK)
    }
}

internal fun refusedText(reason: OrderConflict): String = when (reason) {
    OrderConflict.STOP_ALREADY_PENDING -> "a stop request is already pending for this tree"
    OrderConflict.STOP_NOT_PENDING -> "the stop request is no longer pending"
    OrderConflict.STOP_EXPIRED -> "the stop request has expired; the order is paused"
    OrderConflict.DIGEST_MISMATCH -> "the digest does not match the stop request"
    OrderConflict.ORDER_CHANGED -> "the order changed since the stop was requested"
    OrderConflict.CYCLE_IN_PROGRESS -> "a cycle is already in progress"
    OrderConflict.CYCLE_LIMIT_REACHED -> "the cycle limit is reached; a new order is needed"
    OrderConflict.ORDER_EXPIRED -> "the order has expired"
    OrderConflict.AUTOPILOT_PAUSED -> "the autopilot is paused"
    OrderConflict.ORDER_BUDGET -> "an order on the path to the root has less budget left than one cycle needs"
    OrderConflict.ANCESTOR_NOT_ACTIVE -> "an order on the path to the root is not active; it must be resumed first"
    OrderConflict.ORDER_UNPRICED -> "an order on the path to the root has a cycle with an unconfirmed UNPRICED cost; an operator must acknowledge it"
    OrderConflict.NO_PROJECT -> "the order has no project; it must be assigned to a project before a cycle can start"
    OrderConflict.NOT_ACTIVE -> "the order is not active"
    OrderConflict.RESUME_NOT_ALLOWED -> "this order cannot be resumed; a new order is needed"
    OrderConflict.NOT_ROOT -> "only a root order can be extended"
    OrderConflict.NO_CYCLE_IN_PROGRESS -> "the order has no cycle in progress"
    OrderConflict.CYCLE_ALREADY_ENDED -> "the cycle's task has already ended; the evaluation closes it with its real outcome"
    OrderConflict.EXTENSION_DOES_NOT_LIFT -> "the extension would not lift the cycle limit and the expiry that paused the order"
    OrderConflict.ACTOR_NOT_ALLOWED -> "this caller may not make this change"
    OrderConflict.REASON_NOT_ALLOWED, OrderConflict.NO_EDGE, OrderConflict.TERMINAL -> "the state does not allow this operation"
    OrderConflict.SAME_PRINCIPAL -> FORBIDDEN
}

internal fun refusedChildText(reason: ChildRefusal): String = when (reason) {
    ChildRefusal.PARENT_NOT_ACTIVE -> PARENT_NOT_ACTIVE
    ChildRefusal.DEPTH_LIMIT -> "the tree is at its depth limit"
    ChildRefusal.CHILD_LIMIT -> "the parent is at its child limit"
    ChildRefusal.TREE_LIMIT -> "the tree is at its size limit"
    ChildRefusal.BUDGET_EXCEEDS_PARENT -> "orderBudgetJpy is more than the parent's unallocated budget"
}

private fun java.time.LocalDateTime.utc(): String = toInstant(ZoneOffset.UTC).toString()

private fun SelfDevOrder.summary() = OrderSummaryResponse(
    orderId = orderId,
    parentOrderId = parentOrderId,
    depth = depth,
    state = state.name,
    stateReason = stateReason?.name,
    cyclesStarted = cyclesStarted,
    maxCycles = maxCycles,
    currentGoalId = currentGoalId,
    consecutiveFailedCycles = consecutiveFailedCycles,
    expiresAt = expiresAt.utc(),
    version = version,
    createdAt = createdAt.utc(),
    updatedAt = updatedAt.utc(),
    orderBudgetJpy = orderBudgetJpy,
    allocatedJpy = allocatedJpy,
    childCount = childCount,
    spentJpy = spentJpy,
    cycleBudgetJpy = cycleBudgetJpy,
    remainingJpy = orderBudgetJpy - spentJpy,
    projectId = projectId,
    assigneeId = assigneeId,
    assignedAt = assignedAt?.utc(),
)

private fun SelfDevOrderStopRequest.response(approverView: Boolean) = StopRequestResponse(
    requestId = requestId,
    orderId = orderId,
    requesterKind = requesterKind.name,
    reasonCode = reasonCode.name,
    state = state.name,
    orderVersion = orderVersion,
    digest = if (approverView) digest else null,
    expiresAt = expiresAt.utc(),
    createdAt = createdAt.utc(),
    targetIsRoot = targetIsRoot,
    projectId = projectId,
)

private fun CurrentCycle.response() = CurrentCycleResponse(taskId = taskId, taskState = taskState, taskReason = taskReason, taskMissing = taskMissing)

private fun OrderCycle.response() = CycleResponse(
    cycleNo = cycleNo,
    goalId = goalId,
    goalState = goalState,
    stateReason = stateReason,
    createdAt = createdAt.utc(),
)

/** The fields of a root order, as the REST route takes them (title, policy, most cycles). Built only by [checkRootOrderFields]. */
internal class RootOrderFields(val title: String, val policy: String, val maxCycles: Int)

/** The field that failed the root order's checks, with its fixed text (the same text the REST route answers). */
internal enum class RootOrderField(val text: String) {
    TITLE(TITLE_INVALID),
    POLICY(POLICY_INVALID),
    MAX_CYCLES(MAX_CYCLES_INVALID),
}

internal sealed interface RootOrderCheck {
    class Valid(val fields: RootOrderFields) : RootOrderCheck
    class Invalid(val field: RootOrderField) : RootOrderCheck
}

/**
 * The checks of a root order's fields: the title and the policy by their rules ([validatedText], [validatedPolicy]), and the most cycles
 * in 1 to [maxCyclesCap]. The REST route and `kivra_order_create` both call it, so the limits are one set of rules. The order of the checks
 * is the REST route's: title, policy, then the cycles.
 */
internal fun checkRootOrderFields(rawTitle: String, rawPolicy: String, maxCycles: Int, maxCyclesCap: Int): RootOrderCheck {
    val title = validatedText(rawTitle, MAX_TITLE_CODE_POINTS) ?: return RootOrderCheck.Invalid(RootOrderField.TITLE)
    val policy = validatedPolicy(rawPolicy) ?: return RootOrderCheck.Invalid(RootOrderField.POLICY)
    if (maxCycles !in 1..maxCyclesCap) return RootOrderCheck.Invalid(RootOrderField.MAX_CYCLES)
    return RootOrderCheck.Valid(RootOrderFields(title, policy, maxCycles))
}

/** The REST answer of a failed field: the fixed text, and the code for the cycles (as the REST route has always answered). */
private fun RootOrderField.restError(): OrderError =
    if (this == RootOrderField.MAX_CYCLES) OrderError(text, MAX_CYCLES_INVALID_CODE) else OrderError(text)

/** Validates a policy: trimmed, 1 to 8000 code points ([MAX_POLICY_CODE_POINTS]), line breaks and tabs allowed, other control characters refused. Null when invalid. */
internal fun validatedPolicy(raw: String): String? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    if (value.codePointCount(0, value.length) > MAX_POLICY_CODE_POINTS) return null
    if (value.any { (it.isISOControl() && it != '\n' && it != '\t') || isBidiControl(it) }) return null
    return value
}

private suspend fun createChildOrder(deps: SelfDevOrderRouteDeps, call: ApplicationCall) {
    val caller = deps.caller(call) ?: return
    if (!call.requireJsonSameOrigin() || !deps.requireEnabled(call)) return
    // Only the operator creates a child (ADR 0015 U-19). The AI principal is refused before the body is read.
    if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.child.create")) return
    if (deps.orderSettings.maxDepth < 1) return call.respond(HttpStatusCode.Conflict, OrderError(CHILDREN_DISABLED, "CHILDREN_DISABLED"))
    val request = decodeOr<CreateChildRequest>(call) ?: return
    val title = validatedText(request.title, MAX_TITLE_CODE_POINTS)
    val policy = validatedPolicy(request.policy)
    val key = validatedText(request.idempotencyKey, MAX_CHILD_KEY_CODE_POINTS)
    if (title == null || policy == null || key == null) return call.respond(HttpStatusCode.BadRequest, OrderError(CHILD_FIELDS_INVALID))
    if (request.orderBudgetJpy !in 1..MAX_BUDGET_JPY) return call.respond(HttpStatusCode.BadRequest, OrderError(BUDGET_INVALID))
    // A child's cycle budget is the default (ADR 0015 section 3.2). A child whose budget is below it could never start a cycle.
    if (request.orderBudgetJpy < DEFAULT_CYCLE_BUDGET_JPY) return call.respond(HttpStatusCode.BadRequest, OrderError(BUDGET_BELOW_CYCLE))
    val parentId = orderIdOf(call) ?: return call.respond(HttpStatusCode.Conflict, OrderError(PARENT_NOT_ACTIVE, "PARENT_NOT_ACTIVE"))
    val parent = deps.orders.get(parentId)
    val pinned = call.pathProjectId()
    if (parent == null || (pinned != null && parent.projectId != pinned) || !deps.guard.readScope(caller.access).sees(parent.projectId)) {
        return call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
    }
    if (!deps.permit(call, caller, Permission.ORDER_MANAGE, "order.child.create", projectId = parent.projectId)) return
    if (request.assigneeId != null && !deps.permit(call, caller, Permission.ORDER_ASSIGN, "order.child.assign", projectId = parent.projectId)) return
    val result = try {
        deps.createChildAsOperator(parentId, title, policy, request.orderBudgetJpy, key, caller.principal, assigneeId = request.assigneeId)
    } catch (e: InvalidOrderAssignment) { return call.respondAssignmentError(e) }
    when (val r = result) {
        is ChildCreateResult.Created -> call.respond(HttpStatusCode.Created, r.order.summary())
        is ChildCreateResult.Replayed -> call.respond(HttpStatusCode.OK, r.order.summary())
        is ChildCreateResult.Refused -> call.respond(HttpStatusCode.Conflict, OrderError(refusedChildText(r.reason), r.reason.name))
        ChildCreateResult.KeyConflict -> call.respond(HttpStatusCode.Conflict, OrderError(KEY_CONFLICT, "KEY_CONFLICT"))
    }
}

@Serializable
private data class AssignOrderRequest(@SerialName("assignee_id") val assigneeId: String)

@Serializable
private data class AssignmentResponse(val assignmentId: String, val orderId: String, val assigneeId: String,
    val assignedBy: String, val assignedAt: String, val unassignedAt: String?)
private fun OrderAssignment.response() = AssignmentResponse(assignmentId, orderId, assigneeId, assignedBy, assignedAt.utc(), unassignedAt?.utc())

private suspend fun ApplicationCall.respondAssignmentError(e: InvalidOrderAssignment) {
    respond(HttpStatusCode.BadRequest, OrderError("invalid order assignment", e.code))
}

private suspend fun SelfDevOrderRouteDeps.assignmentOrder(call: ApplicationCall, caller: OrderCaller): SelfDevOrder? {
    val projectId = call.pathProjectId()
    val id = call.pathParam("orderId")?.takeIf { ORDER_ID_SHAPE.matches(it) }
    val order = id?.let { orders.get(it) }
    if (projectId == null || order == null || order.projectId != projectId || !guard.readScope(caller.access).sees(projectId)) {
        call.respond(HttpStatusCode.NotFound, OrderError(ORDER_NOT_FOUND))
        return null
    }
    guard.recordReadShadow(caller.access, listOf(projectId), "order.assignment")
    return order
}
