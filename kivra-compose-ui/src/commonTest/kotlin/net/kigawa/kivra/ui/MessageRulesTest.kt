package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyEntityRef
import net.kigawa.kivra.ui.api.ApiHierarchyMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MessageRulesTest {

    private fun message(id: String, senderId: String, conversation: String, at: String) = ApiHierarchyMessage(
        id = id,
        sender = ApiHierarchyEntityRef("ACTIVITY", senderId),
        recipient = ApiHierarchyEntityRef("ACTIVITY", "viewer"),
        type = "REPORT",
        content = "body $id",
        conversationId = conversation,
        replyToId = null,
        createdAt = at,
    )

    @Test
    fun textRejectsBlankAndOverLimit() {
        assertEquals("入力してください。", messageTextError("  "))
        assertEquals("256 文字以内で入力してください。", messageTextError("x".repeat(257)))
        assertNull(messageTextError("x".repeat(256)))
        assertNull(messageTextError("hello"))
    }

    @Test
    fun conversationsAreNewestFirstAndDistinct() {
        val rows = listOf(
            message("m1", "a", "c1", "2026-12-09T10:00:00Z"),
            message("m2", "b", "c2", "2026-12-09T11:00:00Z"),
            message("m3", "a", "c1", "2026-12-09T12:00:00Z"),
        )
        assertEquals(listOf("c1", "c2"), conversationIdsOf(rows))
    }

    @Test
    fun chatOrderIsOldestFirst() {
        val rows = listOf(
            message("m2", "b", "c1", "2026-12-09T11:00:00Z"),
            message("m1", "a", "c1", "2026-12-09T10:00:00Z"),
        )
        assertEquals(listOf("m1", "m2"), sortMessagesByTime(rows).map { it.id })
    }

    @Test
    fun directionNeedsBothKindAndId() {
        val sent = message("m1", "viewer", "c1", "2026-12-09T10:00:00Z")
        assertEquals("送信", messageDirectionOf(sent, "ACTIVITY", "viewer"))
        assertEquals("受信", messageDirectionOf(sent, "ORDER", "viewer"))
        assertEquals("受信", messageDirectionOf(sent, "ACTIVITY", "other"))
    }

    @Test
    fun listLimitMatchesTheServer() {
        assertEquals(50, MESSAGE_LIST_LIMIT)
    }
}
