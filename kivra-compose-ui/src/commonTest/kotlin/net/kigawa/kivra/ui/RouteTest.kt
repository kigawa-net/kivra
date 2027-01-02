package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RouteTest {
    @Test
    fun emptyAndRootHashAreHome() {
        assertEquals(Route.Page(NavDestination.Home), parseRoute(""))
        assertEquals(Route.Page(NavDestination.Home), parseRoute("#"))
        assertEquals(Route.Page(NavDestination.Home), parseRoute("#/"))
    }

    @Test
    fun globalListRoutesKeepTheirNames() {
        assertEquals(Route.Page(NavDestination.Operations), parseRoute("#/operations"))
        assertEquals(Route.Page(NavDestination.Projects), parseRoute("#/projects"))
        assertEquals(Route.Page(NavDestination.Budget), parseRoute("#/budget"))
        assertEquals(Route.Page(NavDestination.Autopilot), parseRoute("#/autopilot"))
        assertEquals(Route.Page(NavDestination.Assignees), parseRoute("#/assignees"))
        assertEquals(Route.Page(NavDestination.Messages), parseRoute("#/messages"))
    }

    @Test
    fun unknownListNameFallsBackToHome() {
        assertEquals(Route.Page(NavDestination.Home), parseRoute("#/nope"))
    }

    @Test
    fun detailRoutesWithoutAProjectParseTheirIds() {
        assertEquals(Route.RunDetail("r1"), parseRoute("#/runs/r1"))
        assertEquals(Route.OrderDetail("o1"), parseRoute("#/orders/o1"))
        assertEquals(Route.OrderCycles("o1"), parseRoute("#/orders/o1/cycles"))
    }

    @Test
    fun queryStringIsIgnored() {
        assertEquals(Route.OrderDetail("o1"), parseRoute("#/orders/o1?x=1"))
    }

    @Test
    fun percentEncodedIdIsDecoded() {
        assertEquals(Route.OrderDetail("a b"), parseRoute("#/orders/a%20b"))
    }

    @Test
    fun brokenEncodingOrExtraSegmentIsInvalid() {
        assertTrue(parseRoute("#/orders/%ZZ") is Route.Invalid)
        assertTrue(parseRoute("#/orders/o1/extra") is Route.Invalid)
        assertTrue(parseRoute("#/orders/o1/cycles/x") is Route.Invalid)
    }

    @Test
    fun toHashAndParseRouteRoundTrip() {
        val routes = listOf(
            Route.Page(NavDestination.Operations),
            Route.OperationDetail("操作 / 1?#%"),
            Route.Page(NavDestination.Home),
            Route.Page(NavDestination.Projects),
            Route.Page(NavDestination.Budget),
            Route.RunDetail("r 1"),
            Route.RunDetail("r/1"),
            Route.OrderDetail("o1"),
            Route.OrderCycles("o1"),
            Route.Page(NavDestination.Plans),
            Route.Page(NavDestination.Messages),
            Route.PlanNew,
            Route.PlanDetail("p 1"),
            Route.PlanRevision("p 1", "rev / 1"),
            Route.PlanInvitation("inv 1"),
        )
        for (route in routes) {
            assertEquals(route, parseRoute(route.toHash()), "round trip of $route")
        }
    }

    @Test
    fun toHashUsesTheDesignFormat() {
        assertEquals("#/", Route.Page(NavDestination.Home).toHash())
        assertEquals("#/budget", Route.Page(NavDestination.Budget).toHash())
        assertEquals("#/projects", Route.Page(NavDestination.Projects).toHash())
        assertEquals("#/runs/r%2F1", Route.RunDetail("r/1").toHash())
        assertEquals("#/orders/o1/cycles", Route.OrderCycles("o1").toHash())
        assertEquals("#/messages", Route.Page(NavDestination.Messages).toHash())
    }

    @Test
    fun breadcrumbOfAGlobalPageIsTheGroupAndThePage() {
        assertEquals(listOf(Crumb("全体", null), Crumb("予算・FX", null)), Route.Page(NavDestination.Budget).breadcrumbs())
        assertEquals(listOf(Crumb("プロジェクト", null)), Route.Page(NavDestination.Projects).breadcrumbs())
        assertTrue(Route.Page(NavDestination.Home).breadcrumbs().isEmpty())
    }

    @Test
    fun breadcrumbOfAProjectlessOrderCyclesIsProjectListDetailCycles() {
        val crumbs = Route.OrderCycles("o1").breadcrumbs()
        assertEquals("プロジェクト", crumbs[0].label)
        assertEquals("order", crumbs[1].label)
        assertEquals("o1", crumbs[2].label)
        assertEquals("cycles", crumbs.last().label)
    }

    @Test
    fun invalidHasNoCrumbsAndNoNav() {
        assertTrue(Route.Invalid("#/x/y/z/w").breadcrumbs().isEmpty())
        assertEquals(null, Route.Invalid("#/x").nav)
    }

    @Test
    fun planRoutesAreTopLevelAndIndependentOfProjects() {
        // Plan は親を持たない独立した計画空間 (docs/design/20 §1)。プロジェクトの下には置かない。
        assertEquals(Route.Page(NavDestination.Plans), parseRoute("#/plans"))
        assertEquals(Route.PlanNew, parseRoute("#/plans/new"))
        assertEquals(Route.PlanDetail("p1"), parseRoute("#/plans/p1"))
        assertEquals(Route.PlanDetail("a b"), parseRoute("#/plans/a%20b"))
        assertEquals("#/plans/new", Route.PlanNew.toHash())
        // 既存 Project からの再計画 (確定 UI 仕様)。
        assertEquals(Route.PlanReplan("p1"), parseRoute("#/plans/replan/p1"))
        assertEquals("#/plans/replan/p%201", Route.PlanReplan("p 1").toHash())
        assertEquals(NavDestination.Plans, Route.PlanReplan("p1").nav)
        assertEquals(null, Route.PlanReplan("p1").projectIdOrNull)
        assertTrue(parseRoute("#/plans/replan/%ZZ") is Route.Invalid)
        assertTrue(parseRoute("#/plans/replan/p1/extra") is Route.Invalid)
        assertEquals(
            listOf(Crumb("計画", Route.Page(NavDestination.Plans)), Crumb("再計画", null)),
            Route.PlanReplan("p1").breadcrumbs(),
        )
        assertEquals("#/plans/p%201", Route.PlanDetail("p 1").toHash())
        assertEquals(NavDestination.Plans, Route.PlanDetail("p1").nav)
        assertEquals(NavDestination.Plans, Route.PlanNew.nav)
        assertEquals(null, Route.PlanDetail("p1").projectIdOrNull)
        // 一覧の外側の形は解釈できないリンク。
        assertTrue(parseRoute("#/plans/%ZZ") is Route.Invalid)
        assertTrue(parseRoute("#/plans/p1/extra") is Route.Invalid)
        assertTrue(parseRoute("#/plans/new/extra") is Route.Invalid)
        // パンくずは「計画 > …」。プロジェクトのパンくずは付けない。
        val crumbs = Route.PlanDetail("p1").breadcrumbs()
        assertEquals(listOf(Crumb("計画", Route.Page(NavDestination.Plans)), Crumb("計画の詳細", null)), crumbs)
        assertEquals(
            listOf(Crumb("計画", Route.Page(NavDestination.Plans)), Crumb("刷新計画", null)),
            Route.PlanDetail("p1").breadcrumbsWithNames(entityName = { "刷新計画" }),
        )
        assertEquals(
            listOf(Crumb("計画", Route.Page(NavDestination.Plans)), Crumb("作成", null)),
            Route.PlanNew.breadcrumbs(),
        )
        // Revision 詳細と招待の応答 (docs/design/21 §2.5)。
        assertEquals(Route.PlanRevision("p1", "r1"), parseRoute("#/plans/p1/revisions/r1"))
        assertEquals("#/plans/p%201/revisions/r%201", Route.PlanRevision("p 1", "r 1").toHash())
        assertEquals(NavDestination.Plans, Route.PlanRevision("p1", "r1").nav)
        assertEquals(
            listOf(
                Crumb("計画", Route.Page(NavDestination.Plans)),
                Crumb("計画の詳細", Route.PlanDetail("p1")),
                Crumb("Revision", null),
            ),
            Route.PlanRevision("p1", "r1").breadcrumbs(),
        )
        assertEquals(Route.PlanInvitation("i1"), parseRoute("#/invitations/i1"))
        assertEquals("#/invitations/i%201", Route.PlanInvitation("i 1").toHash())
        assertEquals(
            listOf(Crumb("計画", Route.Page(NavDestination.Plans)), Crumb("招待", null)),
            Route.PlanInvitation("i1").breadcrumbs(),
        )
        assertTrue(parseRoute("#/plans/p1/revisions") is Route.Invalid)
        assertTrue(parseRoute("#/plans/p1/revisions/r1/extra") is Route.Invalid)
        // 一覧名が知らないもの (`#/invitations` 単独) は Home へ戻す (旧 UI と同じ既定)。
        assertEquals(Route.Page(NavDestination.Home), parseRoute("#/invitations"))
        assertTrue(parseRoute("#/invitations/i1/extra") is Route.Invalid)
        // サイドナビに「計画」が出る。
        assertTrue(sidebarSections(Route.Page(NavDestination.Plans)).flatMap { it.items }.any { it.dest == NavDestination.Plans })
    }

    @Test
    fun operationDetailStaysGlobalAndLinksBackToItsList() {
        val operation = Route.OperationDetail("op/1")
        assertEquals("#/operations/op%2F1", operation.toHash())
        assertEquals(operation, parseRoute("#/operations/op%2F1?tab=info"))
        assertEquals(NavDestination.Operations, operation.nav)
        assertEquals(null, operation.projectIdOrNull)
        assertEquals(operation, operation.withProjectOf(Route.ProjectPage("p1", NavDestination.Tasks)))
        assertEquals(
            listOf(Crumb("全体", null), Crumb("Operation", Route.Page(NavDestination.Operations)), Crumb("op/1", null)),
            operation.breadcrumbs(),
        )
        assertTrue(parseRoute("#/operations/%ZZ") is Route.Invalid)
        assertTrue(parseRoute("#/operations/op1/extra") is Route.Invalid)
        assertEquals(Route.OperationDetail("op1", "p1", NodeKind.PROJECT), parseRoute("#/projects/p1/operations/op1"))
    }
}
