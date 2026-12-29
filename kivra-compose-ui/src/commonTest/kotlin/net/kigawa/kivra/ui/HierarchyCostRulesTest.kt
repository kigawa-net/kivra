package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyCostEntry
import net.kigawa.kivra.ui.api.ApiHierarchyCostTotal
import net.kigawa.kivra.ui.api.ApiHierarchyExecutorCosts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HierarchyCostRulesTest {

    private fun entry(costType: String, amountMinor: Long, currency: String = "JPY") = ApiHierarchyCostEntry(
        id = "c-$costType-$amountMinor", activityId = "a1", executorKind = "ORDER", executorId = "o1",
        costType = costType, amountMinor = amountMinor, currency = currency, createdAt = "2026-12-25T00:00:00Z",
    )

    private fun costs(
        totals: List<ApiHierarchyCostTotal> = emptyList(),
        entries: List<ApiHierarchyCostEntry> = emptyList(),
    ) = ApiHierarchyExecutorCosts(executorKind = "ORDER", executorId = "o1", totals = totals, costs = entries)

    @Test
    fun totalRowsShowAmountAndEntryCountPerCurrency() {
        val rows = executorCostTotalRows(
            costs(
                totals = listOf(
                    ApiHierarchyCostTotal(currency = "JPY", amountMinor = 1200, entries = 2),
                    ApiHierarchyCostTotal(currency = "USD", amountMinor = 5, entries = 1),
                ),
            ),
        ).associate { it.label to it.value }
        assertEquals("1200 (2 件)", rows["合計 (JPY)"])
        assertEquals("5 (1 件)", rows["合計 (USD)"])
    }

    @Test
    fun noTotalsMeansNoRows() {
        assertTrue(executorCostTotalRows(costs()).isEmpty())
    }

    @Test
    fun entryTextShowsTypeAndAmountOnly() {
        // 実行者はその Order / Task 自身なので、種別と金額だけを表示する。
        assertEquals("INFERENCE: 120 JPY", costEntryText(entry("INFERENCE", 120)))
    }
}
