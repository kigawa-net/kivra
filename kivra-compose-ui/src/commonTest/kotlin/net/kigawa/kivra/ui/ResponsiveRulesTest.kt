package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResponsiveRulesTest {

    @Test
    fun paneLayoutFollowsWidthBreakpoints() {
        // スマートフォン (320〜480 CSS px) は 1 ペイン。
        listOf(320f, 360f, 375f, 390f, 414f, 480f, 599f).forEach {
            assertEquals(PaneLayout.SINGLE, paneLayoutFor(it), "width=$it")
            assertTrue(isPhoneWidth(it))
        }
        // タブレットは 2 ペイン。
        listOf(600f, 768f, 820f, 1023f).forEach {
            assertEquals(PaneLayout.TWO, paneLayoutFor(it), "width=$it")
            assertFalse(isPhoneWidth(it))
        }
        // PC は 3 ペイン (既存の 1024dp 境界を維持)。
        listOf(1024f, 1280f, 1440f, 1920f).forEach {
            assertEquals(PaneLayout.THREE, paneLayoutFor(it), "width=$it")
        }
    }

    @Test
    fun phoneUsesMobileNavigationAndSheetInspector() {
        assertEquals(ExplorerPresentation.MOBILE_SCREEN, explorerPresentationFor(390f))
        assertEquals(ExplorerPresentation.PERMANENT, explorerPresentationFor(768f))
        assertEquals(ExplorerPresentation.PERMANENT, explorerPresentationFor(1280f))
        assertEquals(InspectorPresentation.SHEET, inspectorPresentationFor(390f))
        assertEquals(InspectorPresentation.SHEET, inspectorPresentationFor(768f))
        assertEquals(InspectorPresentation.PANE, inspectorPresentationFor(1024f))
    }

    @Test
    fun permanentPanesAreHiddenOnPhoneAndRespectToggles() {
        val open = ShellLayout()
        val hidden = ShellLayout(explorerVisible = false, inspectorVisible = false)
        // 1 ペインでは開閉設定に関係なく常設サイドバー/Inspector を出さない。
        assertFalse(showsPermanentExplorer(open, 360f))
        assertFalse(showsInspectorPane(open, 360f))
        // 2 ペインはサイドバーだけ常設。Inspector はシート。
        assertTrue(showsPermanentExplorer(open, 768f))
        assertFalse(showsPermanentExplorer(hidden, 768f))
        assertFalse(showsInspectorPane(open, 768f))
        // 3 ペインは従来どおり両方出す (設定に従う)。
        assertTrue(showsPermanentExplorer(open, 1280f))
        assertTrue(showsInspectorPane(open, 1280f))
        assertFalse(showsInspectorPane(hidden, 1280f))
    }

    @Test
    fun detailRowsStackOnlyOnNarrowWidths() {
        assertTrue(detailRowStacks(320f))
        assertTrue(detailRowStacks(328f))
        assertFalse(detailRowStacks(390f))
        assertFalse(detailRowStacks(1280f))
        assertEquals(48, TOUCH_TARGET_MIN_DP)
    }

    @Test
    fun parentRouteFollowsTheHierarchyAndPlans() {
        assertEquals(
            Route.HierarchyTaskDetail("a1", "o1", "t1"),
            parentRouteOf(Route.HierarchyRunDetail("a1", "o1", "t1", "r1")),
        )
        assertEquals(
            Route.HierarchyOrderDetail("a1", "o1"),
            parentRouteOf(Route.HierarchyTaskDetail("a1", "o1", "t1")),
        )
        assertEquals(Route.ActivityDetail("a1"), parentRouteOf(Route.HierarchyOrderDetail("a1", "o1")))
        assertEquals(Route.Page(NavDestination.Activities), parentRouteOf(Route.ActivityDetail("a1")))
        assertEquals(Route.Page(NavDestination.Activities), parentRouteOf(Route.HierarchyModificationDetail("m1")))
        assertEquals(Route.Page(NavDestination.Plans), parentRouteOf(Route.PlanDetail("p1")))
        assertEquals(Route.PlanDetail("p1"), parentRouteOf(Route.PlanRevision("p1", "r1")))
        assertEquals(Route.Page(NavDestination.Plans), parentRouteOf(Route.PlanNew))
        assertEquals(
            Route.ProjectPage("prj1", NavDestination.Revisions),
            parentRouteOf(Route.PlanReplan("prj1")),
        )
        assertEquals(
            Route.ProjectPage("prj1", NavDestination.Dashboard),
            parentRouteOf(Route.ProjectPage("prj1", NavDestination.Tasks)),
        )
        // トップレベルには親を返さない。
        assertNull(parentRouteOf(Route.Page(NavDestination.Activities)))
        assertNull(parentRouteOf(Route.Page(NavDestination.Plans)))
    }
}
