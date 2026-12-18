package net.kigawa.kivra.hierarchy

import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import net.kigawa.kivra.core.IdempotencyKey
import net.kigawa.kivra.core.JobRef
import net.kigawa.kivra.core.JobSpec
import net.kigawa.kivra.scheduler.FakeScheduleClient
import net.kigawa.kivra.scheduler.InMemoryTriggerDedupStore
import net.kigawa.kivra.scheduler.JobNaming
import net.kigawa.kivra.scheduler.ScheduleTrigger
import net.kigawa.kivra.scheduler.ScheduleTriggerHandler
import net.kigawa.kivra.scheduler.ScheduleTriggerKind
import net.kigawa.kivra.scheduler.ScheduleTriggerSink

/**
 * Callback を受け取り損ねても poll の再観測で sink が起き、重複は無害なこと。
 */
class SchedulePollLoopTest {
    private val clock: Clock = Clock.systemUTC()

    private inner class Fixture {
        val client = FakeScheduleClient(clock)
        val received = mutableListOf<ScheduleTrigger>()
        val sink = ScheduleTriggerSink { received.add(it) }

        suspend fun job(id: String): JobRef {
            val ref = client.upsertJob(
                JobSpec(JobNaming.build("test", id), "*/5 * * * *", null),
                IdempotencyKey("test:$id"),
                net.kigawa.kivra.core.ScheduleWriterLease("test", 1),
            )
            client.triggerNow(ref, IdempotencyKey("test:$id:1"))
            return ref
        }

        fun handler(): ScheduleTriggerHandler =
            ScheduleTriggerHandler(InMemoryTriggerDedupStore(), allowInMemoryForDev = true, clock = clock, sink = sink)
    }

    @Test
    fun `re-observed runs wake the sink once and dedupe after`() = runTest {
        val f = Fixture()
        val ref = f.job("tick")
        val loop = SchedulePollLoop(f.client, listOf(SchedulePollLoop.Entry(ref, f.handler())), java.time.Duration.ofSeconds(60))

        val first = loop.tickOnce()
        assertEquals(1, first.single().accepted)
        assertEquals(1, f.received.size)
        assertEquals(ref, f.received.single().job)

        val second = loop.tickOnce()
        assertEquals(1, second.single().duplicates, "re-observing the same lastRunAt is harmless")
        assertEquals(1, f.received.size)
    }

    @Test
    fun `unknown jobs and outage are isolated per job`() = runTest {
        val f = Fixture()
        val good = f.job("good")
        val missing = JobRef("no-such-job")
        val loop = SchedulePollLoop(
            f.client,
            listOf(
                SchedulePollLoop.Entry(good, f.handler()),
                SchedulePollLoop.Entry(missing, f.handler()),
            ),
            java.time.Duration.ofSeconds(60),
        )

        val results = loop.tickOnce()
        assertEquals(1, results[0].accepted)
        assertEquals(1, results[1].failures.size, "an unknown job never breaks the other entries")

        f.client.down = true
        val downed = loop.tickOnce()
        assertTrue(downed.all { it.failures.size == 1 }, "ai-scheduler down is reported, not thrown")
        assertEquals(1, f.received.size)
    }

    @Test
    fun `entry kind reaches the sink`() = runTest {
        val f = Fixture()
        val ref = f.job("timed")
        val loop = SchedulePollLoop(
            f.client,
            listOf(SchedulePollLoop.Entry(ref, f.handler(), ScheduleTriggerKind.TIMED_TASK)),
            java.time.Duration.ofSeconds(60),
        )
        loop.tickOnce()
        assertEquals(ScheduleTriggerKind.TIMED_TASK, f.received.single().kind)
    }
}
