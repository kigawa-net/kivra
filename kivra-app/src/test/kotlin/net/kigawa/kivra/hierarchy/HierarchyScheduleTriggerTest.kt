package net.kigawa.kivra.hierarchy

import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import net.kigawa.kivra.core.JobRef
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityContext
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.ActivityOperation
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.InMemoryActivityStore
import net.kigawa.kivra.core.hierarchy.Message
import net.kigawa.kivra.core.hierarchy.OperationController
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.scheduler.ScheduleTrigger
import net.kigawa.kivra.scheduler.ScheduleTriggerKind

class HierarchyScheduleTriggerTest {
    private fun activity(id: String) = Activity(
        id = ActivityId(id),
        parentId = null,
        type = ActivityType.SYSTEM,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "polling"),
        domainBindPerms = emptySet(),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )

    @Test
    fun `a trigger ticks the poller and runs polling activities`() {
        val store = InMemoryActivityStore()
        ActivityManager(store).create(activity("root-poll"))
        val executed = mutableListOf<String>()
        val handler = object : ActivityOperation {
            override suspend fun execute(context: ActivityContext) {
                executed.add(context.activityId.value)
            }

            override suspend fun onMessage(context: ActivityContext, message: Message) = Unit
        }
        val poller = HierarchyPoller(
            store, OperationController(mapOf("polling" to handler)), Duration.ofSeconds(60), Clock.systemUTC(),
        )
        val sink = HierarchyScheduleTrigger(poller)
        runBlocking {
            sink.onTrigger(ScheduleTrigger(JobRef("test-env-hierarchy-poll"), Instant.now(), ScheduleTriggerKind.TICK))
        }
        assertEquals(listOf("root-poll"), executed)
        assertEquals(1, poller.health.lastExecuted)
        assertTrue(poller.health.lastTickAt != null)
    }

    @Test
    fun `a trigger with an unwired handler ticks without throwing`() {
        val store = InMemoryActivityStore()
        ActivityManager(store).create(activity("root-poll"))
        val poller = HierarchyPoller(store, OperationController(), Duration.ofSeconds(60), Clock.systemUTC())
        val sink = HierarchyScheduleTrigger(poller)
        runBlocking {
            sink.onTrigger(ScheduleTrigger(JobRef("test-env-hierarchy-poll"), Instant.now(), ScheduleTriggerKind.TICK))
        }
        assertTrue(poller.health.lastExecuted == 0)
        assertEquals(0, poller.health.consecutiveFailures)
    }
}
