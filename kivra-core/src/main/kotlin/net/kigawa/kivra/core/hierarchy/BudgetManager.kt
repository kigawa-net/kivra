package net.kigawa.kivra.core.hierarchy

import java.time.Clock
import java.time.Instant

/**
 * P3 S3: Budget の強制 (Control Plane 側)。
 *
 * - 割当は親→子のみ、親の上限以内。割当・変更・回収は親が行う。
 * - 自身の上限変更に直接の API は無い。追加は親への申請→承認の経路のみ
 *   (Root は親がいないため自己承認)。
 * - 予約はプロセス内でアトミックに行う (同一インスタンスの並行予約の二重計上を防ぐ)。
 *   複数 Pod 間の厳密な直列化は DB 制約に委ね、ここでは fail-closed の検査に留める。
 * - 予約→実行→確定→精算: 予約の期限切れは [releaseExpired] で掃除する。
 *   実費は予約の見積りと別に記録する (超過はコストとして見える化する)。
 */
class BudgetManager(
    private val activities: ActivityStore,
    private val budgets: BudgetStore,
    private val allocations: BudgetAllocationStore,
    private val reservations: BudgetReservationStore,
    private val costs: CostEntryStore,
    private val requests: BudgetRequestStore,
    private val revisions: BudgetRevisionStore,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val lock = Any()

    /** Budget の作成。Activity に存在するときだけ作り、`budgetIds` に連結する。 */
    fun createBudget(activityId: ActivityId, limit: Money, period: BudgetPeriod, policy: Set<BudgetPolicy>): Budget? {
        return try {
            val activity = activities.get(activityId) ?: return null
            if (policy.isEmpty()) return null
            val budget = Budget(newBudgetId(), activity.id, limit, period, policy, 0)
            budgets.put(budget)
            activities.put(activity.copy(budgetIds = activity.budgetIds + budget.id, revision = activity.revision + 1))
            budget
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** 読み取り系。権限の判定は呼び出し側 (REST の guard) が行う。 */
    fun forActivity(activityId: ActivityId): List<Budget> = budgets.byActivity(activityId)

    fun allocationsFrom(activityId: ActivityId): List<BudgetAllocation> = allocations.byParent(activityId)

    fun allocationsTo(activityId: ActivityId): List<BudgetAllocation> = allocations.byChild(activityId)

    fun reservationsOf(activityId: ActivityId): List<BudgetReservation> = reservations.byActivity(activityId)

    fun reservation(id: ReservationId): BudgetReservation? = reservations.get(id)

    fun costsOf(activityId: ActivityId): List<CostEntry> = costs.byActivity(activityId)

    /** Executor (Order / Task など) 単位のコスト記録 (2026-12-19 確定)。 */
    fun costsOfExecutor(executor: EntityRef): List<CostEntry> = costs.byExecutor(executor)

    /** Executor 単位の消費額の集計 (通貨別)。上限は持たない (上限は Activity の Budget のみ)。 */
    fun costTotalsOfExecutor(executor: EntityRef): List<CostTotal> = sumCostsByCurrency(costsOfExecutor(executor))

    fun requestsOf(activityId: ActivityId): List<BudgetRequest> = requests.byActivity(activityId)

    fun request(id: BudgetRequestId): BudgetRequest? = requests.get(id)

    /** 全割当の一覧 (overview 用。件数は予算数に比例する想定)。 */
    fun allAllocations(): List<BudgetAllocation> =
        activities.all().flatMap { allocations.byParent(it.id) }

    /** 予算の集計 (S4b)。Activity ごとの Budget に割当・予約・消費・利用可能を付ける。 */
    fun summarizeAll(now: Instant = clock.instant()): List<BudgetSummary> =
        budgets.let { store ->
            activities.all().flatMap { activity ->
                store.byActivity(activity.id).map { budget ->
                    val allocated = allocatedToChildren(activity.id, budget.period, budget.limit.currency)
                    val reserved = reservedActive(activity.id, budget.limit.currency, now)
                    val consumed = consumedSelf(activity.id, budget.limit.currency)
                    BudgetSummary(
                        budgetId = budget.id,
                        activityId = activity.id,
                        period = budget.period,
                        currency = budget.limit.currency,
                        limitMinor = budget.limit.amountMinor,
                        allocatedMinor = allocated.amountMinor,
                        reservedMinor = reserved.amountMinor,
                        consumedMinor = consumed.amountMinor,
                        availableMinor = availableFor(budget, activity.id, now).amountMinor,
                    )
                }
            }
        }

    /** 予約の取消 (精算せずに破棄する)。 */
    fun cancelReservation(id: ReservationId): Decision {
        return guard {
            reservations.get(id) ?: return@guard refused(Refusal.NOT_FOUND)
            synchronized(lock) {
                reservations.remove(id)
            }
            allowed()
        }
    }

    /** 子への割当。親子関係・期間一致・親の上限内を検証する。 */
    fun allocate(parentId: ActivityId, childId: ActivityId, amount: Money, period: BudgetPeriod): Decision {
        return guard {
            val parent = activities.get(parentId) ?: return@guard refused(Refusal.NOT_FOUND)
            val child = activities.get(childId) ?: return@guard refused(Refusal.NOT_FOUND)
            if (child.parentId != parent.id) return@guard refused(Refusal.NOT_PARENT_CHILD)
            val budget = budgets.byActivity(parent.id).firstOrNull { it.period == period }
                ?: return@guard refused(Refusal.NOT_FOUND)
            val allocated = allocatedToChildren(parent.id, period, budget.limit.currency)
            if (!canAllocate(budget.limit, allocated, amount)) return@guard refused(Refusal.INSUFFICIENT_BUDGET)
            allocations.put(BudgetAllocation(newAllocationId(), parent.id, child.id, amount, period))
            allowed()
        }
    }

    /** 割当の回収。親のみが行える。 */
    fun reclaim(parentId: ActivityId, childId: ActivityId, period: BudgetPeriod): Decision {
        return guard {
            val allocation = allocations.byParent(parentId)
                .firstOrNull { it.childActivityId == childId && it.period == period }
                ?: return@guard refused(Refusal.NOT_FOUND)
            if (activities.get(allocation.parentActivityId)?.id != parentId) return@guard refused(Refusal.NOT_FOUND)
            allocations.remove(allocation.id)
            allowed()
        }
    }

    /** 実行前の予約。適用される全制限 (同一通貨) を満たすときだけ予約する。 */
    fun reserve(activityId: ActivityId, executor: EntityRef, estimatedCost: Money, expiresAt: Instant): Decision {
        return guard {
            if (activities.get(activityId) == null) return@guard refused(Refusal.NOT_FOUND)
            synchronized(lock) {
                val now = clock.instant()
                for (budget in budgets.byActivity(activityId).filter { it.limit.currency == estimatedCost.currency }) {
                    val remaining = availableFor(budget, activityId, now)
                    if (remaining.amountMinor < estimatedCost.amountMinor) return@guard refused(Refusal.INSUFFICIENT_BUDGET)
                }
                reservations.put(BudgetReservation(newReservationId(), activityId, executor, estimatedCost, expiresAt))
            }
            allowed()
        }
    }

    /** 精算。予約を実費の CostEntry に変える。超過分はそのまま記録する (見える化)。 */
    fun settle(reservationId: ReservationId, actualCost: Money, at: Instant = clock.instant()): Decision {
        return guard {
            val reservation = reservations.get(reservationId) ?: return@guard refused(Refusal.NOT_FOUND)
            if (reservation.estimatedCost.currency != actualCost.currency) return@guard refused(Refusal.INVALID_MODIFICATION)
            synchronized(lock) {
                costs.put(CostEntry(newCostEntryId(), reservation.activityId, reservation.executor, CostType.LLM, actualCost, at))
                reservations.remove(reservationId)
            }
            allowed()
        }
    }

    /**
     * 予約を挟まない単発の費用記録 (計画策定費用など、事前の見積りを持たない消費)。
     * 同じ通貨の全 Budget の利用可能額が足りるときだけ記録する (足りなければ INSUFFICIENT_BUDGET)。
     * Budget が無い Activity は制限なしで記録する。費用は [CostType] と [Money] (正の額) で残す。
     */
    fun recordCost(activityId: ActivityId, executor: EntityRef, costType: CostType, amount: Money): Decision {
        return guard {
            if (activities.get(activityId) == null) return@guard refused(Refusal.NOT_FOUND)
            if (amount.amountMinor <= 0) return@guard refused(Refusal.INVALID_MODIFICATION)
            synchronized(lock) {
                val now = clock.instant()
                for (budget in budgets.byActivity(activityId).filter { it.limit.currency == amount.currency }) {
                    val remaining = availableFor(budget, activityId, now)
                    if (remaining.amountMinor < amount.amountMinor) return@guard refused(Refusal.INSUFFICIENT_BUDGET)
                }
                costs.put(CostEntry(newCostEntryId(), activityId, executor, costType, amount, now))
            }
            allowed()
        }
    }

    /** 期限切れ予約の掃除。消した件数を返す。 */
    fun releaseExpired(now: Instant = clock.instant()): Int {
        synchronized(lock) {
            val expired = reservations.all().filter { !it.expiresAt.isAfter(now) }
            expired.forEach { reservations.remove(it.id) }
            return expired.size
        }
    }

    /** 追加予算の申請。対象 Budget を指定する。 */
    fun requestIncrease(activityId: ActivityId, budgetId: BudgetId, amount: Money, reason: String): Decision {
        return guard {
            val activity = activities.get(activityId) ?: return@guard refused(Refusal.NOT_FOUND)
            val budget = budgets.get(budgetId) ?: return@guard refused(Refusal.NOT_FOUND)
            if (budget.activityId != activity.id) return@guard refused(Refusal.NOT_PARENT_CHILD)
            if (budget.limit.currency != amount.currency) return@guard refused(Refusal.INVALID_MODIFICATION)
            requests.put(BudgetRequest(newBudgetRequestId(), activity.id, budget.id, amount, reason, BudgetRequestStatus.REQUESTED))
            allowed()
        }
    }

    /** 申請の決定。承認者は親 (Root は自己)。承認で上限を上げ、履歴に残す。 */
    fun decideIncrease(requestId: BudgetRequestId, approverId: ActivityId, approved: Boolean, privileged: Boolean = false): Decision {
        return guard {
            val request = requests.get(requestId) ?: return@guard refused(Refusal.NOT_FOUND)
            if (request.status != BudgetRequestStatus.REQUESTED) return@guard refused(Refusal.WRONG_STATUS)
            val activity = activities.get(request.activityId) ?: return@guard refused(Refusal.NOT_FOUND)
            val isRootSelfApproval = activity.parentId == null && approverId == activity.id
            if (!privileged && !isRootSelfApproval && activity.parentId != approverId) return@guard refused(Refusal.NOT_APPROVER)
            if (!approved) {
                requests.put(request.copy(status = BudgetRequestStatus.REJECTED))
                return@guard allowed()
            }
            val budget = budgets.get(request.budgetId) ?: return@guard refused(Refusal.NOT_FOUND)
            val raised = budget.limit.plus(request.amount)
            budgets.put(budget.copy(limit = raised, revision = budget.revision + 1))
            requests.put(request.copy(status = BudgetRequestStatus.APPROVED))
            revisions.append(budget.id, "limit ${budget.limit.amountMinor} -> ${raised.amountMinor} (${request.id.value})", clock.instant())
            allowed()
        }
    }

    private fun allocatedToChildren(parentId: ActivityId, period: BudgetPeriod, currency: String): Money {
        val total = allocations.byParent(parentId)
            .filter { it.period == period && it.amount.currency == currency }
            .sumOf { it.amount.amountMinor }
        return Money(total, currency)
    }

    private fun reservedActive(activityId: ActivityId, currency: String, now: Instant): Money {
        val total = reservations.byActivity(activityId)
            .filter { it.expiresAt.isAfter(now) && it.estimatedCost.currency == currency }
            .sumOf { it.estimatedCost.amountMinor }
        return Money(total, currency)
    }

    private fun consumedSelf(activityId: ActivityId, currency: String): Money {
        val total = costs.byActivity(activityId)
            .filter { it.amount.currency == currency }
            .sumOf { it.amount.amountMinor }
        return Money(total, currency)
    }

    private fun availableFor(budget: Budget, activityId: ActivityId, now: Instant): Money =
        availableBudget(
            budget.limit,
            allocatedToChildren(activityId, budget.period, budget.limit.currency),
            reservedActive(activityId, budget.limit.currency, now),
            consumedSelf(activityId, budget.limit.currency),
        )

    private inline fun guard(block: () -> Decision): Decision {
        return try {
            block()
        } catch (e: IllegalArgumentException) {
            refused(Refusal.INVALID_MODIFICATION)
        }
    }
}
