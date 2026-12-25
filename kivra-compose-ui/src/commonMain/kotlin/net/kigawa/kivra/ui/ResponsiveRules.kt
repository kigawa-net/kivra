package net.kigawa.kivra.ui

/**
 * 画面幅によるレスポンシブ UI の純粋ルール (docs/design/19 §4.1 / §9 モバイル UI 仕様)。
 *
 * - 1 ペイン (SINGLE): スマートフォン (0..599 CSS px / dp)。サイドバーは全画面の選択画面、
 *   Inspector はシート (詳細画面) として開く。
 * - 2 ペイン (TWO): タブレット (600..1023)。常設サイドバー + 本文。Inspector はシート。
 * - 3 ペイン (THREE): PC (1024+)。常設サイドバー + 本文 + 常設 Inspector (従来どおり)。
 *
 * 既存の PC レイアウトを壊さないため、THREE の境界は Inspector の既存境界 (1024dp) と一致させる。
 */
enum class PaneLayout { SINGLE, TWO, THREE }

/** タブレット (2 ペイン) の下限。 */
const val TABLET_MIN_WIDTH_DP = 600f

/** PC (3 ペイン) の下限。既存の Inspector 表示境界と同じ。 */
const val DESKTOP_MIN_WIDTH_DP = 1024f

/** タッチ対象の最小辺 (dp)。Material の既定 (48dp) に合わせる。 */
const val TOUCH_TARGET_MIN_DP = 48

/** 180 度回転しても高さ/幅の再計算だけで成立するよう、向きではなく幅だけで決める。 */
fun paneLayoutFor(widthDp: Float): PaneLayout = when {
    widthDp >= DESKTOP_MIN_WIDTH_DP -> PaneLayout.THREE
    widthDp >= TABLET_MIN_WIDTH_DP -> PaneLayout.TWO
    else -> PaneLayout.SINGLE
}

/** スマートフォン幅 (1 ペイン) か。320〜480px の端末を含む。 */
fun isPhoneWidth(widthDp: Float): Boolean = paneLayoutFor(widthDp) == PaneLayout.SINGLE

/** 左のナビゲーション (Top-level + Activity Tree) の出し方。 */
enum class ExplorerPresentation { PERMANENT, MOBILE_SCREEN }

fun explorerPresentationFor(widthDp: Float): ExplorerPresentation =
    if (isPhoneWidth(widthDp)) ExplorerPresentation.MOBILE_SCREEN else ExplorerPresentation.PERMANENT

/** Inspector の出し方。PC は常設ペイン、スマホ/タブレットはシート。 */
enum class InspectorPresentation { PANE, SHEET }

fun inspectorPresentationFor(widthDp: Float): InspectorPresentation =
    if (paneLayoutFor(widthDp) == PaneLayout.THREE) InspectorPresentation.PANE else InspectorPresentation.SHEET

/** 常設サイドバーを画面に出すか。1 ペインでは開閉設定に関係なく出さず、全画面の選択画面を使う。 */
fun showsPermanentExplorer(layout: ShellLayout, widthDp: Float): Boolean =
    paneLayoutFor(widthDp) != PaneLayout.SINGLE && layout.explorerVisible

/** 常設 Inspector を画面に出すか。3 ペインのときだけ (2 ペイン以下はシート)。 */
fun showsInspectorPane(layout: ShellLayout, widthDp: Float): Boolean =
    paneLayoutFor(widthDp) == PaneLayout.THREE && layout.inspectorVisible

/** 画面幅に応じた詳細行 (ラベル + 値) の縦積み判定。狭い幅では 140dp のラベル列をやめて縦に積む。 */
const val DETAIL_ROW_STACK_BELOW_DP = 360f

fun detailRowStacks(widthDp: Float): Boolean = widthDp < DETAIL_ROW_STACK_BELOW_DP

/**
 * パンくずの親 (戻る操作の遷移先)。ブラウザ履歴に依存せず、既存ルーティングの親へ戻す。
 * トップレベル (Activities / Plans) や一覧には親を返さない。
 */
fun parentRouteOf(route: Route): Route? = when (route) {
    is Route.HierarchyRunDetail -> Route.HierarchyTaskDetail(route.activityId, route.orderId, route.taskId)
    is Route.HierarchyTaskDetail -> Route.HierarchyOrderDetail(route.activityId, route.orderId)
    is Route.HierarchyOrderDetail -> Route.ActivityDetail(route.activityId)
    is Route.ActivityDetail -> Route.Page(NavDestination.Activities)
    is Route.HierarchyModificationDetail -> Route.Page(NavDestination.Activities)
    is Route.PlanDetail -> Route.Page(NavDestination.Plans)
    is Route.PlanRevision -> Route.PlanDetail(route.planId)
    is Route.PlanInvitation -> Route.Page(NavDestination.Plans)
    is Route.PlanNew -> Route.Page(NavDestination.Plans)
    is Route.PlanReplan -> Route.ProjectPage(route.projectId, NavDestination.Revisions)
    is Route.ProjectRevision -> Route.ProjectPage(route.projectId, NavDestination.Revisions)
    is Route.ProjectPage ->
        if (route.dest == NavDestination.Dashboard) null
        else Route.ProjectPage(route.projectId, NavDestination.Dashboard)
    is Route.RunDetail -> route.projectId?.let { Route.ProjectPage(it, NavDestination.Tasks) }
    is Route.OperationDetail -> when (route.parentKind) {
        NodeKind.PROJECT -> route.parentId?.let { Route.ProjectPage(it, NavDestination.Operations) }
        NodeKind.OPERATION -> route.parentId?.let { Route.OperationDetail(it) } ?: Route.Page(NavDestination.Operations)
    }
    is Route.OperationChildren -> Route.OperationDetail(route.operationId)
    else -> null
}
