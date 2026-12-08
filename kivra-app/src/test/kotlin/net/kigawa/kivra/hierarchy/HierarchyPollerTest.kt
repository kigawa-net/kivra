package net.kigawa.kivra.hierarchy

import java.time.Clock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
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
import net.kigawa.kivra.core.hierarchy.allowed

class HierarchyPollerTest {
    private fun activity(id: String, kind: String, status: ActivityStatus = ActivityStatus.ACTIVE, config: Map<String, String> = emptyMap(), parentId: ActivityId? = null) = Activity(
        id = ActivityId(id),
        parentId = parentId,
        type = ActivityType.SYSTEM,
        name = id,
        description = "",
        operation = OperationDefinition(kind = kind, config = config),
        domainBindPerms = emptySet(),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = status,
    )

    @Test
    fun `settings default to off with a 60s interval`() {
        val off = HierarchyPollSettings.fromEnv(emptyMap())
        assertEquals(false, off.enabled)
        val on = HierarchyPollSettings.fromEnv(mapOf(HierarchyPollSettings.ENV_ENABLED to "true"))
        assertEquals(true, on.enabled)
        assertEquals(Duration.ofSeconds(60), on.interval)
        assertFailsWith<IllegalStateException> {
            HierarchyPollSettings.fromEnv(mapOf(HierarchyPollSettings.ENV_ENABLED to "yes"))
        }
        assertFailsWith<IllegalArgumentException> {
            HierarchyPollSettings.fromEnv(
                mapOf(HierarchyPollSettings.ENV_ENABLED to "true", HierarchyPollSettings.ENV_INTERVAL_SECONDS to "1"),
            )
        }
    }

    @Test
    fun `poll executes polling activities only`() {
        val store = InMemoryActivityStore()
        val mgr = ActivityManager(store)
        mgr.create(activity("root-poll", "polling"))
        mgr.create(activity("root-manual", "manual"))
        mgr.create(activity("root-suspended", "polling", ActivityStatus.SUSPENDED))
        val executed = mutableListOf<String>()
        val handler = object : ActivityOperation {
            override suspend fun execute(context: ActivityContext) {
                executed.add(context.activityId.value)
            }

            override suspend fun onMessage(context: ActivityContext, message: Message) = Unit
        }
        val poller = HierarchyPoller(store, OperationController(mapOf("polling" to handler)), Duration.ofSeconds(60), Clock.systemUTC())

        val outcome = poller.tick()
        assertEquals(listOf("root-poll"), outcome.executed)
        assertTrue(outcome.refused.isEmpty())
        assertEquals(listOf("root-poll"), executed)
        assertEquals(1, poller.health.lastExecuted)
        assertEquals(0, poller.health.consecutiveFailures)
    }

    @Test
    fun `unwired polling is refused, not thrown`() {
        val store = InMemoryActivityStore()
        ActivityManager(store).create(activity("root-poll", "polling"))
        val poller = HierarchyPoller(store, OperationController(), Duration.ofSeconds(60), Clock.systemUTC())

        val outcome = poller.tick()
        assertTrue(outcome.executed.isEmpty())
        assertEquals(listOf("root-poll"), outcome.refused)
        assertEquals(allowed(), allowed(), "the tick itself does not fail")
    }

    @Test
    fun `a second tick inside the interval is skipped`() {
        val store = InMemoryActivityStore()
        ActivityManager(store).create(activity("root-poll", "polling"))
        val executed = mutableListOf<String>()
        val handler = object : ActivityOperation {
            override suspend fun execute(context: ActivityContext) {
                executed.add(context.activityId.value)
            }

            override suspend fun onMessage(context: ActivityContext, message: Message) = Unit
        }
        val poller = HierarchyPoller(store, OperationController(mapOf("polling" to handler)), Duration.ofSeconds(60), Clock.systemUTC())

        assertEquals(listOf("root-poll"), poller.tick().executed)
        val second = poller.tick()
        assertTrue(second.executed.isEmpty(), "the default 60s interval has not elapsed")
        assertEquals(listOf("root-poll"), second.skipped)
        assertEquals(1, executed.size)
    }

    @Test
    fun `per-activity intervalSeconds delays the next run`() {
        val store = InMemoryActivityStore()
        ActivityManager(store).create(activity("slow", "polling", config = mapOf("intervalSeconds" to "3600")))
        ActivityManager(store).create(activity("quick", "polling", config = mapOf("intervalSeconds" to "5"), parentId = ActivityId("slow")))
        var runs = 0
        val handler = object : ActivityOperation {
            override suspend fun execute(context: ActivityContext) {
                runs++
            }

            override suspend fun onMessage(context: ActivityContext, message: Message) = Unit
        }
        val poller = HierarchyPoller(store, OperationController(mapOf("polling" to handler)), Duration.ofSeconds(60), Clock.systemUTC())

        val first = poller.tick()
        assertEquals(2, first.executed.size)
        assertEquals(2, runs)
        val second = poller.tick()
        assertTrue(second.executed.isEmpty(), "neither the 3600s nor the 5s interval has elapsed")
        assertEquals(setOf("slow", "quick"), second.skipped.toSet())
    }

    @Test
    fun `effectivePollInterval falls back to the default on invalid values`() {
        val default = Duration.ofSeconds(60)
        fun interval(config: Map<String, String>) = effectivePollInterval(OperationDefinition(kind = "polling", config = config), default)
        assertEquals(default, interval(emptyMap()), "unconfigured uses the default")
        assertEquals(Duration.ofSeconds(300), interval(mapOf("intervalSeconds" to "300")))
        assertEquals(Duration.ofSeconds(5), interval(mapOf("intervalSeconds" to "5")), "lower bound is inclusive")
        assertEquals(Duration.ofSeconds(3600), interval(mapOf("intervalSeconds" to "3600")), "upper bound is inclusive")
        assertEquals(default, interval(mapOf("intervalSeconds" to "abc")), "unparseable uses the default")
        assertEquals(default, interval(mapOf("intervalSeconds" to "1")), "below 5s uses the default, never busy-loops")
        assertEquals(default, interval(mapOf("intervalSeconds" to "100000")), "above 3600s uses the default")
    }
}
