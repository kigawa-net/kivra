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
        assertEquals(Route.Page(NavDestination.Activities), parseRoute("#/activities"))
        assertEquals(Route.Page(NavDestination.Budget), parseRoute("#/budget"))
        assertEquals(Route.Page(NavDestination.Autopilot), parseRoute("#/autopilot"))
        assertEquals(Route.Page(NavDestination.Assignees), parseRoute("#/assignees"))
    }

    @Test
    fun unknownListNameFallsBackToHome() {
        assertEquals(Route.Page(NavDestination.Home), parseRoute("#/nope"))
    }

    @Test
    fun detailRoutesWithoutAProjectParseTheirIds() {
        assertEquals(Route.RunDetail("r1"), parseRoute("#/runs/r1"))
        assertEquals(Route.GoalDetail("g1"), parseRoute("#/goals/g1"))
        assertEquals(Route.OrderDetail("o1"), parseRoute("#/orders/o1"))
        assertEquals(Route.OrderCycles("o1"), parseRoute("#/orders/o1/cycles"))
    }

    @Test
    fun queryStringIsIgnored() {
        assertEquals(Route.GoalDetail("g1"), parseRoute("#/goals/g1?x=1"))
    }

    @Test
    fun percentEncodedIdIsDecoded() {
        assertEquals(Route.GoalDetail("a b"), parseRoute("#/goals/a%20b"))
    }

    @Test
    fun brokenEncodingOrExtraSegmentIsInvalid() {
        assertTrue(parseRoute("#/goals/%ZZ") is Route.Invalid)
        assertTrue(parseRoute("#/goals/g1/extra") is Route.Invalid)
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
            Route.GoalDetail("g/1"),
            Route.OrderDetail("o1"),
            Route.OrderCycles("o1"),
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
        assertEquals("#/goals/g%2F1", Route.GoalDetail("g/1").toHash())
        assertEquals("#/orders/o1/cycles", Route.OrderCycles("o1").toHash())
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

    @Test
    fun hierarchyRoutesRoundTripWithoutAProject() {
        val activity = Route.ActivityDetail("a1")
        assertEquals(activity, parseRoute("#/activities/a1"))
        assertEquals("#/activities/a1", activity.toHash())
        val order = Route.HierarchyOrderDetail("a1", "o1")
        assertEquals(order, parseRoute("#/activities/a1/orders/o1"))
        assertEquals("#/activities/a1/orders/o1", order.toHash())
        val task = Route.HierarchyTaskDetail("a1", "o1", "t1")
        assertEquals(task, parseRoute("#/activities/a1/orders/o1/tasks/t1"))
        assertEquals("#/activities/a1/orders/o1/tasks/t1", task.toHash())
        assertEquals(task, parseRoute(task.toHash()))
        assertTrue(parseRoute("#/activities/a1/orders") is Route.Invalid)
        assertTrue(parseRoute("#/activities/a1/orders/o1/tasks") is Route.Invalid)
        assertEquals(NavDestination.Activities, activity.nav)
        assertEquals(null, activity.projectIdOrNull)
        assertEquals(activity, activity.withProjectOf(Route.ProjectPage("p1", NavDestination.Tasks)))
        val mod = Route.HierarchyModificationDetail("m1")
        assertEquals(mod, parseRoute("#/modifications/m1"))
        assertEquals("#/modifications/m1", mod.toHash())
        assertEquals(mod, parseRoute(mod.toHash()))
        assertEquals(NavDestination.Activities, mod.nav)
    }
}
