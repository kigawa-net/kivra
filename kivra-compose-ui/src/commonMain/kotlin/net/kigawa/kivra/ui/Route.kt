package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.NavDestination.Home
import net.kigawa.kivra.ui.NavDestination.Orders
import net.kigawa.kivra.ui.NavDestination.Projects
import net.kigawa.kivra.ui.NavDestination.Tasks

/**
 * 画面のルート。ハッシュ表現は docs/design/16-site-structure.md §2 に従う。
 *
 * - 全体: `#/`(ホーム)、`#/projects`(プロジェクト一覧)、`#/budget`、`#/autopilot`、`#/assignees`(全体の担当)。
 * - プロジェクト配下: `#/projects/<id>`(ダッシュボードへ)、`#/projects/<id>/<page>`(page は [NavDestination.projectPages] の route)。
 * - 詳細: `#/projects/<id>/orders/<orderId>`、`#/projects/<id>/orders/<orderId>/cycles`、
 *   `#/projects/<id>/runs/<runId>`。
 * - 旧い一覧(`#/tasks` `#/orders` `#/approvals` `#/memory`、`#/runs`)は [Route.Legacy]。プロジェクトが決まったら
 *   [resolveLegacy] で [Route.ProjectPage] に置き換え、決まらなければ [Route.ProjectChooser] にする。
 *
 * 解釈と生成は純粋関数([parseRoute] / [toHash])。ブラウザとの同期は呼び出し側(App.kt)が行う。
 */
sealed interface Route {
    /** 属するサイドナビの項目(選択の表示と、ページタイトルに使う)。不正なリンクは null。 */
    val nav: NavDestination?

    /** 全体の画面([NavDestination.globalPages] のいずれか)。 */
    data class Page(val dest: NavDestination) : Route {
        init {
            require(dest in NavDestination.globalPages) { "$dest is not a global page" }
        }

        override val nav: NavDestination? get() = dest
    }

    /** 選択中のプロジェクトの画面([NavDestination.projectPages] のいずれか)。 */
    data class ProjectPage(val projectId: String, val dest: NavDestination) : Route {
        init {
            require(dest in NavDestination.projectPages) { "$dest is not a project page" }
        }

        override val nav: NavDestination? get() = dest
    }

    /**
     * プロジェクトを持たない旧い一覧の URL(`#/orders` など)。中間状態で、App が [resolveLegacy] で置き換える。
     * 置き換えるまでは「読み込み中」を出す。
     */
    data class Legacy(val dest: NavDestination) : Route {
        override val nav: NavDestination? get() = dest
    }

    /** 旧い一覧の行き先が 1 つに決まらなかったときの画面。プロジェクト一覧を出し、どの画面の入口かを示す。 */
    data class ProjectChooser(val dest: NavDestination) : Route {
        override val nav: NavDestination? get() = Projects
    }

    /** Run 詳細。[projectId] があれば、そのプロジェクトの配下の Run。 */
    data class RunDetail(val runId: String, val projectId: String? = null) : Route {
        override val nav: NavDestination? get() = Tasks
    }

    /** Operation の詳細。親の種類も保持して ID の衝突を避ける。 */
    data class OperationDetail(
        val operationId: String,
        val parentId: String? = null,
        val parentKind: NodeKind = NodeKind.OPERATION,
    ) : Route {
        override val nav: NavDestination? get() = NavDestination.Operations
    }

    /** Operation 配下の子 Operation 一覧。 */
    data class OperationChildren(val operationId: String) : Route {
        override val nav: NavDestination get() = NavDestination.Operations
    }

    /** order の詳細。 */
    data class OrderDetail(val orderId: String, val projectId: String? = null) : Route {
        override val nav: NavDestination? get() = Orders
    }

    /** order の周(cycles)の一覧。 */
    data class OrderCycles(val orderId: String, val projectId: String? = null) : Route {
        override val nav: NavDestination? get() = Orders
    }

    /**
     * Hierarchy Activity の詳細 (docs/design/19 §3)。
     * `#/activities/<activityId>`。project を持たない (hierarchy に project 紐付けは無い)。
     */
    data class ActivityDetail(val activityId: String) : Route {
        override val nav: NavDestination? get() = NavDestination.Activities
    }

    /**
     * Hierarchy Order の詳細。`#/activities/<activityId>/orders/<orderId>`。
     * [activityId] はパンくず表示用。取得は orderId のみで行う。
     */
    data class HierarchyOrderDetail(val activityId: String, val orderId: String) : Route {
        override val nav: NavDestination? get() = NavDestination.Activities
    }

    /**
     * Hierarchy Task の詳細。`#/activities/<activityId>/orders/<orderId>/tasks/<taskId>`。
     * 取得は taskId のみで行う。
     */
    data class HierarchyTaskDetail(val activityId: String, val orderId: String, val taskId: String) : Route {
        override val nav: NavDestination? get() = NavDestination.Activities
    }

    /**
     * Hierarchy Run の詳細。`#/activities/<activityId>/orders/<orderId>/tasks/<taskId>/runs/<runId>`。
     * 状態 (CANCELLING を含む)・成果物・停止/終了の操作をこの画面に集める。
     */
    data class HierarchyRunDetail(
        val activityId: String,
        val orderId: String,
        val taskId: String,
        val runId: String,
    ) : Route {
        override val nav: NavDestination? get() = NavDestination.Activities
    }

    /** 計画の作成 (`#/plans/new`)。Plan は Project の下に置かない (docs/design/20 §1)。 */
    data object PlanNew : Route {
        override val nav: NavDestination? get() = NavDestination.Plans
    }

    /**
     * 既存 Project からの再計画 (`#/plans/replan/<projectId>`)。
     * 作成フォームを REPLAN で開き、対象 Project を選んだ状態にする (確定 UI 仕様)。
     */
    data class PlanReplan(val projectId: String) : Route {
        override val nav: NavDestination? get() = NavDestination.Plans
    }

    /**
     * Plan ワークスペース (`#/plans/<planId>`)。
     * Plan は親を持たず Activity / Project に所属しないため、projectIdOrNull は持たない。
     */
    data class PlanDetail(val planId: String) : Route {
        override val nav: NavDestination? get() = NavDestination.Plans
    }

    /**
     * Plan Revision の詳細 (`#/plans/<planId>/revisions/<revisionId>`)。
     * 共有・パンくず用の URL。内容の表示は [Route.PlanDetail] の Revisions タブと同じ。
     */
    data class PlanRevision(val planId: String, val revisionId: String) : Route {
        override val nav: NavDestination? get() = NavDestination.Plans
    }

    /** 招待の応答 (`#/invitations/<invitationId>`)。通知からの入口。承諾すると Plan へ。 */
    data class PlanInvitation(val invitationId: String) : Route {
        override val nav: NavDestination? get() = NavDestination.Plans
    }

    /**
     * Project Revision の詳細 (`#/projects/<id>/revisions/<revisionId>`)。
     * 確定した Plan Revision と 1:1 (docs/design/20 §10.3)。由来的に Plan Revision 詳細へ飛べる。
     */
    data class ProjectRevision(val projectId: String, val revisionId: String) : Route {
        override val nav: NavDestination? get() = NavDestination.Revisions
    }

    /** 改変要求の詳細。承認キューは一覧 API が無いため ID 指定で開く。 */
    data class HierarchyModificationDetail(val requestId: String) : Route {
        override val nav: NavDestination? get() = NavDestination.Activities
    }

    /** 解釈できないハッシュ(id のパーセント符号化が壊れている等)。画面に「リンクが正しくありません」と出す。 */
    data class Invalid(val hash: String) : Route {
        override val nav: NavDestination? get() = null
    }
}

/** パンくずの 1 要素。[route] が null の要素は現在地で、クリックしない。 */
data class Crumb(val label: String, val route: Route?)

/**
 * ハッシュ(`#/runs/abc` や `runs/abc`、クエリ `?...` は無視)をルートへ変換する。空や `#` は Home。
 * 知らない一覧名は Home(旧 UI と同じく既定へ戻す)。詳細の形に合わないもの、id が壊れているものは [Route.Invalid]。
 */
fun parseRoute(hash: String): Route {
    val path = hash.removePrefix("#").substringBefore('?').trim('/')
    if (path.isEmpty()) return Route.Page(Home)
    val segments = path.split('/')
    if (segments.size == 1) {
        val head = segments[0]
        if (head == "runs") return Route.Legacy(Tasks)
        NavDestination.globalPages.find { it.route == head }?.let { return Route.Page(it) }
        NavDestination.legacyProjectPages.find { it.route == head }?.let { return Route.Legacy(it) }
        return Route.Page(Home)
    }
    // 計画 (`#/plans` / `#/plans/new` / `#/plans/<planId>` / `#/plans/<planId>/revisions/<revisionId>`)。
    // Plan はプロジェクトの下に置かない (docs/design/20 §1)。
    if (segments[0] == "plans") {
        if (segments.size == 2) {
            if (segments[1] == "new") return Route.PlanNew
            val planId = percentDecode(segments[1])
            if (planId.isNullOrBlank()) return Route.Invalid(hash)
            return Route.PlanDetail(planId)
        }
        if (segments.size == 4 && segments[2] == "revisions") {
            val planId = percentDecode(segments[1])
            val revisionId = percentDecode(segments[3])
            if (planId.isNullOrBlank() || revisionId.isNullOrBlank()) return Route.Invalid(hash)
            return Route.PlanRevision(planId, revisionId)
        }
        if (segments.size == 3 && segments[1] == "replan") {
            val projectId = percentDecode(segments[2])
            if (projectId.isNullOrBlank()) return Route.Invalid(hash)
            return Route.PlanReplan(projectId)
        }
        return Route.Invalid(hash)
    }
    // 招待の応答 (`#/invitations/<invitationId>`)。
    if (segments[0] == "invitations" && segments.size == 2) {
        val invitationId = percentDecode(segments[1])
        if (invitationId.isNullOrBlank()) return Route.Invalid(hash)
        return Route.PlanInvitation(invitationId)
    }
    val id = percentDecode(segments[1])
    if (id.isNullOrBlank()) return Route.Invalid(hash)
    if (segments[0] == "projects") return projectRoute(id, segments.drop(2)) ?: Route.Invalid(hash)
    if (segments[0] == "modifications" && segments.size == 2) return Route.HierarchyModificationDetail(id)
    return globalDetailRoute(segments[0], id, segments.drop(2)) ?: Route.Invalid(hash)
}

/**
 * `#/projects/<id>` の後ろ(rest)を解釈する。rest が空はダッシュボード(未分類はタスク)。
 * 未分類では、ダッシュボード・担当・予算の項目は無い(その形は解釈できないリンク)。
 */
private fun projectRoute(projectId: String, rest: List<String>): Route? {
    if (rest.isEmpty()) return Route.ProjectPage(projectId, landingPageOf(projectId))
    if (rest.size == 1) {
        return pagesOf(projectId).find { it.route == rest[0] }?.let { Route.ProjectPage(projectId, it) }
    }
    val detailId = percentDecode(rest[1])?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        // Plan が確定して作った Project の Revision 詳細 (docs/design/20 §10.3)。
        rest.size == 2 && rest[0] == "revisions" && !isUnassigned(projectId) -> Route.ProjectRevision(projectId, detailId)
        rest.size == 2 && rest[0] == "operations" && !isUnassigned(projectId) -> Route.OperationDetail(detailId, projectId, NodeKind.PROJECT)
        rest.size == 2 && rest[0] == "orders" -> Route.OrderDetail(detailId, projectId)
        rest.size == 2 && rest[0] == "runs" -> Route.RunDetail(detailId, projectId)
        rest.size == 3 && rest[0] == "orders" && rest[2] == "cycles" -> Route.OrderCycles(detailId, projectId)
        else -> null
    }
}

/** プロジェクトを持たない詳細(`#/orders/<id>` など)。旧い形の URL で、同じ画面を開く。 */
private fun globalDetailRoute(kind: String, id: String, rest: List<String>): Route? = when {
    rest.isEmpty() && kind == "operations" -> Route.OperationDetail(id)
    rest == listOf("operations") && kind == "operations" -> Route.OperationChildren(id)
    rest.size == 2 && rest[0] == "operations" && kind == "operations" ->
        percentDecode(rest[1])?.takeIf { it.isNotBlank() }?.let { Route.OperationDetail(it, id) }
    rest.isEmpty() && kind == "runs" -> Route.RunDetail(id)
    rest.isEmpty() && kind == "orders" -> Route.OrderDetail(id)
    rest == listOf("cycles") && kind == "orders" -> Route.OrderCycles(id)
    // Hierarchy Activity 詳細: `#/activities/<activityId>` (rest が空)。
    rest.isEmpty() && kind == "activities" -> Route.ActivityDetail(id)
    // Hierarchy Order 詳細: `#/activities/<activityId>/orders/<orderId>`。
    rest.size == 2 && rest[0] == "orders" && kind == "activities" ->
        percentDecode(rest[1])?.takeIf { it.isNotEmpty() }?.let { Route.HierarchyOrderDetail(id, it) }
    // Hierarchy Task 詳細: `#/activities/<activityId>/orders/<orderId>/tasks/<taskId>`。
    rest.size == 4 && rest[0] == "orders" && rest[2] == "tasks" && kind == "activities" ->
        percentDecode(rest[1])?.takeIf { it.isNotEmpty() }?.let { orderId ->
            percentDecode(rest[3])?.takeIf { it.isNotEmpty() }?.let { Route.HierarchyTaskDetail(id, orderId, it) }
        }
    // Hierarchy Run 詳細: `#/activities/<aid>/orders/<oid>/tasks/<tid>/runs/<rid>`。
    rest.size == 6 && rest[0] == "orders" && rest[2] == "tasks" && rest[4] == "runs" && kind == "activities" ->
        percentDecode(rest[1])?.takeIf { it.isNotEmpty() }?.let { orderId ->
            percentDecode(rest[3])?.takeIf { it.isNotEmpty() }?.let { taskId ->
                percentDecode(rest[5])?.takeIf { it.isNotEmpty() }?.let { Route.HierarchyRunDetail(id, orderId, taskId, it) }
            }
        }
    else -> null
}

/**
 * 旧い一覧の URL の行き先。最後に選んだプロジェクト([lastProjectId])が今のプロジェクトの中にあればそれ(未分類は常に有効)、
 * なければプロジェクトが 1 つだけならそれ、どちらでもなければ [Route.ProjectChooser]。
 * [knownIds] が null は一覧の取得に失敗したとき(確かめられないので、[lastProjectId] をそのまま使う)。[lastProjectId] は [validLastProjectId] で検証済みであること。
 */
fun resolveLegacy(dest: NavDestination, knownIds: List<String>?, lastProjectId: String?): Route {
    val chosen = when {
        knownIds == null -> lastProjectId
        lastProjectId != null && (isUnassigned(lastProjectId) || lastProjectId in knownIds) -> lastProjectId
        knownIds.size == 1 -> knownIds[0]
        else -> null
    }
    return if (chosen == null) Route.ProjectChooser(dest) else Route.ProjectPage(chosen, dest)
}

/** ルートをハッシュ(`#/...`)へ変換する。[parseRoute] と往復で同じルートになる(例外: [Route.ProjectChooser] は `#/projects`)。 */
fun Route.toHash(): String = when (this) {
    is Route.Page -> if (dest == Home) "#/" else "#/${dest.route}"
    is Route.ProjectPage -> "#/projects/${percentEncode(projectId)}/${dest.route}"
    is Route.Legacy -> "#/${dest.route}"
    is Route.ProjectChooser -> "#/projects"
    is Route.RunDetail -> detailHash(projectId, "runs", runId)
    is Route.OperationDetail -> when {
        parentId == null -> "#/operations/${percentEncode(operationId)}"
        parentKind == NodeKind.PROJECT -> detailHash(parentId, "operations", operationId)
        else -> "#/operations/${percentEncode(parentId)}/operations/${percentEncode(operationId)}"
    }
    is Route.OperationChildren -> "#/operations/${percentEncode(operationId)}/operations"
    is Route.OrderDetail -> detailHash(projectId, "orders", orderId)
    is Route.OrderCycles -> detailHash(projectId, "orders", orderId) + "/cycles"
    is Route.ActivityDetail -> "#/activities/${percentEncode(activityId)}"
    is Route.HierarchyOrderDetail -> "#/activities/${percentEncode(activityId)}/orders/${percentEncode(orderId)}"
    is Route.HierarchyTaskDetail ->
        "#/activities/${percentEncode(activityId)}/orders/${percentEncode(orderId)}/tasks/${percentEncode(taskId)}"
    is Route.HierarchyRunDetail ->
        "#/activities/${percentEncode(activityId)}/orders/${percentEncode(orderId)}/tasks/${percentEncode(taskId)}/runs/${percentEncode(runId)}"
    is Route.PlanNew -> "#/plans/new"
    is Route.PlanReplan -> "#/plans/replan/${percentEncode(projectId)}"
    is Route.PlanDetail -> "#/plans/${percentEncode(planId)}"
    is Route.PlanRevision ->
        "#/plans/${percentEncode(planId)}/revisions/${percentEncode(revisionId)}"
    is Route.PlanInvitation -> "#/invitations/${percentEncode(invitationId)}"
    is Route.ProjectRevision -> detailHash(projectId, "revisions", revisionId)
    is Route.HierarchyModificationDetail -> "#/modifications/${percentEncode(requestId)}"
    is Route.Invalid -> "#/"
}

private fun detailHash(projectId: String?, kind: String, id: String): String =
    if (projectId == null) "#/$kind/${percentEncode(id)}"
    else "#/projects/${percentEncode(projectId)}/$kind/${percentEncode(id)}"

/** この画面が指しているプロジェクトの id(プロジェクト配下の画面と、プロジェクトの中の詳細だけ)。全体の画面は null。 */
val Route.projectIdOrNull: String?
    get() = when (this) {
        is Route.ProjectPage -> projectId
        is Route.RunDetail -> projectId
        is Route.OperationDetail -> parentId?.takeIf { parentKind == NodeKind.PROJECT }
        is Route.OrderDetail -> projectId
        is Route.OrderCycles -> projectId
        is Route.ProjectRevision -> projectId
        else -> null
    }

/** 詳細(プロジェクトを持たない)を、今のプロジェクトの中の詳細にする。プロジェクトを持つ詳細や他の画面はそのまま。 */
fun Route.withProjectOf(current: Route): Route {
    val projectId = current.projectIdOrNull ?: return this
    return when (this) {
        is Route.RunDetail -> if (this.projectId == null) copy(projectId = projectId) else this
        is Route.OperationDetail -> this
        is Route.OrderDetail -> if (this.projectId == null) copy(projectId = projectId) else this
        is Route.OrderCycles -> if (this.projectId == null) copy(projectId = projectId) else this
        else -> this
    }
}

/**
 * プロジェクトの切替(ヘッダー)で開くルート。今の画面と同じ種類の画面を、そのプロジェクトで開く。
 * 項目がプロジェクト配下の一覧ならその一覧、詳細はその詳細の属する一覧、全体の画面と解釈できないリンクはダッシュボード。
 */
fun Route.inProjectContext(projectId: String): Route {
    val dest = nav?.takeIf { it in pagesOf(projectId) } ?: landingPageOf(projectId)
    return Route.ProjectPage(projectId, dest)
}

/**
 * パンくず: 「プロジェクト › プロジェクト名 › ページ › 詳細」。全体の画面は「全体 › 項目」か「プロジェクト」。
 * [projectName] はプロジェクトの id から表示名を引く(読めていないときは null で、id をそのまま出す)。
 * [entityName] は Activity / Order / Task / Plan の id から表示名を引く。読めていないときは ID ではなく
 * 種別の名前 (「Activity」「Order」など) を出す (生の UUID をパンくずに出さない)。
 * Home と不正なリンクは空。
 */
fun Route.breadcrumbs(projectName: (String) -> String? = { null }): List<Crumb> =
    breadcrumbsWithNames(projectName, { null })

/**
 * [breadcrumbs] に、Activity / Order / Task / Plan の表示名を引く [entityName] を足した版。
 * 画面 (App) は実体の名前を読み足してこちらを使う。名前が読めていないときは種別の名前を出す。
 */
fun Route.breadcrumbsWithNames(
    projectName: (String) -> String? = { null },
    entityName: (String) -> String? = { null },
): List<Crumb> {
    val projectsCrumb = Crumb("プロジェクト", Route.Page(Projects))
    fun projectHead(projectId: String) = listOf(
        projectsCrumb,
        Crumb(projectLabel(projectId, projectName(projectId)), Route.ProjectPage(projectId, landingPageOf(projectId))),
    )
    fun detail(projectId: String?, page: NavDestination, leaf: List<Crumb>): List<Crumb> {
        val head = if (projectId == null) listOf(projectsCrumb) else projectHead(projectId)
        val pageRoute = if (projectId == null) Route.Legacy(page) else Route.ProjectPage(projectId, page)
        return head + Crumb(page.label, pageRoute) + leaf
    }
    return when (this) {
        is Route.Invalid -> emptyList()
        is Route.Page -> when (dest) {
            Home -> emptyList()
            Projects -> listOf(Crumb("プロジェクト", null))
            else -> listOf(Crumb("全体", null), Crumb(dest.label, null))
        }
        is Route.ProjectChooser -> listOf(Crumb("プロジェクト", null))
        is Route.Legacy -> listOf(projectsCrumb, Crumb(dest.label, null))
        is Route.ProjectPage -> projectHead(projectId) + Crumb(dest.label, null)
        is Route.RunDetail -> detail(projectId, Tasks, listOf(Crumb(runId, null)))
        is Route.OperationDetail -> when {
            parentId == null -> listOf(
                Crumb("全体", null),
                Crumb(NavDestination.Operations.label, Route.Page(NavDestination.Operations)),
                Crumb(operationId, null),
            )
            parentKind == NodeKind.PROJECT -> detail(parentId, NavDestination.Operations, listOf(Crumb(operationId, null)))
            else -> listOf(
                Crumb("Operation", Route.Page(NavDestination.Operations)),
                Crumb(parentId, Route.OperationDetail(parentId)),
                Crumb("子 Operation", Route.OperationChildren(parentId)),
                Crumb(operationId, null),
            )
        }
        is Route.OperationChildren -> listOf(
            Crumb("Operation", Route.Page(NavDestination.Operations)),
            Crumb(operationId, Route.OperationDetail(operationId)),
            Crumb("子 Operation", null),
        )
        is Route.OrderDetail -> detail(projectId, Orders, listOf(Crumb(orderId, null)))
        is Route.OrderCycles -> detail(
            projectId,
            Orders,
            listOf(Crumb(orderId, Route.OrderDetail(orderId, projectId)), Crumb("cycles", null)),
        )
        is Route.ProjectRevision -> detail(projectId, NavDestination.Revisions, listOf(Crumb(revisionId, null)))
        is Route.ActivityDetail -> listOf(
            Crumb(NavDestination.Activities.label, Route.Page(NavDestination.Activities)),
            Crumb(entityName(activityId) ?: "Activity の詳細", null),
        )
        is Route.HierarchyOrderDetail -> listOf(
            Crumb(NavDestination.Activities.label, Route.Page(NavDestination.Activities)),
            Crumb(entityName(activityId) ?: "Activity", Route.ActivityDetail(activityId)),
            Crumb(entityName(orderId) ?: "Order", null),
        )
        is Route.HierarchyTaskDetail -> listOf(
            Crumb(NavDestination.Activities.label, Route.Page(NavDestination.Activities)),
            Crumb(entityName(activityId) ?: "Activity", Route.ActivityDetail(activityId)),
            Crumb(entityName(orderId) ?: "Order", Route.HierarchyOrderDetail(activityId, orderId)),
            Crumb(entityName(taskId) ?: "Task", null),
        )
        is Route.HierarchyRunDetail -> listOf(
            Crumb(NavDestination.Activities.label, Route.Page(NavDestination.Activities)),
            Crumb(entityName(activityId) ?: "Activity", Route.ActivityDetail(activityId)),
            Crumb(entityName(orderId) ?: "Order", Route.HierarchyOrderDetail(activityId, orderId)),
            Crumb(entityName(taskId) ?: "Task", Route.HierarchyTaskDetail(activityId, orderId, taskId)),
            Crumb("Run", null),
        )
        is Route.HierarchyModificationDetail -> listOf(
            Crumb(NavDestination.Activities.label, Route.Page(NavDestination.Activities)),
            Crumb("改変要求", null),
        )
        is Route.PlanNew -> listOf(
            Crumb(NavDestination.Plans.label, Route.Page(NavDestination.Plans)),
            Crumb("作成", null),
        )
        is Route.PlanReplan -> listOf(
            Crumb(NavDestination.Plans.label, Route.Page(NavDestination.Plans)),
            Crumb("再計画", null),
        )
        is Route.PlanDetail -> listOf(
            Crumb(NavDestination.Plans.label, Route.Page(NavDestination.Plans)),
            Crumb(entityName(planId) ?: "計画の詳細", null),
        )
        is Route.PlanRevision -> listOf(
            Crumb(NavDestination.Plans.label, Route.Page(NavDestination.Plans)),
            Crumb(entityName(planId) ?: "計画の詳細", Route.PlanDetail(planId)),
            Crumb("Revision", null),
        )
        is Route.PlanInvitation -> listOf(
            Crumb(NavDestination.Plans.label, Route.Page(NavDestination.Plans)),
            Crumb("招待", null),
        )
    }
}

private const val HEX_DIGITS = "0123456789ABCDEF"

/** パス断片の符号化(RFC 3986 の非予約文字以外を UTF-8 のバイトごとに %XX にする)。JavaScript の encodeURIComponent と同じ範囲。 */
fun percentEncode(value: String): String {
    val sb = StringBuilder()
    for (b in value.encodeToByteArray()) {
        val c = b.toInt() and 0xFF
        val ch = c.toChar()
        if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
            sb.append(ch)
        } else {
            sb.append('%').append(HEX_DIGITS[c shr 4]).append(HEX_DIGITS[c and 0xF])
        }
    }
    return sb.toString()
}

/** [percentEncode] の逆。`%` の後ろが 16 進 2 桁でなければ null。 */
fun percentDecode(value: String): String? {
    val bytes = ArrayList<Byte>(value.length)
    var i = 0
    while (i < value.length) {
        if (value[i] == '%') {
            if (i + 2 >= value.length) return null
            val hi = hexValue(value[i + 1]) ?: return null
            val lo = hexValue(value[i + 2]) ?: return null
            bytes.add(((hi shl 4) or lo).toByte())
            i += 3
        } else {
            // A run of plain characters (ASCII or already decoded text) is taken as UTF-8 as a whole.
            val next = value.indexOf('%', i).let { if (it < 0) value.length else it }
            for (b in value.substring(i, next).encodeToByteArray()) bytes.add(b)
            i = next
        }
    }
    return bytes.toByteArray().decodeToString()
}

private fun hexValue(c: Char): Int? = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> null
}
