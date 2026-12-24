package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InspectorRulesTest {

    @Test
    fun showsInspectorNeedsOpenAndWideScreen() {
        val open = ShellLayout(inspectorVisible = true)
        assertTrue(showsInspector(open, 1400f))
        assertTrue(showsInspector(open, INSPECTOR_MIN_WIDTH_DP))
        assertFalse(showsInspector(open, INSPECTOR_MIN_WIDTH_DP - 1f), "narrow screens hide the inspector")
        assertFalse(showsInspector(open.toggleInspector(), 1400f), "a closed inspector stays hidden")
    }

    @Test
    fun taskInspectorShowsItsHierarchyAndLinks() {
        val content = inspectorOf(Route.HierarchyTaskDetail("a1", "o1", "t1"))!!
        assertEquals("Task", content.title)
        assertEquals(
            mapOf("Task ID" to "t1", "Order ID" to "o1", "Activity ID" to "a1"),
            content.rows.associate { it.label to it.value },
        )
        assertEquals(
            listOf(Route.HierarchyOrderDetail("a1", "o1"), Route.ActivityDetail("a1")),
            content.links.map { it.target },
        )
    }

    @Test
    fun orderAndActivityInspectorsLinkToTheirParent() {
        val order = inspectorOf(Route.HierarchyOrderDetail("a1", "o1"))!!
        assertEquals("Order", order.title)
        assertEquals(listOf(Route.ActivityDetail("a1")), order.links.map { it.target })

        val activity = inspectorOf(Route.ActivityDetail("a1"))!!
        assertEquals("Activity", activity.title)
        assertEquals(listOf(InspectorRow("ID", "a1")), activity.rows)
    }

    @Test
    fun planInspectorDoesNotLinkToProjects() {
        val revision = inspectorOf(Route.PlanRevision("p1", "r1"))!!
        assertEquals("Plan Revision", revision.title)
        assertEquals(listOf(Route.PlanDetail("p1")), revision.links.map { it.target })
        assertTrue(revision.links.none { it.target.projectIdOrNull != null }, "plans are independent of projects")

        val invitation = inspectorOf(Route.PlanInvitation("i1"))!!
        assertEquals("招待", invitation.title)
        assertEquals(listOf(Route.Page(NavDestination.Plans)), invitation.links.map { it.target })
    }

    @Test
    fun projectInspectorUsesTheProjectNameAndPage() {
        val content = inspectorOf(Route.ProjectPage("p1", NavDestination.Dashboard)) { "Kivra" }!!
        assertEquals("プロジェクト", content.title)
        assertEquals(
            mapOf("名前" to "Kivra", "ID" to "p1", "ページ" to "ダッシュボード"),
            content.rows.associate { it.label to it.value },
        )
        // 名前が読めないときは id をそのまま出す。
        val unknown = inspectorOf(Route.ProjectPage("p1", NavDestination.Dashboard))!!
        assertEquals("p1", unknown.rows.first { it.label == "名前" }.value)
    }

    @Test
    fun runInspectorShowsTheProjectWhenPresent() {
        val content = inspectorOf(Route.RunDetail("r1", "p1")) { "Kivra" }!!
        assertEquals("Run", content.title)
        assertEquals(mapOf("Run ID" to "r1", "プロジェクト" to "Kivra"), content.rows.associate { it.label to it.value })
        assertEquals(listOf(Route.ProjectPage("p1", NavDestination.Dashboard)), content.links.map { it.target })
    }

    @Test
    fun listsAndInvalidRoutesHaveNoInspector() {
        assertNull(inspectorOf(Route.Page(NavDestination.Home)))
        assertNull(inspectorOf(Route.Page(NavDestination.Activities)))
        assertNull(inspectorOf(Route.Page(NavDestination.Plans)))
        assertNull(inspectorOf(Route.Invalid("#/x")))
    }
}
