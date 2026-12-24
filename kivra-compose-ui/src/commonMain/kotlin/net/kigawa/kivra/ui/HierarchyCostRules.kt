package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyCostEntry
import net.kigawa.kivra.ui.api.ApiHierarchyCostTotal
import net.kigawa.kivra.ui.api.ApiHierarchyExecutorCosts

/*
 * Order / Task 詳細の Costs タブの純粋ロジック (docs/design/18 S3b、docs/design/19 §3)。
 * Order / Task は消費額の集計のみで、上限は持たない (上限は Activity の予算のみ)。
 */

/** Order・Task に予算上限の項目は無い旨の注記 (docs/design/18 の 2026-12-19 確定)。 */
const val EXECUTOR_COST_LIMIT_NOTE = "上限は Activity の予算のみに付きます。Order・Task は消費の集計のみです。"

/** 通貨別の合計の行。entries は記録の件数。 */
fun executorCostTotalRows(costs: ApiHierarchyExecutorCosts): List<OverviewRow> =
    costs.totals.map { OverviewRow("合計 (${it.currency})", "${it.amountMinor} (${it.entries} 件)") }

/** 明細 1 件の表示。実行者はその Order / Task 自身なので、種別と金額だけ。 */
fun costEntryText(entry: ApiHierarchyCostEntry): String =
    "${entry.costType}: ${entry.amountMinor} ${entry.currency}"
