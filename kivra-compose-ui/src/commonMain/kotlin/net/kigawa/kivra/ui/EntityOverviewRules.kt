package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiHierarchyOrder
import net.kigawa.kivra.ui.api.ApiHierarchyTask

/*
 * Entity 詳細の Overview 表示の純粋ロジック。
 * バックエンドに無い項目 (受け入れ条件など) は出さず、注記だけを返す。
 * 件数は読み込み済みの一覧から数え、読めていないときは「取得できません」。
 */

/** Overview の 1 行。表示名と値。 */
data class OverviewRow(val label: String, val value: String)

/** 件数の表示。読めていない ([count] が null) ときは「取得できません」。 */
fun overviewCountText(count: Int?): String = count?.let { "$it 件" } ?: "取得できません"

/** Activity/Order の状態は暫定値。Overview の注記。 */
const val ENTITY_STATUS_NOTE = "状態は暫定値です。"

/** Order に受け入れ条件の項目は無い。要求は description に書く。 */
const val ORDER_ACCEPTANCE_NOTE = "受け入れ条件の項目はバックエンド未対応です。要求は description に書きます。"

/** Activity の Overview の行。件数は子一覧・Order 一覧から数えたもの (読めていなければ null)。 */
fun activityOverviewRows(
    activity: ApiHierarchyActivity,
    childCount: Int?,
    orderCount: Int?,
): List<OverviewRow> = listOf(
    OverviewRow("親", activity.parentId ?: "—"),
    OverviewRow("種別", activity.type),
    OverviewRow("状態", activity.status),
    OverviewRow("Revision", activity.revision.toString()),
    OverviewRow("Operation", activity.operationKind.ifBlank { "未設定" }),
    OverviewRow("子 Activity", overviewCountText(childCount)),
    OverviewRow("Order", overviewCountText(orderCount)),
)

/** Order の Overview の行。要求は description。受け入れ条件は項目が無いので注記だけ。 */
fun orderOverviewRows(
    order: ApiHierarchyOrder,
    taskCount: Int?,
    childCount: Int?,
): List<OverviewRow> = listOf(
    OverviewRow("親 Activity", order.activityId),
    OverviewRow("親 Order", order.parentId ?: "—"),
    OverviewRow("状態", order.status),
    OverviewRow("Revision", order.revision.toString()),
    OverviewRow("要求", order.description.ifBlank { "—" }),
    OverviewRow("子 Order", overviewCountText(childCount)),
    OverviewRow("Task", overviewCountText(taskCount)),
)

/** Task の Overview の行。指示は description。 */
fun taskOverviewRows(
    task: ApiHierarchyTask,
    childCount: Int?,
    runCount: Int?,
): List<OverviewRow> = listOf(
    OverviewRow("親 Order", task.orderId),
    OverviewRow("親 Task", task.parentId ?: "—"),
    OverviewRow("状態", task.status),
    OverviewRow("指示", task.description.ifBlank { "—" }),
    OverviewRow("子 Task", overviewCountText(childCount)),
    OverviewRow("Run", overviewCountText(runCount)),
)
