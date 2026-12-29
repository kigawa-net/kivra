package net.kigawa.kivra.ui

import androidx.compose.ui.graphics.Color
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiHierarchyOrder
import net.kigawa.kivra.ui.api.ApiHierarchyTask
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ActivityTreeRulesTest {

    private fun activity(id: String, parentId: String? = null, type: String = "AI") = ApiHierarchyActivity(
        id = id, parentId = parentId, type = type, name = id, description = "",
        operationKind = "noop", operationConfig = emptyMap(), revision = 0, status = "ACTIVE",
    )

    private fun order(id: String, parentId: String? = null, activityId: String = "a1") = ApiHierarchyOrder(
        id = id, activityId = activityId, parentId = parentId, title = id, description = "", revision = 0, status = "IN_PROGRESS",
    )

    private fun task(id: String, parentId: String? = null, orderId: String = "o1") = ApiHierarchyTask(
        id = id, orderId = orderId, parentId = parentId, title = id, description = "", revision = 0, status = "PENDING",
    )

    @Test
    fun activityTypesHaveDistinctColors() {
        assertEquals(Color(0xFF2563EB), activityTypeColor("USER"))
        assertEquals(Color(0xFF818CF8), activityTypeColor("AI"))
        assertEquals(Color(0xFFD97706), activityTypeColor("SYSTEM"))
        assertEquals(Color(0xFF64748B), activityTypeColor("OTHER"))
        assertEquals("USER", activityTypeLabel("USER"))
        assertEquals("AI", activityTypeLabel("AI"))
        assertEquals("SYSTEM", activityTypeLabel("SYSTEM"))
    }

    @Test
    fun activityTreeIsRecursiveFromTheRoot() {
        val rows = activityTreeRows(
            listOf(
                activity("root"),
                activity("a1", "root"),
                activity("a2", "a1"),
                activity("b1", "root"),
                activity("orphan", "missing"),
            ),
        )
        assertEquals(listOf("root" to 0, "a1" to 1, "a2" to 2, "b1" to 1, "orphan" to 0), rows.map { it.activity.id to it.level })
    }

    @Test
    fun cyclesDoNotLoopForever() {
        val rows = activityTreeRows(listOf(activity("x", "y"), activity("y", "x")))
        assertEquals(listOf("x" to 0, "y" to 1), rows.map { it.activity.id to it.level })
    }

    @Test
    fun orderTreeAndTaskTreeAreSeparateAndSupportSubtrees() {
        val orders = listOf(order("o1"), order("o2", "o1"), order("o3", "o2"))
        assertEquals(listOf("o1" to 0, "o2" to 1, "o3" to 2), hierarchyOrderTreeRows(orders).map { it.id to it.level })
        assertEquals(listOf("o2" to 0, "o3" to 1), hierarchyOrderTreeRows(orders, underId = "o2").map { it.id to it.level })

        val tasks = listOf(task("t1"), task("t2", "t1"), task("t3", "t2"))
        assertEquals(listOf("t1" to 0, "t2" to 1, "t3" to 2), hierarchyTaskTreeRows(tasks).map { it.id to it.level })
        assertEquals(listOf("t2" to 0, "t3" to 1), hierarchyTaskTreeRows(tasks, underId = "t2").map { it.id to it.level })
        // 別の木のノードは部分木に混ざらない。
        assertTrue(hierarchyOrderTreeRows(orders, underId = "t1").isEmpty())
    }

    @Test
    fun rootActivityIsDeterministicAndUsesTheTopOfTheVisibleTree() {
        assertNull(rootActivityOf(emptyList()))
        // 通常モードの一覧は選択中 User Activity の部分木だけ。親が一覧に無い最上位を Root として選ぶ。
        assertEquals("child", rootActivityOf(listOf(activity("child", "root")))?.id)
        assertEquals(
            "selected",
            rootActivityOf(listOf(activity("selected", "outside-root"), activity("grandchild", "selected")))?.id,
        )
        val first = activity("Root A")
        val second = activity("root-b")
        assertEquals("Root A", rootActivityOf(listOf(activity("child", "root-b"), second, first))?.name)
        // 同名のときは ID の順で決める (サーバーの一覧順に依存しない)。
        assertEquals(
            "a1",
            rootActivityOf(listOf(activity("same", parentId = null).copy(id = "a2"), activity("same", parentId = null).copy(id = "a1")))?.id,
        )
    }

    @Test
    fun activityContextIdComesFromTheRoute() {
        assertEquals("a1", activityContextIdOf(Route.ActivityDetail("a1")))
        assertEquals("a1", activityContextIdOf(Route.HierarchyOrderDetail("a1", "o1")))
        assertEquals("a1", activityContextIdOf(Route.HierarchyTaskDetail("a1", "o1", "t1")))
        assertEquals("a1", activityContextIdOf(Route.HierarchyRunDetail("a1", "o1", "t1", "r1")))
        assertEquals(null, activityContextIdOf(Route.Page(NavDestination.Plans)))
    }
}
