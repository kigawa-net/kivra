package net.kigawa.kivra.core.plan

import java.time.Instant
import net.kigawa.kivra.core.hierarchy.Refusal

/** Planner の判断の ID (docs/design/27-plan-judgement.md)。 */
@JvmInline value class PlanJudgementId(val value: String) {
    init { require(value.isNotBlank()) { "plan judgement id must not be blank" } }
}

/** Revision への判断の種類。 */
enum class JudgementVerdict { APPROVE, REJECT }

/**
 * Planner の判断 (docs/design/27-plan-judgement.md、仕様 §7.2「発言・提案・判断の履歴保持」・§8 Review)。
 *
 * Planner が Plan の Revision に対して下す賛同・反対。履歴として残し、判断を変えた場合は新しい行で残す
 * (同じ Planner の最新の行が現在の判断)。確定 (`finalize`) の条件は変えない (合意形成の方式は仕様 §20 の
 * 未確定事項。[PlanManager.judgementSummary] が確定時に参照できる集計を返す)。
 */
data class PlanJudgement(
    val id: PlanJudgementId,
    val planId: PlanId,
    val revisionId: PlanRevisionId,
    val plannerId: PlannerId,
    val verdict: JudgementVerdict,
    val comment: String,
    val createdAt: Instant,
) {
    init {
        require(comment.length <= MAX_JUDGEMENT_COMMENT_LENGTH) {
            "judgement comment must be at most $MAX_JUDGEMENT_COMMENT_LENGTH characters"
        }
    }
}

/** 判断のコメントの上限 (任意の本文)。 */
const val MAX_JUDGEMENT_COMMENT_LENGTH: Int = 2000

/** 判断の記録の結果。ID はサーバー側で採番するため、成功時だけ値を返す。 */
sealed interface PlanJudgementResult {
    data class Created(val judgement: PlanJudgement) : PlanJudgementResult
    data class Refused(val reason: Refusal) : PlanJudgementResult
}

/**
 * ある Revision への判断の集計。判断できる状態の Planner (ACTIVE / THINKING / WAITING) ごとの
 * 最新の判断で数える。離脱・解除・待機になった Planner の過去の判断は履歴には残るが集計には入らない。
 */
data class JudgementSummary(
    val revisionId: PlanRevisionId,
    val approved: List<PlannerId>,
    val rejected: List<PlannerId>,
    val pending: List<PlannerId>,
)

/**
 * 合意形成ルール (仕様 §20 の未確定事項の暫定。docs/design/29-agreement-rule.md)。
 * Plan の作成時に選び、確定 (`PlanManager.finalize`) が判断の集計と突き合わせる。作成後は変えられない。
 */
enum class PlanAgreementRule {
    /** 記録のみ (既定)。判断は記録・集計するが確定の条件にはしない (Review 済み + ACTIVE Planner 1 人以上)。 */
    RECORD_ONLY,

    /** 全会一致。判断できる状態の Planner 全員の最新の判断が APPROVE (未判断・反対が 1 人でもいれば未達)。 */
    UNANIMOUS,

    /** 多数決 (暫定: 賛同が反対を上回る。同数は不成立。未判断は数えない)。 */
    MAJORITY,
}

/**
 * 合意形成ルールを満たすか。[approved] / [rejected] / [pending] は判断できる状態の Planner ごとの
 * 最新の判断の数 ([PlanManager.judgementSummary])。[PlanAgreementRule.RECORD_ONLY] は常に満たす。
 */
fun agreementSatisfied(rule: PlanAgreementRule, approved: Int, rejected: Int, pending: Int): Boolean = when (rule) {
    PlanAgreementRule.RECORD_ONLY -> true
    PlanAgreementRule.UNANIMOUS -> rejected == 0 && pending == 0 && approved > 0
    PlanAgreementRule.MAJORITY -> approved > rejected
}
