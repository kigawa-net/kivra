package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun activity(id: String, parentId: String? = null, name: String = id) =
    ApiHierarchyActivity(id, parentId, "AI", name, "", "Manual", 0, "ACTIVE")

/** Activity Graph の配置 (深さ×順序)。 */
class HierarchyGraphRulesTest {
    @Test
    fun emptyIsEmpty() {
        val layout = layoutActivityGraph(emptyList())
        assertTrue(layout.positions.isEmpty())
        assertTrue(layout.edges.isEmpty())
        assertEquals(0, layout.columns)
        assertEquals(0, layout.rows)
    }

    @Test
    fun singleRootIsAtOrigin() {
        val layout = layoutActivityGraph(listOf(activity("a")))
        assertEquals(GraphPoint(0, 0), layout.positions["a"])
        assertTrue(layout.edges.isEmpty())
        assertEquals(1, layout.columns)
        assertEquals(1, layout.rows)
    }

    @Test
    fun chainGoesDownTheColumns() {
        val layout = layoutActivityGraph(
            listOf(activity("c", "b"), activity("a"), activity("b", "a")),
        )
        assertEquals(GraphPoint(0, 0), layout.positions["a"])
        assertEquals(GraphPoint(1, 0), layout.positions["b"])
        assertEquals(GraphPoint(2, 0), layout.positions["c"])
        assertEquals(listOf(GraphEdge("a", "b"), GraphEdge("b", "c")), layout.edges)
        assertEquals(3, layout.columns)
    }

    @Test
    fun siblingsGetTheirOwnRowsAndTheParentSitsBetweenThem() {
        val layout = layoutActivityGraph(
            listOf(activity("root"), activity("b", "root"), activity("a", "root")),
        )
        // 子は名前順 (a, b)。
        assertEquals(GraphPoint(1, 0), layout.positions["a"])
        assertEquals(GraphPoint(1, 1), layout.positions["b"])
        assertEquals(GraphPoint(0, 0), layout.positions["root"])
        assertEquals(2, layout.rows)
    }

    @Test
    fun orphanWhoseParentIsMissingIsARoot() {
        val layout = layoutActivityGraph(listOf(activity("a"), activity("orphan", "gone")))
        assertEquals(GraphPoint(0, 0), layout.positions["a"])
        assertEquals(GraphPoint(0, 1), layout.positions["orphan"])
        assertTrue(layout.edges.isEmpty())
    }

    @Test
    fun separateTreesStackVertically() {
        val layout = layoutActivityGraph(
            listOf(activity("r1"), activity("c1", "r1"), activity("r2")),
        )
        assertEquals(GraphPoint(0, 0), layout.positions["r1"])
        assertEquals(GraphPoint(1, 0), layout.positions["c1"])
        assertEquals(GraphPoint(0, 1), layout.positions["r2"])
        assertEquals(2, layout.rows)
    }
}
