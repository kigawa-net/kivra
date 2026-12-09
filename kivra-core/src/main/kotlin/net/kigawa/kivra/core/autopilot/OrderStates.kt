package net.kigawa.kivra.core.autopilot

import java.security.MessageDigest

/*
 * The order state machine (ADR 0015 sections 2.4 and 2.5, stage 1). Pure: no I/O. The repository asks [checkOrderTransition] before every
 * write, and writes only a change this file allows. The table is the rule; the database does not know it.
 *
 * Stage 1 has the root order only, so there is no effective-state walk over ancestors here (stage 2).
 */

/** The state of an order. [STOPPED] is terminal. */
enum class OrderState { ACTIVE, PAUSED, STOP_REQUESTED, STOPPED }

/** Who asks for a change. [SYSTEM] is a safety guard or a timer; [HUMAN] is an operator who is not the AI principal; [AI] is the AI principal; [AGENT] is a coding agent through the agent API (ADR 0033: it may request a stop, like the AI principal, and nothing else); [LLM] is the LLM stop approver (ADR 0021 L5). */
enum class OrderActor { HUMAN, AI, AGENT, SYSTEM, LLM }

/** Fixed reason codes (ADR 0015 sections 4.6 and 5.2). A reason is never free text. */
enum class OrderReason {
    /** ACTIVE -> PAUSED by an operator. */
    OPERATOR_PAUSED,
    /** PAUSED -> ACTIVE by an operator. */
    OPERATOR_RESUMED,
    /** ACTIVE -> PAUSED at startup after the feature is enabled (U-14). */
    STARTUP_HOLD,
    /** ACTIVE -> PAUSED when the monthly budget share is gone. */
    BUDGET_HOLD,
    /** ACTIVE -> PAUSED when the order has failed cycles in a row. */
    CYCLE_FAILURES,
    /** ACTIVE -> PAUSED when a Run of the current cycle is UNKNOWN. */
    UNKNOWN_RUN,
    /** ACTIVE -> PAUSED when the FX rate is too old to convert a cost. */
    FX_EXPIRED,
    /** ACTIVE -> PAUSED when the cycle limit is reached. An operator cannot resume it; a new order is needed (U-11). */
    LIMIT_REACHED,
    /** ACTIVE -> PAUSED when the order's lifetime is over. An operator cannot resume it (U-11). */
    EXPIRED,
    /** ACTIVE or PAUSED -> STOP_REQUESTED. */
    STOP_REQUESTED,
    /** STOP_REQUESTED -> PAUSED after a rejection, a cancellation or an expiry. Resumable by an operator. */
    STOP_NOT_APPROVED,
    /** STOP_REQUESTED -> STOPPED after the root approver's approval of the root. */
    OPERATOR_STOPPED,
    /** STOP_REQUESTED -> STOPPED after the LLM stop approver's approval (ADR 0021 L5). */
    LLM_STOPPED,
    /** STOP_REQUESTED -> STOPPED after a child's stop is decided by its direct parent (the root approver's decision, for the tree). */
    PARENT_STOPPED,
    /** ACTIVE or PAUSED -> STOPPED: a descendant of an order whose stop was approved, in the same transaction. */
    ANCESTOR_STOPPED,
}

/**
 * The reason codes of a stop. A request from a person or the AI principal carries one of [REQUESTABLE] (U-31). Free text is never accepted.
 * [CHILD_CYCLE_FAILURES] and [CHILD_BUDGET_EXHAUSTED] are the reasons of the automatic child stop only ([AUTOMATIC], ADR 0015 section 4.4
 * (2)); no request may carry them.
 */
enum class StopRequestReason {
    OPERATOR_REQUEST, RUNAWAY_SUSPECTED, BUDGET_CONCERN, SCOPE_CONCERN,
    /** A child whose cycles failed twice in a row is stopped by its parent's automatic decision (ADR 0015 section 4.4). */
    CHILD_CYCLE_FAILURES,
    /** A child whose budget is used up, with every cycle of its part final and no Run left open, is stopped by its parent (section 4.4 (2)). */
    CHILD_BUDGET_EXHAUSTED;

    companion object {
        /** The reasons of the automatic child stop only. */
        val AUTOMATIC: List<StopRequestReason> = listOf(CHILD_CYCLE_FAILURES, CHILD_BUDGET_EXHAUSTED)

        /** The codes a person or the AI principal may request a stop with: every code but the automatic ones. */
        val REQUESTABLE: List<StopRequestReason> = entries.filter { it !in AUTOMATIC }
    }
}

/** Why a transition is refused. Fixed codes. */
enum class OrderRefusal { TERMINAL, NO_EDGE, ACTOR_NOT_ALLOWED, REASON_NOT_ALLOWED, RESUME_NOT_ALLOWED }

sealed interface OrderTransitionDecision {
    data object Allowed : OrderTransitionDecision
    data class Refused(val reason: OrderRefusal) : OrderTransitionDecision
}

/** The reasons a system guard may pause an ACTIVE order with. Operators resume them; nothing resumes them by itself. */
private val SYSTEM_PAUSE_REASONS = setOf(
    OrderReason.STARTUP_HOLD,
    OrderReason.BUDGET_HOLD,
    OrderReason.CYCLE_FAILURES,
    OrderReason.UNKNOWN_RUN,
    OrderReason.FX_EXPIRED,
    OrderReason.LIMIT_REACHED,
    OrderReason.EXPIRED,
)

/** Reasons after which an operator may not resume the order: a new order is needed instead (U-11). */
private val NOT_RESUMABLE = setOf(OrderReason.LIMIT_REACHED, OrderReason.EXPIRED)

/**
 * Decides one transition. [from] is the current state, [fromReason] its state reason (used for resume), [to] the target state, [reason] the
 * fixed code, and [actor] who asks. Every pair not listed is refused.
 *
 * - ACTIVE -> PAUSED: an operator's pause, or a system guard's pause (see [SYSTEM_PAUSE_REASONS]).
 * - PAUSED -> ACTIVE: an operator's resume only, and not after a limit or an expiry unless [limitsLifted] (the extension lifted it).
 * - ACTIVE or PAUSED -> STOP_REQUESTED: a stop request, by an operator, by the AI principal or by an agent.
 * - STOP_REQUESTED -> STOPPED: the approval, by an operator only (the approver's identity is checked by the caller). The reason is
 *   OPERATOR_STOPPED for the root and PARENT_STOPPED for a child.
 * - STOP_REQUESTED -> PAUSED: a rejection, a cancellation or an expiry (STOP_NOT_APPROVED), by an operator, the system or
 *   the LLM approver. Neither the AI principal nor an agent may reject a stop.
 * - STOPPED is terminal. There is no edge from ACTIVE or PAUSED to STOPPED here for a person or the AI principal: a stop always goes through a
 *   request. The exceptions are decided by [checkSubtreeStop] (a descendant of an approved stop) and [checkAutomaticStop] (the automatic
 *   child stop and its descendants), each inside its own transaction.
 */
fun checkOrderTransition(
    from: OrderState,
    to: OrderState,
    reason: OrderReason,
    actor: OrderActor,
    fromReason: OrderReason?,
    /**
     * True when the order's cycle limit is not reached and its lifetime is not over, and an operator's extension (ADR 0015 section 2.6, addendum
     * 2026-11-10) has made that so after a LIMIT_REACHED or EXPIRED pause. Only then may the operator resume such an order. The caller checks it
     * under the order's lock. False (the default) keeps the rule that a limit or an expiry is never resumed.
     */
    limitsLifted: Boolean = false,
): OrderTransitionDecision {
    if (from == OrderState.STOPPED) return OrderTransitionDecision.Refused(OrderRefusal.TERMINAL)
    return when {
        from == OrderState.ACTIVE && to == OrderState.PAUSED -> when {
            reason == OrderReason.OPERATOR_PAUSED ->
                if (actor == OrderActor.HUMAN) allowed() else refused(OrderRefusal.ACTOR_NOT_ALLOWED)
            reason in SYSTEM_PAUSE_REASONS ->
                if (actor == OrderActor.SYSTEM) allowed() else refused(OrderRefusal.ACTOR_NOT_ALLOWED)
            else -> refused(OrderRefusal.REASON_NOT_ALLOWED)
        }
        from == OrderState.PAUSED && to == OrderState.ACTIVE -> when {
            reason != OrderReason.OPERATOR_RESUMED -> refused(OrderRefusal.REASON_NOT_ALLOWED)
            actor != OrderActor.HUMAN -> refused(OrderRefusal.ACTOR_NOT_ALLOWED)
            fromReason in NOT_RESUMABLE && !limitsLifted -> refused(OrderRefusal.RESUME_NOT_ALLOWED)
            else -> allowed()
        }
        (from == OrderState.ACTIVE || from == OrderState.PAUSED) && to == OrderState.STOP_REQUESTED -> when {
            reason != OrderReason.STOP_REQUESTED -> refused(OrderRefusal.REASON_NOT_ALLOWED)
            actor == OrderActor.SYSTEM -> refused(OrderRefusal.ACTOR_NOT_ALLOWED)
            else -> allowed()
        }
        from == OrderState.STOP_REQUESTED && to == OrderState.STOPPED -> when {
            reason == OrderReason.OPERATOR_STOPPED || reason == OrderReason.PARENT_STOPPED ->
                if (actor == OrderActor.HUMAN) allowed() else refused(OrderRefusal.ACTOR_NOT_ALLOWED)
            reason == OrderReason.LLM_STOPPED ->
                if (actor == OrderActor.LLM) allowed() else refused(OrderRefusal.ACTOR_NOT_ALLOWED)
            else -> refused(OrderRefusal.REASON_NOT_ALLOWED)
        }
        from == OrderState.STOP_REQUESTED && to == OrderState.PAUSED -> when {
            reason != OrderReason.STOP_NOT_APPROVED -> refused(OrderRefusal.REASON_NOT_ALLOWED)
            actor == OrderActor.AI || actor == OrderActor.AGENT -> refused(OrderRefusal.ACTOR_NOT_ALLOWED)
            else -> allowed()
        }
        else -> refused(OrderRefusal.NO_EDGE)
    }
}

/**
 * Decides an automatic stop by a parent order (ADR 0015 section 4.4), for the child itself (reason PARENT_STOPPED) or a descendant of it (reason
 * ANCESTOR_STOPPED), in the decision's transaction. The decider is the SYSTEM (the parent's loop); the caller has checked the parent, the
 * counts and the rule of the root. An ACTIVE or PAUSED order may stop this way; a STOP_REQUESTED one waits for its request, and STOPPED is final.
 */
fun checkAutomaticStop(from: OrderState, reason: OrderReason): OrderTransitionDecision = when {
    from == OrderState.STOPPED -> refused(OrderRefusal.TERMINAL)
    from != OrderState.ACTIVE && from != OrderState.PAUSED -> refused(OrderRefusal.NO_EDGE)
    reason != OrderReason.PARENT_STOPPED && reason != OrderReason.ANCESTOR_STOPPED -> refused(OrderRefusal.REASON_NOT_ALLOWED)
    else -> allowed()
}

/**
 * Decides the stop of a descendant of an order whose stop was approved (ADR 0015 section 4.2 (c) 2, section 2.7). It runs in the approval's
 * transaction, after the approver (the root approver, a human) has been checked. Only ACTIVE and PAUSED descendants may stop; a
 * STOP_REQUESTED one cannot exist while the tree has one pending request, and is refused here.
 */
fun checkSubtreeStop(from: OrderState, actor: OrderActor): OrderTransitionDecision = when {
    from == OrderState.STOPPED -> refused(OrderRefusal.TERMINAL)
    from != OrderState.ACTIVE && from != OrderState.PAUSED -> refused(OrderRefusal.NO_EDGE)
    actor != OrderActor.HUMAN && actor != OrderActor.LLM -> refused(OrderRefusal.ACTOR_NOT_ALLOWED)
    else -> allowed()
}

private fun allowed() = OrderTransitionDecision.Allowed
private fun refused(reason: OrderRefusal) = OrderTransitionDecision.Refused(reason)

/** The lifetime of a stop request: 24 hours from its creation (ADR 0015 section 4.2). */
const val STOP_REQUEST_TTL_HOURS = 24L

/**
 * The digest of a stop request (ADR 0015 section 4.2): SHA-256 of the canonical JSON
 * `{"action":"ORDER_STOP","target_order_id","subtree","request_id","reason_code"}`. `subtree` lists each order of the stopped part of the tree
 * (the target and its descendants) with its version, sorted by order ID. A target without children has a one-entry subtree, so its
 * canonical text is the same as before children existed. The fields are IDs and fixed codes, so no escaping is needed.
 */
fun orderStopDigest(requestId: String, targetOrderId: String, subtree: List<Pair<String, Long>>, reason: StopRequestReason): String {
    val canonical = buildString {
        append("{\"action\":\"ORDER_STOP\",\"target_order_id\":\"").append(targetOrderId).append('"')
        append(",\"subtree\":[")
        subtree.sortedBy { it.first }.forEachIndexed { i, (id, version) ->
            if (i > 0) append(',')
            append("{\"order_id\":\"").append(id).append("\",\"version\":").append(version).append('}')
        }
        append(']')
        append(",\"request_id\":\"").append(requestId).append('"')
        append(",\"reason_code\":\"").append(reason.name).append("\"}")
    }
    return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** The digest when the stopped part is the target alone (no children): the stage 1 form, with the same canonical text. */
fun orderStopDigest(requestId: String, targetOrderId: String, orderVersion: Long, reason: StopRequestReason): String =
    orderStopDigest(requestId, targetOrderId, listOf(targetOrderId to orderVersion), reason)
