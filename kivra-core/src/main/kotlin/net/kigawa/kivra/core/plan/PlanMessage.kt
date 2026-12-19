package net.kigawa.kivra.core.plan

import java.time.Instant

/**
 * Plan 内の議論 (Discussion) のメッセージ (全体設計仕様 2026-12-15 §11, §18 永続化構造案の `plan_messages`)。
 *
 * 送受信の主体は Planner であり、Activity ではない。同じ Plan 内の Planner 間だけが届く
 * (§11 の「Planner → 同一 Plan 内の Planner (案)」を採用)。Plan への参加は Activity 間の
 * 通信境界を変えない (§12) ので、hierarchy Message (受信先は Activity / Order / Task) とは別物とする。
 * Message で提案された内容は、[PlanRevision] にならない限り正式な計画変更ではない (§8)。
 */
@JvmInline value class PlanMessageId(val value: String) {
    init { require(value.isNotBlank()) { "plan message id must not be blank" } }
}

data class PlanMessage(
    val id: PlanMessageId,
    val planId: PlanId,
    val senderPlannerId: PlannerId,
    /** null はその Plan の Planner 全員への共有。Discussion は基本全員に見える。 */
    val recipientPlannerId: PlannerId?,
    val content: String,
    val createdAt: Instant,
) {
    init {
        require(content.isNotBlank()) { "plan message content must not be blank" }
        require(content.length <= MAX_PLAN_MESSAGE_LENGTH) {
            "plan message content must be at most $MAX_PLAN_MESSAGE_LENGTH characters"
        }
    }
}

const val MAX_PLAN_MESSAGE_LENGTH: Int = 4000

/**
 * 議論に参加できる Planner の状態 (docs/design/21 §2.3)。SUSPENDED は待機だが発言はできる。
 * 提案 (Revision) とは別で、[canAuthorRevision] より広い。LEFT / REMOVED は履歴のみ。
 */
fun canSpeakInDiscussion(status: PlannerStatus): Boolean =
    isActivePlanner(status) || status == PlannerStatus.SUSPENDED

/** 議論に書き込める Plan の状態。確定以降 (FINALIZED とその後) は読み取りだけ。SUSPENDED 中も議論できる。 */
fun canDiscuss(status: PlanStatus): Boolean =
    status == PlanStatus.INVITING || status == PlanStatus.PLANNING ||
        status == PlanStatus.REVIEWING || status == PlanStatus.SUSPENDED
