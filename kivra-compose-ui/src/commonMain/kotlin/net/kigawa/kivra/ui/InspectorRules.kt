package net.kigawa.kivra.ui

/*
 * 右 Inspector (3 ペインの右側、docs/design/19 §4.1、提案書 §1)。
 * 選択中のルートが指すエンティティと関連画面への導線を純粋関数で組み立てる。
 * 幅が狭い画面では出さない (docs/design/16 §5 のドロワー化の方針を継続)。
 */

/** 右 Inspector を出せる最小幅 (dp)。これより狭い画面では開いていても出さない。 */
const val INSPECTOR_MIN_WIDTH_DP = 1024f

/** 右 Inspector を出すか。開閉状態が開で、画面幅が [INSPECTOR_MIN_WIDTH_DP] 以上のときだけ。 */
fun showsInspector(layout: ShellLayout, widthDp: Float): Boolean =
    layout.inspectorVisible && widthDp >= INSPECTOR_MIN_WIDTH_DP

/** Inspector に表示する 1 行。 */
data class InspectorRow(val label: String, val value: String)

/** 右 Inspector の内容。選択中のエンティティ (または画面) と、関連画面への導線。 */
data class InspectorContent(
    val title: String,
    val rows: List<InspectorRow>,
    val links: List<NavItem> = emptyList(),
)

/**
 * ルートから Inspector の内容を作る。選択中のエンティティが無い画面 (一覧・ホーム・不正なリンク等) は null。
 * [projectName] はプロジェクト id から表示名を引く (読めていないときは id)。
 */
fun inspectorOf(route: Route, projectName: (String) -> String? = { null }): InspectorContent? = when (route) {
    is Route.ActivityDetail -> InspectorContent(
        title = "Activity",
        rows = listOf(InspectorRow("ID", route.activityId)),
        links = listOf(NavItem(NavDestination.Activities, Route.Page(NavDestination.Activities), "Activity 一覧")),
    )
    is Route.HierarchyOrderDetail -> InspectorContent(
        title = "Order",
        rows = listOf(
            InspectorRow("Order ID", route.orderId),
            InspectorRow("Activity ID", route.activityId),
        ),
        links = listOf(NavItem(NavDestination.Activities, Route.ActivityDetail(route.activityId), "Activity を開く")),
    )
    is Route.HierarchyTaskDetail -> InspectorContent(
        title = "Task",
        rows = listOf(
            InspectorRow("Task ID", route.taskId),
            InspectorRow("Order ID", route.orderId),
            InspectorRow("Activity ID", route.activityId),
        ),
        links = listOf(
            NavItem(
                NavDestination.Activities,
                Route.HierarchyOrderDetail(route.activityId, route.orderId),
                "Order を開く",
            ),
            NavItem(NavDestination.Activities, Route.ActivityDetail(route.activityId), "Activity を開く"),
        ),
    )
    is Route.HierarchyModificationDetail -> InspectorContent(
        title = "改変要求",
        rows = listOf(InspectorRow("要求 ID", route.requestId)),
        links = listOf(NavItem(NavDestination.Activities, Route.Page(NavDestination.Activities), "Activity 一覧")),
    )
    is Route.PlanNew -> InspectorContent(
        title = "Plan",
        rows = listOf(InspectorRow("画面", "新規作成")),
        links = listOf(NavItem(NavDestination.Plans, Route.Page(NavDestination.Plans), "計画一覧")),
    )
    is Route.PlanReplan -> InspectorContent(
        title = "再計画",
        rows = listOf(InspectorRow("Project ID", route.projectId)),
        links = listOf(
            NavItem(NavDestination.Plans, Route.Page(NavDestination.Plans), "計画一覧"),
            NavItem(NavDestination.Revisions, Route.ProjectPage(route.projectId, NavDestination.Revisions), "Project の履歴"),
        ),
    )
    is Route.PlanDetail -> InspectorContent(
        title = "Plan",
        rows = listOf(InspectorRow("Plan ID", route.planId)),
        links = listOf(NavItem(NavDestination.Plans, Route.Page(NavDestination.Plans), "計画一覧")),
    )
    is Route.PlanRevision -> InspectorContent(
        title = "Plan Revision",
        rows = listOf(
            InspectorRow("Plan ID", route.planId),
            InspectorRow("Revision ID", route.revisionId),
        ),
        links = listOf(NavItem(NavDestination.Plans, Route.PlanDetail(route.planId), "Plan を開く")),
    )
    is Route.PlanInvitation -> InspectorContent(
        title = "招待",
        rows = listOf(InspectorRow("招待 ID", route.invitationId)),
        links = listOf(NavItem(NavDestination.Plans, Route.Page(NavDestination.Plans), "計画一覧")),
    )
    is Route.ProjectPage -> InspectorContent(
        title = "プロジェクト",
        rows = listOf(
            InspectorRow("名前", projectName(route.projectId) ?: route.projectId),
            InspectorRow("ID", route.projectId),
            InspectorRow("ページ", route.dest.label),
        ),
        links = listOf(
            NavItem(
                NavDestination.Revisions,
                Route.ProjectPage(route.projectId, landingPageOf(route.projectId)),
                "プロジェクトを開く",
            ),
        ),
    )
    is Route.ProjectRevision -> InspectorContent(
        title = "Project Revision",
        rows = listOf(
            InspectorRow("プロジェクト", projectName(route.projectId) ?: route.projectId),
            InspectorRow("Project ID", route.projectId),
            InspectorRow("Revision ID", route.revisionId),
        ),
        links = listOf(
            NavItem(
                NavDestination.Revisions,
                Route.ProjectPage(route.projectId, NavDestination.Revisions),
                "履歴",
            ),
        ),
    )
    is Route.RunDetail -> InspectorContent(
        title = "Run",
        rows = listOfNotNull(
            InspectorRow("Run ID", route.runId),
            route.projectId?.let { InspectorRow("プロジェクト", projectName(it) ?: it) },
        ),
        links = route.projectId?.let { id ->
            listOf(
                NavItem(
                    NavDestination.Tasks,
                    Route.ProjectPage(id, landingPageOf(id)),
                    "プロジェクトを開く",
                ),
            )
        }.orEmpty(),
    )
    is Route.OperationDetail -> InspectorContent(
        title = "Operation",
        rows = listOfNotNull(
            InspectorRow("Operation ID", route.operationId),
            route.parentId?.let { InspectorRow("親", it) },
        ),
        links = listOf(NavItem(NavDestination.Operations, Route.Page(NavDestination.Operations), "Operation 一覧")),
    )
    is Route.OperationChildren -> InspectorContent(
        title = "Operation",
        rows = listOf(InspectorRow("親 Operation", route.operationId)),
        links = listOf(NavItem(NavDestination.Operations, Route.OperationDetail(route.operationId), "Operation を開く")),
    )
    else -> null
}
