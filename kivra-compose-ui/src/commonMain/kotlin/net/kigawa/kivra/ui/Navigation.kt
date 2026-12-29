package net.kigawa.kivra.ui

/**
 * 画面の項目(docs/design/16-site-structure.md §2〜3)。
 *
 * - 全体の項目([globalPages]): プロジェクトを持たない。ホーム、プロジェクト一覧、全体の予算・FX、自動化、全体の担当。
 * - プロジェクト配下の項目([projectPages]): `#/projects/<id>/<page>` で開く。ダッシュボード、タスク、order、承認、記憶、担当、予算、設定、Operation。
 *
 * 「担当」は全体(トークンと全プロジェクト横断の管理)とプロジェクト配下(そのプロジェクトのメンバー)の両方にある。
 * 同じ object を使い、どちらかは [Route] の projectId で決める。
 */
sealed class NavDestination(val route: String, val label: String) {
    object Home : NavDestination("home", "ホーム")
    object Projects : NavDestination("projects", "プロジェクト")
    object Budget : NavDestination("budget", "予算・FX")
    object Operations : NavDestination("operations", "Operation")
    object Activities : NavDestination("activities", "Activity")
    /** 計画の一覧 (`#/plans`)。Plan は親を持たない独立した計画空間 (docs/design/20) なので全体の項目。 */
    object Plans : NavDestination("plans", "計画")
    /** Messages ワークスペース (`#/messages`、docs/design/19 §4.3)。サイドナビには出さず URL のみ。 */
    object Messages : NavDestination("messages", "メッセージ")
    object Autopilot : NavDestination("autopilot", "自動化")
    object Assignees : NavDestination("assignees", "担当")

    object Dashboard : NavDestination("dashboard", "ダッシュボード")
    object Tasks : NavDestination("tasks", "タスク")
    object Orders : NavDestination("orders", "order")
    object Approvals : NavDestination("approvals", "承認")
    object Memory : NavDestination("memory", "記憶")

    /** Plan が確定して作った Project の Revision 履歴 (`#/projects/<id>/revisions`)。docs/design/20 §10。 */
    object Revisions : NavDestination("revisions", "履歴")

    /** プロジェクトの予算(今月の上限と使用量)。運用者だけが見られる。 */
    object ProjectBudget : NavDestination("budget", "予算")
    object ProjectSettings : NavDestination("settings", "設定")

    companion object {
        /** 全体の項目(route が一意になる。`#/<route>` で開く)。 */
        val globalPages: List<NavDestination> by lazy { listOf(Home, Projects, Activities, Plans, Messages, Budget, Operations, Autopilot, Assignees) }

        /** プロジェクト配下の項目(`#/projects/<id>/<route>` で開く)。サイドナビの並び順でもある。 */
        val projectPages: List<NavDestination> by lazy {
            listOf(Dashboard, Tasks, Orders, Approvals, Memory, Revisions, Assignees, ProjectBudget, ProjectSettings, Operations)
        }

        /**
         * 旧 URL(`#/tasks` 等)でプロジェクトを持っていた一覧。プロジェクトが決まるまでの間だけ使う([resolveLegacy])。
         * 「タスク」は Run の一覧なので、`#/runs`(旧 Run の一覧)もこの一覧として扱う。
         */
        val legacyProjectPages: List<NavDestination> by lazy { listOf(Tasks, Orders, Approvals, Memory) }

        /**
         * 未分類(疑似プロジェクト)の項目。データの一覧だけ。ダッシュボード・担当・予算は、プロジェクトの実体が要るので出さない([pagesOf])。
         */
        val unassignedPages: List<NavDestination> by lazy { listOf(Tasks, Orders, Approvals, Memory) }
    }
}

/**
 * P4c で退役したプロジェクト配下の画面 (order / 承認)。URL は解釈できるが、画面は案内だけを出し
 * リンクには出さない (docs/design/21 §4.1)。
 */
val retiredProjectPages: Set<NavDestination> = setOf(NavDestination.Orders, NavDestination.Approvals)

/** サイドナビの 1 項目。[target] は押したときのルート。[label] は表示名の上書き (null は [dest] の label)。 */
data class NavItem(val dest: NavDestination, val target: Route, val label: String? = null)

/** サイドナビの節。[title] が null の節は見出しを出さない。 */
data class NavSection(val title: String?, val items: List<NavItem>)

/**
 * サイドナビ (docs/design/19 §3.0、2026-12-23 確定)。
 * トップレベルは Root Operation (最上位 Activity の木 = Activities) と独立した Plans のみ。
 * Plan 以外はすべて Activity 配下から辿る (Order / Task / Run は所属 Activity から開く)。
 * 他の項目 ([globalPages] など) の画面・route・権限はそのまま残す。
 * 権限や API の結果による出し分けは呼び出し側が行う ([CallerPermissions.navVisible] など)。
 */
fun sidebarSections(current: Route? = null): List<NavSection> {
    val top = NavSection(
        title = null,
        items = listOf(
            NavItem(NavDestination.Activities, Route.Page(NavDestination.Activities), label = "Root Operation"),
            NavItem(NavDestination.Plans, Route.Page(NavDestination.Plans)),
        ),
    )
    return listOf(top)
}

/**
 * プロジェクトの画面に並べるリンク(ダッシュボード自身を除く[pagesOf])。未分類の画面の上に出す(プロジェクトのダッシュボードには出さない)。
 * 権限や API の結果による出し分けは呼び出し側が行う。
 */
fun projectLinkTargets(projectId: String): List<NavItem> =
    pagesOf(projectId).filter { it != NavDestination.Dashboard }.map { NavItem(it, Route.ProjectPage(projectId, it)) }

/** 画面に出すプロジェクトのリンク。退役した画面 ([retiredProjectPages]) を除く。 */
fun projectLinksFor(projectId: String): List<NavItem> =
    projectLinkTargets(projectId).filter { it.dest !in retiredProjectPages }

/**
 * Activity コンテキストから開く Project の画面 (確定 UI 仕様: 既存 Project ページの機能は Activity 配下へ移行する)。
 * ダッシュボードを先頭に、退役した画面を除いた Project の各ページを並べる。
 */
fun activityProjectLinks(projectId: String): List<NavItem> =
    listOf(NavItem(NavDestination.Dashboard, Route.ProjectPage(projectId, NavDestination.Dashboard))) +
        projectLinksFor(projectId)
