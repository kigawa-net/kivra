package net.kigawa.kivra.core.hierarchy

import java.time.Instant
import java.util.UUID

/**
 * P3: Activity 階層の予算管理 (2026-12-10 決定)。
 *
 * Activity ごとに独立した Budget を持ち、子への割当は親の予算からのみ行う
 * (階層管理。親の上限突破は不可)。権限と同様に Control Plane 側で強制する
 * 設計だが、本ファイルは値と検証則のみ。予約・精算の強制 (Budget Manager)、
 * 永続化、UI は後続スライス。
 *
 * 派生値の定義 (§1、§12):
 * - 利用可能 = 上限 - 子への割当 - 予約 - 自身の直接消費。
 * - 子の消費は親の累積消費に集約するが、割当済み額との二重控除はしない
 *   (子の消費は割当の中から出る)。
 */
@JvmInline value class BudgetId(val value: String)
@JvmInline value class AllocationId(val value: String)
@JvmInline value class ReservationId(val value: String)
@JvmInline value class CostEntryId(val value: String)
@JvmInline value class BudgetRequestId(val value: String)

/** 金額。内部は最小通貨単位の整数。通貨の混在演算は拒否する。 */
data class Money(val amountMinor: Long, val currency: String = "JPY") {
    init {
        require(amountMinor >= 0) { "money must not be negative" }
        require(currency.isNotBlank()) { "currency must not be blank" }
    }
}

enum class BudgetPeriod { DAILY, WEEKLY, MONTHLY, YEARLY, LIFETIME, CUSTOM }

enum class BudgetPolicy { HARD_LIMIT, SOFT_LIMIT, REQUEST_INCREASE, DOWNGRADE_MODEL, DEFER, NOTIFY }

enum class CostType { LLM, COMPUTE, STORAGE, NETWORK, EXTERNAL_API, TOOL }

enum class BudgetRequestStatus { REQUESTED, APPROVED, REJECTED }

data class Budget(
    val id: BudgetId,
    val activityId: ActivityId,
    val limit: Money,
    val period: BudgetPeriod,
    val policy: Set<BudgetPolicy>,
    val revision: Long,
) {
    init {
        require(revision >= 0) { "revision must be >= 0" }
        require(policy.isNotEmpty()) { "policy must not be empty" }
    }
}

data class BudgetAllocation(
    val id: AllocationId,
    val parentActivityId: ActivityId,
    val childActivityId: ActivityId,
    val amount: Money,
    val period: BudgetPeriod,
)

data class BudgetReservation(
    val id: ReservationId,
    val activityId: ActivityId,
    val executor: EntityRef,
    val estimatedCost: Money,
    val expiresAt: Instant,
)

data class CostEntry(
    val id: CostEntryId,
    val activityId: ActivityId,
    val executor: EntityRef,
    val costType: CostType,
    val amount: Money,
    val createdAt: Instant,
)

data class BudgetRequest(
    val id: BudgetRequestId,
    val activityId: ActivityId,
    val budgetId: BudgetId,
    val amount: Money,
    val reason: String,
    val status: BudgetRequestStatus,
) {
    init {
        require(reason.isNotBlank()) { "reason must not be blank" }
    }
}

/** 予算の変更履歴 (§12 `budget_revisions`)。 */
data class BudgetRevision(
    val budgetId: BudgetId,
    val seq: Long,
    val summary: String,
    val at: Instant,
)

/** 予算の集計値 (S4b)。派生値は [BudgetManager.summarizeAll] が計算する。 */
data class BudgetSummary(
    val budgetId: BudgetId,
    val activityId: ActivityId,
    val period: BudgetPeriod,
    val currency: String,
    val limitMinor: Long,
    val allocatedMinor: Long,
    val reservedMinor: Long,
    val consumedMinor: Long,
    val availableMinor: Long,
)

/** 通貨別の消費額の合計 (Order / Task 単位の集計、2026-12-19)。通貨コードの昇順。 */
data class CostTotal(val currency: String, val amountMinor: Long, val entries: Int)

/**
 * コスト記録を通貨別に合計する。上限は持たない (上限は Activity の Budget のみ)。
 * Order / Task 単位の消費額の集計に使う (2026-12-19 確定)。
 */
fun sumCostsByCurrency(entries: List<CostEntry>): List<CostTotal> =
    entries.groupBy { it.amount.currency }
        .map { (currency, rows) -> CostTotal(currency, rows.sumOf { it.amount.amountMinor }, rows.size) }
        .sortedBy { it.currency }

/** 通貨の一致を強制する加算。 */
fun Money.plus(other: Money): Money {
    require(currency == other.currency) { "currency mismatch" }
    return copy(amountMinor = amountMinor + other.amountMinor)
}

/** 通貨の一致を強制する減算。不足は拒否する (fail-closed)。 */
fun Money.minusOrRefuse(other: Money): Money {
    require(currency == other.currency) { "currency mismatch" }
    require(amountMinor >= other.amountMinor) { "insufficient budget" }
    return copy(amountMinor = amountMinor - other.amountMinor)
}

/**
 * 利用可能な予算 (§1)。上限 - 子への割当 - 予約 - 自身の直接消費。
 * 子の消費は割当の中から出るため、ここでは差し引かない (§12 の二重控除禁止)。
 */
fun availableBudget(limit: Money, allocated: Money, reserved: Money, consumedSelf: Money): Money {
    val zero = Money(0, limit.currency)
    val total = allocated.plus(reserved).plus(consumedSelf)
    return if (total.amountMinor > limit.amountMinor) zero else limit.minusOrRefuse(total)
}

/** 子への割当の可否 (§3): 割当済み + 新規 <= 親の上限。 */
fun canAllocate(parentLimit: Money, parentAllocated: Money, amount: Money): Boolean {
    require(parentLimit.currency == parentAllocated.currency && parentLimit.currency == amount.currency) { "currency mismatch" }
    return parentAllocated.amountMinor + amount.amountMinor <= parentLimit.amountMinor
}

/** 新規 ID の採番。 */
fun newBudgetId(): BudgetId = BudgetId(UUID.randomUUID().toString())
fun newAllocationId(): AllocationId = AllocationId(UUID.randomUUID().toString())
fun newReservationId(): ReservationId = ReservationId(UUID.randomUUID().toString())
fun newCostEntryId(): CostEntryId = CostEntryId(UUID.randomUUID().toString())
fun newBudgetRequestId(): BudgetRequestId = BudgetRequestId(UUID.randomUUID().toString())
