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
    fun `polling interval is validated at the bounds`() {
        fun polling(vararg config: Pair<String, String>) =
            OperationDefinition(kind = OperationKind.Polling.name, config = mapOf(*config))
        assertEquals(allowed(), validateOperationConfig(polling()))
        assertEquals(allowed(), validateOperationConfig(polling("intervalSeconds" to "5")))
        assertEquals(allowed(), validateOperationConfig(polling("intervalSeconds" to "300")))
        assertEquals(allowed(), validateOperationConfig(polling("intervalSeconds" to "3600")))
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            validateOperationConfig(polling("intervalSeconds" to "abc")),
        )
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            validateOperationConfig(polling("intervalSeconds" to "0")),
            "non-positive is never a poll interval",
        )
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            validateOperationConfig(polling("intervalSeconds" to "4")),
            "below 5s would busy-loop",
        )
        assertEquals(
            refused(Refusal.INVALID_MODIFICATION),
            validateOperationConfig(polling("intervalSeconds" to "3601")),
        )
        // polling 以外は検証しない
        assertEquals(
            allowed(),
            validateOperationConfig(OperationDefinition(kind = "agent-loop", config = mapOf("intervalSeconds" to "abc"))),
        )
        assertEquals(
            allowed(),
            validateOperationConfig(OperationDefinition(kind = OperationKind.Manual.name, config = mapOf("x" to "y"))),
        )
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
    fun `reactive acknowledge operation marks receipt delivered`() = runBlocking {
        val deliveries = InMemoryMessageDeliveryStore()
        val messages = MessageService(InMemoryMessageStore(), deliveries)
        assertEquals(allowed(), messages.send(message(), MessageRelation()))
        assertEquals(DeliveryStatus.QUEUED, deliveries.get(MessageId("m"))?.status)
        val controller = OperationController(
            mapOf(OperationKind.Reactive.name to ReactiveAcknowledgeOperation(messages)),
        )
        assertEquals(allowed(), controller.onMessage(activity("reactive"), message()))
        assertEquals(DeliveryStatus.DELIVERED, deliveries.get(MessageId("m"))?.status)
        // execute 側は空でも成功する (reactive は Message 駆動)
        assertEquals(allowed(), controller.execute(activity("reactive")))
        // manual は標準のまま passive
        assertEquals(allowed(), OperationController().execute(activity("manual")))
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
