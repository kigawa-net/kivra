package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TreeLayoutTest {
    @Test
    fun emptyAndSingleNode() {
        assertEquals(emptyMap(), layoutActivityTree(emptyList()))
        assertEquals(mapOf("a" to TreePoint(0, 0)), layoutActivityTree(listOf("a" to null)))
    }

    @Test
    fun chainSharesOneRowWithGrowingDepth() {
        val pos = layoutActivityTree(listOf("a" to null, "b" to "a", "c" to "b"))
        assertEquals(TreePoint(0, 0), pos["a"])
        assertEquals(TreePoint(1, 0), pos["b"])
        assertEquals(TreePoint(2, 0), pos["c"])
    }

    @Test
    fun parentSitsBetweenFirstAndLastChild() {
        val pos = layoutActivityTree(
            listOf("root" to null, "l1" to "root", "mid" to "root", "m1" to "mid", "m2" to "mid"),
        )
        assertEquals(TreePoint(1, 0), pos["l1"])
        assertEquals(TreePoint(2, 1), pos["m1"])
        assertEquals(TreePoint(2, 2), pos["m2"])
        assertEquals(TreePoint(1, 1), pos["mid"])
        assertEquals(TreePoint(0, 0), pos["root"])
    }

    @Test
    fun multipleRootsContinueRows() {
        val pos = layoutActivityTree(listOf("a" to null, "b" to null, "c" to "b"))
        assertEquals(TreePoint(0, 0), pos["a"])
        assertEquals(TreePoint(0, 1), pos["b"])
        assertEquals(TreePoint(1, 1), pos["c"])
    }

    @Test
    fun orphanWithUnknownParentIsARoot() {
        val pos = layoutActivityTree(listOf("a" to "missing", "b" to null))
        assertEquals(TreePoint(0, 0), pos["a"])
        assertEquals(TreePoint(0, 1), pos["b"])
    }

    @Test
    fun childOrderFollowsInputOrder() {
        val pos = layoutActivityTree(listOf("r" to null, "second" to "r", "first" to "r"))
        assertTrue(pos["second"]!!.row < pos["first"]!!.row, "input order, not name order")
    }

    @Test
    fun cycleTerminates() {
        val pos = layoutActivityTree(listOf("a" to "b", "b" to "a"))
        assertEquals(setOf("a", "b"), pos.keys)
    }
}
