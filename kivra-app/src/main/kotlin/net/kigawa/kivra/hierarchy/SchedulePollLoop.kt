package net.kigawa.kivra.hierarchy

import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.kigawa.kivra.core.JobRef
import net.kigawa.kivra.scheduler.ScheduleClient
import net.kigawa.kivra.scheduler.SchedulePoller
import net.kigawa.kivra.scheduler.ScheduleTriggerHandler
import net.kigawa.kivra.scheduler.ScheduleTriggerKind
import org.slf4j.LoggerFactory

/**
 * Polling fallback for ai-scheduler callback delivery (design #1 section 4.4).
 *
 * Re-observes each wired job's `lastRunAt` on ai-scheduler and feeds it through
 * the SAME [ScheduleTriggerHandler] the callback entrance (`POST /api/scheduler/callback`)
 * uses, so a missed callback (network partition, secret misconfiguration, ai-scheduler
 * outage) still wakes the sink. Re-observation is harmless: the handler dedupes on
 * `(jobId, scheduledAt)`, so ticks that already arrived via callback come back as
 * duplicates. Per-job failures (including ai-scheduler being down) are logged and
 * never break the loop; the next tick retries.
 *
 * Only jobs with a wired local sink are polled (today: orchestrator tick and
 * hierarchy-poll; the reaper has no local Reaper yet).
 */
class SchedulePollLoop(
    client: ScheduleClient,
    entries: List<Entry>,
    private val interval: Duration,
) {
    data class Entry(
        val ref: JobRef,
        val handler: ScheduleTriggerHandler,
        val kind: ScheduleTriggerKind = ScheduleTriggerKind.TICK,
    )

    private val log = LoggerFactory.getLogger(SchedulePollLoop::class.java)
    private val pollers = entries.map { (ref, handler, kind) -> Triple(ref, SchedulePoller(client, handler), kind) }

    /** One pass over all entries. Never throws except on coroutine cancellation. */
    suspend fun tickOnce(): List<SchedulePoller.Result> = pollers.map { (ref, poller, kind) ->
        poller.poll(listOf(ref), kind).also { result ->
            if (result.failures.isNotEmpty()) {
                log.warn("schedule poll: {} failed: {}", ref.id, result.failures.values.joinToString())
            }
        }
    }

    fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            try {
                tickOnce()
            } catch (e: CancellationException) {
                throw e
            }
            delay(interval.toMillis())
        }
    }
}
