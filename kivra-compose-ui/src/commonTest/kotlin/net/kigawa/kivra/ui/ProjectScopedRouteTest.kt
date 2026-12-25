package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectScopedRouteTest {
    @Test
    fun projectPagesParseUnderTheProjectId() {
        assertEquals(Route.ProjectPage("p1", NavDestination.Dashboard), parseRoute("#/projects/p1/dashboard"))
        assertEquals(Route.ProjectPage("p1", NavDestination.Tasks), parseRoute("#/projects/p1/tasks"))
        assertEquals(Route.ProjectPage("p1", NavDestination.Orders), parseRoute("#/projects/p1/orders"))
        assertEquals(Route.ProjectPage("p1", NavDestination.Approvals), parseRoute("#/projects/p1/approvals"))
        assertEquals(Route.ProjectPage("p1", NavDestination.Memory), parseRoute("#/projects/p1/memory"))
        assertEquals(Route.ProjectPage("p1", NavDestination.Assignees), parseRoute("#/projects/p1/assignees"))
        assertEquals(Route.ProjectPage("p1", NavDestination.ProjectBudget), parseRoute("#/projects/p1/budget"))
        // Plan が確定して作った Project の Revision 履歴 (docs/design/20 §10)。未分類には無い。
        assertEquals(Route.ProjectPage("p1", NavDestination.Revisions), parseRoute("#/projects/p1/revisions"))
        assertTrue(parseRoute("#/projects/unassigned/revisions") is Route.Invalid)
    }

    @Test
    fun projectRevisionDetailIsScopedToItsProject() {
        val detail = Route.ProjectRevision("p1", "r1")
        assertEquals("#/projects/p1/revisions/r1", detail.toHash())
        assertEquals(detail, parseRoute("#/projects/p1/revisions/r1"))
        assertEquals(NavDestination.Revisions, detail.nav)
        assertEquals("p1", detail.projectIdOrNull)
        // 今のプロジェクトの中に残る (docs/design/21 §0 の withProjectOf の流儀)。
        assertEquals(detail, detail.withProjectOf(Route.ProjectPage("p1", NavDestination.Tasks)))
        assertTrue(parseRoute("#/projects/p1/revisions/r1/extra") is Route.Invalid)
        // パンくずは「プロジェクト › p1 › 履歴 › r1」。
        val crumbs = detail.breadcrumbs({ "P1" })
        assertEquals(4, crumbs.size)
        assertEquals("P1", crumbs[1].label)
        assertEquals("履歴", crumbs[2].label)
        assertEquals("r1", crumbs.last().label)
        assertEquals(Route.PlanRevision("p1", "r1")::class, Route.PlanRevision("p1", "r1")::class)
    }

    @Test
    fun projectSettingsHasOnlyAProjectRoute() {
        val settings = Route.ProjectPage("p1", NavDestination.ProjectSettings)
        assertEquals("#/projects/p1/settings", settings.toHash())
        assertEquals(settings, parseRoute(settings.toHash()))
        assertEquals(Route.Page(NavDestination.Home), parseRoute("#/settings"))
        assertTrue(parseRoute("#/projects/unassigned/settings") is Route.Invalid)
    }

    @Test
    fun projectIdAloneOpensTheDashboard() {
        assertEquals(Route.ProjectPage("p1", NavDestination.Dashboard), parseRoute("#/projects/p1"))
    }

    @Test
    fun projectPageHashUsesTheDesignFormatAndRoundTrips() {
        assertEquals("#/projects/p1/tasks", Route.ProjectPage("p1", NavDestination.Tasks).toHash())
        assertEquals("#/projects/p1/budget", Route.ProjectPage("p1", NavDestination.ProjectBudget).toHash())
        assertEquals("#/projects/a%20b/dashboard", Route.ProjectPage("a b", NavDestination.Dashboard).toHash())
        assertEquals(Route.ProjectPage("a b", NavDestination.Dashboard), parseRoute("#/projects/a%20b/dashboard"))
    }

    @Test
    fun projectDetailRoutesCarryTheProject() {
        assertEquals(Route.OrderDetail("o", "p1"), parseRoute("#/projects/p1/orders/o"))
        assertEquals(Route.OrderCycles("o", "p1"), parseRoute("#/projects/p1/orders/o/cycles"))
        assertEquals(Route.RunDetail("r", "p1"), parseRoute("#/projects/p1/runs/r"))
        for (route in listOf(Route.OrderCycles("o", "p1"), Route.RunDetail("r", "p1"))) {
            assertEquals(route, parseRoute(route.toHash()), "round trip of $route")
        }
        assertEquals("#/projects/p1/orders/o/cycles", Route.OrderCycles("o", "p1").toHash())
    }

    @Test
    fun brokenProjectIdIsInvalid() {
        assertTrue(parseRoute("#/projects/%ZZ/tasks") is Route.Invalid)
        assertTrue(parseRoute("#/projects/%ZZ") is Route.Invalid)
    }

    @Test
    fun unknownOrOverlongProjectLinksAreInvalid() {
        assertTrue(parseRoute("#/projects/p1/other") is Route.Invalid)
        assertTrue(parseRoute("#/projects/p1/tasks/x") is Route.Invalid)
        assertTrue(parseRoute("#/projects/p1/orders/o/x") is Route.Invalid)
        assertTrue(parseRoute("#/projects/p1/goals") is Route.Invalid, "the goal page is gone")
    }

    @Test
    fun globalAndProjectPagesCannotBeMixedUp() {
        assertFailsWith<IllegalArgumentException> { Route.Page(NavDestination.Tasks) }
        assertFailsWith<IllegalArgumentException> { Route.ProjectPage("p1", NavDestination.Budget) }
        assertFailsWith<IllegalArgumentException> { Route.ProjectPage("p1", NavDestination.Projects) }
    }

    @Test
    fun projectIdOfARouteIsTheProjectItBelongsTo() {
        assertEquals("p1", Route.ProjectPage("p1", NavDestination.Dashboard).projectIdOrNull)
        assertEquals("p1", Route.OrderDetail("o", "p1").projectIdOrNull)
        assertNull(Route.OrderDetail("o").projectIdOrNull)
        assertNull(Route.Page(NavDestination.Budget).projectIdOrNull)
    }

    @Test
    fun legacyListRoutesAreResolvedLaterNotParsedAsProjectPages() {
        assertEquals(Route.Page(NavDestination.Home), parseRoute("#/goals"), "the old goal list is gone")
        assertEquals(Route.Legacy(NavDestination.Tasks), parseRoute("#/tasks"))
        assertEquals(Route.Legacy(NavDestination.Tasks), parseRoute("#/runs"))
        assertEquals(Route.Legacy(NavDestination.Approvals), parseRoute("#/approvals"))
    }

    @Test
    fun legacyListResolvesToTheLastChosenProjectWhenItIsStillThere() {
        assertEquals(Route.ProjectPage("b", NavDestination.Orders), resolveLegacy(NavDestination.Orders, listOf("a", "b"), "b"))
    }

    @Test
    fun legacyListResolvesToTheOnlyProject() {
        assertEquals(Route.ProjectPage("a", NavDestination.Orders), resolveLegacy(NavDestination.Orders, listOf("a"), null))
    }

    @Test
    fun legacyListWithoutAProjectGoesToTheChooser() {
        assertEquals(Route.ProjectChooser(NavDestination.Orders), resolveLegacy(NavDestination.Orders, listOf("a", "b"), null))
        // 覚えていたプロジェクトが消えていたら、覚えを使わない。
        assertEquals(Route.ProjectChooser(NavDestination.Orders), resolveLegacy(NavDestination.Orders, listOf("a", "b"), "z"))
    }

    @Test
    fun legacyListWhenTheProjectListFailedUsesTheRememberedProject() {
        assertEquals(Route.ProjectPage("b", NavDestination.Memory), resolveLegacy(NavDestination.Memory, null, "b"))
        assertEquals(Route.ProjectChooser(NavDestination.Memory), resolveLegacy(NavDestination.Memory, null, null))
    }

    @Test
    fun chooserHashIsTheProjectList() {
        assertEquals("#/projects", Route.ProjectChooser(NavDestination.Orders).toHash())
    }

    @Test
    fun aDetailWithoutAProjectTakesTheCurrentProject() {
        val current = Route.ProjectPage("p1", NavDestination.Tasks)
        assertEquals(Route.RunDetail("r", "p1"), Route.RunDetail("r").withProjectOf(current))
        assertEquals(Route.RunDetail("r", "p1"), Route.RunDetail("r").withProjectOf(current))
        assertEquals(Route.OrderCycles("o", "p1"), Route.OrderCycles("o").withProjectOf(current))
    }

    @Test
    fun aDetailKeepsItsOwnProjectAndOtherRoutesAreUnchanged() {
        assertEquals(Route.RunDetail("r", "p2"), Route.RunDetail("r", "p2").withProjectOf(Route.ProjectPage("p1", NavDestination.Tasks)))
        assertEquals(Route.Page(NavDestination.Budget), Route.Page(NavDestination.Budget).withProjectOf(Route.ProjectPage("p1", NavDestination.Tasks)))
        assertEquals(Route.RunDetail("r"), Route.RunDetail("r").withProjectOf(Route.Page(NavDestination.Home)))
    }

    @Test
    fun switchingTheProjectKeepsThePageKind() {
        assertEquals(Route.ProjectPage("p2", NavDestination.Orders), Route.ProjectPage("p1", NavDestination.Orders).inProjectContext("p2"))
        assertEquals(Route.ProjectPage("p2", NavDestination.ProjectBudget), Route.ProjectPage("p1", NavDestination.ProjectBudget).inProjectContext("p2"))
    }

    @Test
    fun switchingFromAGlobalPageGoesToTheSamePageOrTheDashboard() {
        assertEquals(Route.ProjectPage("p2", NavDestination.Dashboard), Route.Page(NavDestination.Budget).inProjectContext("p2"))
        assertEquals(Route.ProjectPage("p2", NavDestination.Dashboard), Route.Page(NavDestination.Projects).inProjectContext("p2"))
        assertEquals(Route.ProjectPage("p2", NavDestination.Assignees), Route.Page(NavDestination.Assignees).inProjectContext("p2"))
        assertEquals(Route.ProjectPage("p2", NavDestination.Dashboard), Route.Invalid("#/x/y/z/w").inProjectContext("p2"))
    }

    @Test
    fun switchingFromADetailGoesToTheListOfThatKind() {
        assertEquals(Route.ProjectPage("p2", NavDestination.Tasks), Route.RunDetail("r", "p1").inProjectContext("p2"))
        assertEquals(Route.ProjectPage("p2", NavDestination.Orders), Route.OrderCycles("o", "p1").inProjectContext("p2"))
    }

    @Test
    fun breadcrumbOfAProjectPageIsProjectNameAndPage() {
        val names = mapOf("p1" to "基幹")
        val crumbs = Route.ProjectPage("p1", NavDestination.Tasks).breadcrumbs { names[it] }
        assertEquals(listOf("プロジェクト", "基幹", "タスク"), crumbs.map { it.label })
        assertEquals(Route.Page(NavDestination.Projects), crumbs[0].route)
        assertEquals(Route.ProjectPage("p1", NavDestination.Dashboard), crumbs[1].route)
        assertNull(crumbs[2].route)
    }

    @Test
    fun breadcrumbFallsBackToTheIdWhenTheNameIsNotKnown() {
        val crumbs = Route.ProjectPage("p1", NavDestination.Dashboard).breadcrumbs()
        assertEquals(listOf("プロジェクト", "p1", "ダッシュボード"), crumbs.map { it.label })
    }

    @Test
    fun breadcrumbOfAProjectDetailIsProjectPageAndDetail() {
        val names = mapOf("p1" to "基幹")
        val cycles = Route.OrderCycles("o", "p1").breadcrumbs { names[it] }
        assertEquals(listOf("プロジェクト", "基幹", "order", "o", "cycles"), cycles.map { it.label })
        assertEquals(Route.OrderDetail("o", "p1"), cycles[3].route)
    }

    @Test
    fun sidebarShowsTheGlobalTopLevelItemsInOrder() {
        val sections = sidebarSections()
        assertEquals(1, sections.size)
        assertEquals(null, sections.single().title)
        // トップレベルは Root Operation (Activity の木) と独立した Plans のみ (docs/design/19 §3.0)。
        // 計画 (Plans) は親を持たない独立した計画空間 (docs/design/20 §1)。Plan 以外はすべて Activity 配下。
        assertEquals(
            listOf(NavDestination.Activities, NavDestination.Plans),
            sections.single().items.map { it.dest },
        )
        assertTrue(sections.single().items.all { it.target == Route.Page(it.dest) })
        assertEquals("Root Operation", sections.single().items.first().label, "the Activity tree is the Root Operation")
    }

    @Test
    fun projectLinksAreTheProjectPagesWithoutTheDashboard() {
        val links = projectLinkTargets("p1")
        assertEquals(NavDestination.projectPages - NavDestination.Dashboard, links.map { it.dest })
        assertTrue(links.all { it.target == Route.ProjectPage("p1", it.dest) })
    }

    @Test
    fun activityProjectLinksOpenExistingProjectPagesFromActivityContext() {
        val links = activityProjectLinks("p1")
        assertEquals(NavDestination.Dashboard, links.first().dest)
        assertTrue(links.any { it.dest == NavDestination.Tasks })
        assertTrue(links.any { it.dest == NavDestination.Revisions })
        assertTrue(links.any { it.dest == NavDestination.ProjectBudget })
        assertTrue(links.any { it.dest == NavDestination.ProjectSettings })
        assertTrue(links.none { it.dest in retiredProjectPages })
        assertTrue(links.all { it.target == Route.ProjectPage("p1", it.dest) })
    }

    @Test
    fun projectLinksForOmitsRetiredScreens() {
        assertEquals(setOf(NavDestination.Orders, NavDestination.Approvals), retiredProjectPages)
        val links = projectLinksFor("p1")
        assertTrue(links.none { it.dest in retiredProjectPages })
        assertTrue(links.any { it.dest == NavDestination.Operations })
        assertTrue(links.any { it.dest == NavDestination.Memory })
        assertTrue(projectLinksFor("unassigned").none { it.dest in retiredProjectPages })
        assertTrue(projectLinksFor("unassigned").any { it.dest == NavDestination.Tasks })
    }
}
