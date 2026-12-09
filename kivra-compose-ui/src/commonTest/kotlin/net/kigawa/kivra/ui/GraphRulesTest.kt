package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyBinding
import net.kigawa.kivra.ui.api.ApiHierarchyEntityRef
import net.kigawa.kivra.ui.api.ApiHierarchyMessage
import kotlin.test.Test
import kotlin.test.assertEquals

class GraphRulesTest {

    private fun message(id: String, from: String, to: String, fromKind: String = "ACTIVITY", toKind: String = "ACTIVITY") =
        ApiHierarchyMessage(
            id = id,
            sender = ApiHierarchyEntityRef(fromKind, from),
            recipient = ApiHierarchyEntityRef(toKind, to),
            type = "REPORT",
            content = "b",
            conversationId = "c",
            replyToId = null,
            createdAt = "2026-12-09T00:00:00Z",
        )

    @Test
    fun messageEdgesNeedBothEndsInTheSet() {
        val rows = listOf(
            message("m1", "a", "b"),
            message("m2", "b", "a"),
            message("m3", "a", "a"),
            message("m4", "a", "outside"),
            message("m5", "o1", "b", fromKind = "ORDER"),
        )
        assertEquals(
            listOf(GraphEdge("a", "b"), GraphEdge("b", "a")),
            messageEdges(rows, setOf("a", "b")),
        )
    }

    @Test
    fun bindingEdgesFollowGrantersInTheSet() {
        val bindings = listOf(
            ApiHierarchyBinding(ApiHierarchyEntityRef("ACTIVITY", "parent"), "grant", emptyList()),
            ApiHierarchyBinding(ApiHierarchyEntityRef("ACTIVITY", "parent"), "grant", emptyList()),
            ApiHierarchyBinding(ApiHierarchyEntityRef("ORDER", "o"), "grant", emptyList()),
            ApiHierarchyBinding(ApiHierarchyEntityRef("ACTIVITY", "child"), "grant", emptyList()),
        )
        assertEquals(
            listOf(GraphEdge("parent", "child")),
            bindingEdges(bindings, "child", setOf("parent", "child")),
        )
    }
}
