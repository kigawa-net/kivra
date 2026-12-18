package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import net.kigawa.kivra.core.JobRef
import net.kigawa.kivra.scheduler.ScheduleTrigger
import net.kigawa.kivra.scheduler.ScheduleTriggerHandler
import net.kigawa.kivra.scheduler.ScheduleTriggerKind
import net.kigawa.kivra.scheduler.TriggerNotStartedException
import net.kigawa.kivra.scheduler.TriggerOutcome

/**
 * ai-scheduler callback entrance (design #3 section 11, Phase C5 delivery).
 *
 * ai-scheduler calls this when a registered Job fires. The job name routes to the
 * locally wired sink (orchestrator tick, hierarchy poll); unknown jobs 404 because
 * nothing is wired for them (today: the reaper has no local Reaper yet).
 *
 * Authentication is a shared secret, not member auth: ai-scheduler has no auth in
 * Phase 1, so this route checks `X-Kivra-Scheduler-Secret` against
 * `KIVRA_SCHEDULER_CALLBACK_SECRET` with a constant-time comparison. No secret
 * configured means callbacks are refused with 503 (fail-closed): an unauthenticated
 * callback must never drive execution. Deployments must keep this endpoint
 * network-limited (loopback or in-cluster), as with ai-scheduler itself.
 *
 * Delivery is at-least-once: [ScheduleTriggerHandler] dedupes on
 * `(jobId, scheduledAt)`. Outcomes map to status codes so ai-scheduler knows
 * whether to retry: accepted/duplicate/not_started are 200 (a retry is harmless),
 * held_unknown is 409 (reconcile first), rejected is 400 (never redeliver).
 */
const val SCHEDULER_CALLBACK_SECRET_HEADER = "X-Kivra-Scheduler-Secret"

data class ScheduleCallbackTarget(
    val ref: JobRef,
    val handler: ScheduleTriggerHandler,
    val defaultKind: ScheduleTriggerKind = ScheduleTriggerKind.TICK,
)

data class ScheduleCallbackDeps(
    val targets: Map<String, ScheduleCallbackTarget>,
    val secret: String?,
)

@Serializable
data class ScheduleCallbackRequest(
    val jobName: String,
    val scheduledAt: String,
    val kind: String? = null,
)

@Serializable
data class ScheduleCallbackResponse(val outcome: String)

@Serializable
private data class ScheduleCallbackError(val error: String)

internal fun Route.configureScheduleCallbackRoutes(deps: ScheduleCallbackDeps) {
    post("/api/scheduler/callback") {
        val secret = deps.secret
        if (secret.isNullOrBlank()) {
            call.respond(HttpStatusCode.ServiceUnavailable, ScheduleCallbackError("scheduler callback is not configured"))
            return@post
        }
        val presented = call.request.headers[SCHEDULER_CALLBACK_SECRET_HEADER]
        val authenticated = presented != null &&
            MessageDigest.isEqual(presented.toByteArray(Charsets.UTF_8), secret.toByteArray(Charsets.UTF_8))
        if (!authenticated) {
            call.respond(HttpStatusCode.Unauthorized, ScheduleCallbackError("unauthorized"))
            return@post
        }
        val body = runCatching { call.receive<ScheduleCallbackRequest>() }.getOrNull()
        if (body == null || body.jobName.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, ScheduleCallbackError("invalid body"))
            return@post
        }
        val target = deps.targets[body.jobName]
        if (target == null) {
            call.respond(HttpStatusCode.NotFound, ScheduleCallbackError("unknown job"))
            return@post
        }
        val at = try {
            Instant.parse(body.scheduledAt)
        } catch (_: Exception) {
            call.respond(HttpStatusCode.BadRequest, ScheduleCallbackError("invalid scheduled_at"))
            return@post
        }
        val kind = if (body.kind == null) {
            target.defaultKind
        } else {
            try {
                ScheduleTriggerKind.valueOf(body.kind)
            } catch (_: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ScheduleCallbackError("invalid kind"))
                return@post
            }
        }
        val outcome = try {
            target.handler.handle(ScheduleTrigger(target.ref, at, kind))
        } catch (e: TriggerNotStartedException) {
            call.respond(HttpStatusCode.OK, ScheduleCallbackResponse("not_started"))
            return@post
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            call.respond(HttpStatusCode.InternalServerError, ScheduleCallbackError("trigger failed"))
            return@post
        }
        when (outcome) {
            TriggerOutcome.ACCEPTED -> call.respond(HttpStatusCode.OK, ScheduleCallbackResponse("accepted"))
            TriggerOutcome.DUPLICATE -> call.respond(HttpStatusCode.OK, ScheduleCallbackResponse("duplicate"))
            TriggerOutcome.HELD_UNKNOWN -> call.respond(HttpStatusCode.Conflict, ScheduleCallbackResponse("held_unknown"))
            TriggerOutcome.REJECTED_SCHEDULE_TIME -> call.respond(HttpStatusCode.BadRequest, ScheduleCallbackResponse("rejected_schedule_time"))
        }
    }
}
