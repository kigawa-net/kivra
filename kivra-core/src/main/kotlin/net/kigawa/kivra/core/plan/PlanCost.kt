package net.kigawa.kivra.core.plan

import java.time.Instant
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.CostTotal
import net.kigawa.kivra.core.hierarchy.CostType
import net.kigawa.kivra.core.hierarchy.Money
import net.kigawa.kivra.core.hierarchy.Refusal

/**
 * Planner の計画策定費用 (docs/design/25-plan-cost.md、仕様 §6.2 Cost / §13)。
 *
 * 1 件は 1 回の記録 (LLM 呼び出しの合算など)。同じ Activity が複数の Plan に Planner として
 * 参加しても Plan ごとに帰属できるよう、記録は Plan と Planner に紐づける。
 * 実費用は記録時にその Planner の Activity の予算から消費する (hierarchy の CostEntry)。
 * 金額は通貨つきで正の整数 (0 円の記録は作らない)。
 */
data class PlannerCost(
    val id: PlanCostId,
    val planId: PlanId,
    val plannerId: PlannerId,
    /** 費用を消費する Activity (Planner の対応 Activity)。 */
    val activityId: ActivityId,
    val amount: Money,
    val costType: CostType,
    val note: String,
    val createdAt: Instant,
) {
    init {
        require(amount.amountMinor > 0) { "planner cost amount must be positive" }
        require(note.length <= MAX_PLANNER_COST_NOTE_LENGTH) {
            "planner cost note must be at most $MAX_PLANNER_COST_NOTE_LENGTH characters"
        }
    }
}

/** 備考 (何に使ったか) の上限。 */
const val MAX_PLANNER_COST_NOTE_LENGTH: Int = 500

/** 費用記録の結果。ID はサーバー側で採番するため、成功時だけ値を返す。 */
sealed interface PlanCostResult {
    data class Created(val cost: PlannerCost) : PlanCostResult
    data class Refused(val reason: Refusal) : PlanCostResult
}

/** 通貨別の合計 (records は件数)。通貨コードの昇順。 */
fun sumPlannerCosts(costs: List<PlannerCost>): List<CostTotal> =
    costs.groupBy { it.amount.currency }
        .map { (currency, rows) -> CostTotal(currency, rows.sumOf { it.amount.amountMinor }, rows.size) }
        .sortedBy { it.currency }
