package net.kigawa.kivra.core.hierarchy

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class OperationsTest {
    private fun activity(kind: String) = Activity(
        id = ActivityId("a"),
        parentId = null,
        type = ActivityType.SYSTEM,
        name = "a",
        description = "",
        operation = OperationDefinition(kind = kind),
        domainBindPerms = emptySet(),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )

    private fun message() = Message(
        id = MessageId("m"),
        sender = EntityRef.Activity(ActivityId("other")),
        recipient = EntityRef.Activity(ActivityId("a")),
        type = MessageType.NOTIFY,
        content = "hi",
        conversationId = ConversationId("c"),
        replyToId = null,
        createdAt = Instant.parse("2026-12-08T00:00:00Z"),
    )

    @Test
    fun `well-known kinds parse and custom passes through`() {
        assertEquals(OperationKind.Noop, OperationKind.parse("noop"))
        assertEquals(OperationKind.Manual, OperationKind.parse("manual"))
        assertEquals(OperationKind.Polling, OperationKind.parse("polling"))
        assertEquals(OperationKind.Reactive, OperationKind.parse("reactive"))
        assertEquals(OperationKind.Custom("agent-loop"), OperationKind.parse("agent-loop"))
        assertFailsWith<IllegalArgumentException> { OperationKind.parse(" ") }
        assertFailsWith<IllegalArgumentException> { OperationKind.Custom(" ") }
        assertTrue(OperationKind.wellKnown.containsAll(listOf("noop", "manual", "polling", "reactive")))
    }

    @Test
    fun `noop executes and unknown refuses`() = runBlocking {
        val controller = OperationController()
        assertEquals(allowed(), controller.execute(activity("noop")))
        assertEquals(allowed(), controller.onMessage(activity("noop"), message()))
        assertEquals(allowed(), controller.execute(activity("manual")), "manual is passive: a tick does nothing")
        assertEquals(allowed(), controller.execute(activity("reactive")))
        assertEquals(refused(Refusal.UNKNOWN_OPERATION), controller.onMessage(activity("polling"), message()))
        assertEquals(refused(Refusal.UNKNOWN_OPERATION), controller.execute(activity("agent-loop")))
    }

    @Test
    fun `polling runs with an injected handler`() = runBlocking {
        var executed = 0
        val polling = object : ActivityOperation {
            override suspend fun execute(context: ActivityContext) { executed++ }
            override suspend fun onMessage(context: ActivityContext, message: Message) = Unit
        }
        val controller = OperationController(mapOf(OperationKind.Polling.name to polling))
        assertEquals(allowed(), controller.execute(activity("polling")))
        assertEquals(1, executed)
    }

    @Test
    fun `a throwing handler refuses fail-closed`() = runBlocking {
        val failing = object : ActivityOperation {
            override suspend fun execute(context: ActivityContext): Nothing = throw IllegalStateException("boom")
            override suspend fun onMessage(context: ActivityContext, message: Message): Nothing = throw IllegalStateException("boom")
        }
        val controller = OperationController(mapOf("failing" to failing))
        assertEquals(refused(Refusal.UNKNOWN_OPERATION), controller.execute(activity("failing")))
        assertEquals(refused(Refusal.UNKNOWN_OPERATION), controller.onMessage(activity("failing"), message()))
    }
}
