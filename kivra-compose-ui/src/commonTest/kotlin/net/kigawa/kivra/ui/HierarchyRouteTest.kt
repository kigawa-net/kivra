package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Hierarchy の route と path (docs/design/19 §3)。projectId は持たない。 */
class HierarchyRouteTest {
    @Test
    fun activitiesListIsAGlobalPage() {
        assertEquals(Route.Page(NavDestination.Activities), parseRoute("#/activities"))
        assertEquals("#/activities", Route.Page(NavDestination.Activities).toHash())
    }

    @Test
    fun activityDetailRoundTrips() {
        val route = Route.ActivityDetail("a1")
        assertEquals(route, parseRoute("#/activities/a1"))
        assertEquals(route, parseRoute(route.toHash()))
        assertEquals("#/activities/a1", route.toHash())
        assertEquals(NavDestination.Activities, route.nav)
        assertEquals(null, route.projectIdOrNull)
    }

    @Test
    fun hierarchyOrderDetailRoundTrips() {
        val route = Route.HierarchyOrderDetail("a1", "o1")
        assertEquals(route, parseRoute("#/activities/a1/orders/o1"))
        assertEquals(route, parseRoute(route.toHash()))
        assertEquals("#/activities/a1/orders/o1", route.toHash())
    }

    @Test
    fun hierarchyTaskDetailRoundTrips() {
        val route = Route.HierarchyTaskDetail("a1", "o1", "t1")
        assertEquals(route, parseRoute("#/activities/a1/orders/o1/tasks/t1"))
        assertEquals(route, parseRoute(route.toHash()))
        assertEquals("#/activities/a1/orders/o1/tasks/t1", route.toHash())
    }

    @Test
    fun hierarchyRunDetailRoundTrips() {
        val route = Route.HierarchyRunDetail("a1", "o1", "t1", "r1")
        assertEquals(route, parseRoute("#/activities/a1/orders/o1/tasks/t1/runs/r1"))
        assertEquals(route, parseRoute(route.toHash()))
        assertEquals("#/activities/a1/orders/o1/tasks/t1/runs/r1", route.toHash())
        assertEquals(NavDestination.Activities, route.nav)
        assertEquals(null, route.projectIdOrNull)
        assertEquals(
            listOf("Activity", "Activity", "Order", "Task", "Run"),
            route.breadcrumbs().map { it.label },
        )
        assertEquals(
            listOf("Activity", "Kivra 開発", "OIDC 対応", "トークン検証", "Run"),
            route.breadcrumbsWithNames(entityName = { id ->
                when (id) {
                    "a1" -> "Kivra 開発"
                    "o1" -> "OIDC 対応"
                    "t1" -> "トークン検証"
                    else -> null
                }
            }).map { it.label },
        )
    }

    @Test
    fun brokenHierarchyHashesAreInvalid() {
        assertTrue(parseRoute("#/activities/%ZZ") is Route.Invalid)
        assertTrue(parseRoute("#/activities/a1/orders/%ZZ") is Route.Invalid)
        assertTrue(parseRoute("#/activities/a1/orders/o1/tasks") is Route.Invalid)
        assertTrue(parseRoute("#/activities/a1/orders/o1/tasks/t1/runs") is Route.Invalid)
        assertTrue(parseRoute("#/activities/a1/orders/o1/tasks/t1/runs/%ZZ") is Route.Invalid)
        assertTrue(parseRoute("#/activities/a1/extra") is Route.Invalid)
    }

    @Test
    fun hierarchyRoutesStayGlobalWhenSwitchingProjects() {
        val current = Route.ProjectPage("p1", NavDestination.Tasks)
        assertEquals(Route.ActivityDetail("a1"), Route.ActivityDetail("a1").withProjectOf(current))
        // Hierarchy は project 配下に無いので、プロジェクト切替ではダッシュボードへ。
        assertEquals(
            Route.ProjectPage("p1", NavDestination.Dashboard),
            Route.ActivityDetail("a1").inProjectContext("p1"),
        )
    }

    @Test
    fun hierarchyApiPaths() {
        assertEquals("/api/hierarchy/activities", HierarchyApi.activities())
        assertEquals("/api/hierarchy/activities?parentId=a1", HierarchyApi.activities("a1"))
        assertEquals("/api/hierarchy/activities/a1", HierarchyApi.activity("a1"))
        assertEquals("/api/hierarchy/orders?activityId=a1", HierarchyApi.orders("a1"))
        assertEquals("/api/hierarchy/orders/o1", HierarchyApi.order("o1"))
        assertEquals("/api/hierarchy/tasks?orderId=o1", HierarchyApi.tasks("o1"))
        assertEquals("/api/hierarchy/tasks/t1", HierarchyApi.task("t1"))
    }

    @Test
    fun hierarchyCommsApiPaths() {
        assertEquals(
            "/api/hierarchy/messages?recipientKind=ACTIVITY&recipientId=a1",
            HierarchyApi.messagesForRecipient("ACTIVITY", "a1"),
        )
        assertEquals("/api/hierarchy/messages", HierarchyApi.messages())
        assertEquals("/api/hierarchy/modifications/r1", HierarchyApi.modification("r1"))
        assertEquals("/api/hierarchy/modifications/r1/revisions", HierarchyApi.modificationRevisions("r1"))
        assertEquals("/api/hierarchy/modifications/r1/decide", HierarchyApi.modificationDecide("r1"))
        assertEquals("/api/hierarchy/modifications/r1/apply", HierarchyApi.modificationApply("r1"))
        assertEquals("/api/hierarchy/modifications", HierarchyApi.modifications())
    }

    @Test
    fun hierarchyLabels() {
        assertEquals("Activity", hierarchyEntityKindText("ACTIVITY"))
        assertEquals("報告", hierarchyMessageTypeText("REPORT"))
        assertEquals("承認待ち", hierarchyModificationStatusText("REQUESTED").label)
        assertEquals("適用済み", hierarchyModificationStatusText("APPLIED").label)
        assertEquals("UNKNOWN_X", hierarchyMessageTypeText("UNKNOWN_X"))
        assertTrue(isHierarchyId("a1"))
        assertTrue(!isHierarchyId(""))
        assertTrue(!isHierarchyId("a b"))
    }
}
