package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiHierarchyOrder
import net.kigawa.kivra.ui.api.ApiHierarchyTask

/*
 * Phase 2 Entity 管理の Overview 表示の純粋ロジック(提案書 §6 §7、docs/design/19 §3)。
 * バックエンドに無い項目(受け入れ条件・Task の revision の確定値など)は出さず、注記だけを返す。
 * 件数は読み込み済みの一覧から数え、読めていないときは「取得できません」(固定デモ値は置かない)。
 */

/** Overview の 1 行。表示名と値。 */
data class OverviewRow(val label: String, val value: String)

/** 件数の表示。読めていない([count] が null)ときは「取得できません」。 */
fun overviewCountText(count: Int?): String = count?.let { "$it 件" } ?: "取得できません"

/** Activity/Order の状態は暫定値(docs/design/19 §2)。Overview の注記。 */
const val ENTITY_STATUS_NOTE = "状態は暫定値です（docs/design/19 §2）。"

/** Order に受け入れ条件の項目は無い(docs/design/18 の暫定)。要求は description に書く。 */
const val ORDER_ACCEPTANCE_NOTE = "受け入れ条件の項目はバックエンド未対応です。要求は description に書きます。"

/** Task に revision は無い(docs/design/19 §2)。表示は暫定値。 */
const val TASK_REVISION_NOTE = "Task の revision は暫定値です（docs/design/19 §2）。"

/** Activity の Overview の行。件数は子一覧・Order 一覧から数えたもの(読めていなければ null)。 */
fun activityOverviewRows(
    activity: ApiHierarchyActivity,
    childCount: Int?,
    orderCount: Int?,
): List<OverviewRow> = listOf(
    OverviewRow("親", activity.parentId ?: "—"),
    OverviewRow("種別", activity.type),
    OverviewRow("状態", activity.status),
    OverviewRow("Revision", activity.revision.toString()),
    OverviewRow("Operation", activity.operationKind),
    OverviewRow("所属プロジェクト", activity.projectId ?: "無所属"),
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

/** Task の Overview の行。指示は description。実行権限は件数だけ(中身は Perms タブ)。 */
fun taskOverviewRows(
    task: ApiHierarchyTask,
    childCount: Int?,
    runCount: Int?,
): List<OverviewRow> = listOf(
    OverviewRow("親 Order", task.orderId),
    OverviewRow("親 Task", task.parentId ?: "—"),
    OverviewRow("状態", task.status),
    OverviewRow("Revision", task.revision.toString()),
    OverviewRow("指示", task.description.ifBlank { "—" }),
    OverviewRow("子 Task", overviewCountText(childCount)),
    OverviewRow("Run", overviewCountText(runCount)),
    OverviewRow("実行権限", "${task.execPerms.size} 件"),
)
