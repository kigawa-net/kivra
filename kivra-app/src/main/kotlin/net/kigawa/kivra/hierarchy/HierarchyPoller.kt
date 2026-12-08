package net.kigawa.kivra.hierarchy

import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityStore
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.OperationController
import net.kigawa.kivra.core.hierarchy.OperationKind
import org.slf4j.LoggerFactory

/**
 * polling Operation の駆動 (基本設計仕様 §9 Scheduler の内部ポーラ版)。
 *
 * 各 tick で ACTIVE かつ operation.kind == `polling` の Activity のうち、
 * 前回実行から有効間隔が経過したものだけを [OperationController.execute] する。
 * 有効間隔は activity の `operation.config["intervalSeconds"]` (秒、5〜3600) で、
 * 未設定・不正時は poller の固定間隔 [HierarchyPollSettings.interval] に倒す
 * (不正値は warn ログ。5 秒未満の busy-loop には絶対にしない)。
 *
 * polling の振る舞い本体は controller に
 * 登録されたハンドラであり、未登録なら拒否されて次の tick に進む (fail-closed)。
 * 拒否された実行はスケジュールを進めない (次 tick で再試行する)。
 */
class HierarchyPollSettings(val enabled: Boolean, val interval: Duration) {
    companion object {
        const val ENV_ENABLED = "KIVRA_HIERARCHY_POLL_ENABLED"
        const val ENV_INTERVAL_SECONDS = "KIVRA_HIERARCHY_POLL_INTERVAL_SECONDS"
        val DEFAULT_INTERVAL: Duration = Duration.ofSeconds(60)

        fun fromEnv(env: Map<String, String>): HierarchyPollSettings {
            val enabled = when (env[ENV_ENABLED]?.trim()) {
                null, "", "false" -> return HierarchyPollSettings(false, DEFAULT_INTERVAL)
                "true" -> true
                else -> throw IllegalStateException("$ENV_ENABLED must be true or false")
            }
            val raw = env[ENV_INTERVAL_SECONDS]?.trim()?.takeIf { it.isNotEmpty() }
            val seconds = if (raw == null) {
                DEFAULT_INTERVAL.seconds
            } else {
                raw.toLongOrNull() ?: throw IllegalStateException("$ENV_INTERVAL_SECONDS must be a whole number")
            }
            require(seconds in 5..3600) { "$ENV_INTERVAL_SECONDS must be 5 to 3600" }
            return HierarchyPollSettings(true, Duration.ofSeconds(seconds))
        }
    }
}

class HierarchyPoller(
    private val activities: ActivityStore,
    private val controller: OperationController,
    private val interval: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    data class PollOutcome(val executed: List<String>, val refused: List<String>, val skipped: List<String> = emptyList())

    data class Health(val lastTickAt: Instant?, val lastExecuted: Int, val consecutiveFailures: Int)

    private var lastTickAt: Instant? = null
    private var lastExecuted = 0
    private var consecutiveFailures = 0
    private val lastRunAt = mutableMapOf<String, Instant>()

    val health: Health get() = Health(lastTickAt, lastExecuted, consecutiveFailures)

    /** One pass. A failing store read fails the tick (fail-closed); per-activity refusals are recorded, not thrown. */
    fun tick(): PollOutcome {
        val executed = mutableListOf<String>()
        val refused = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        try {
            val now = clock.instant()
            val targets = activities.all().filter { it.status == ActivityStatus.ACTIVE && it.operation.kind == OperationKind.Polling.name }
            runBlocking {
                for (activity in targets) {
                    val effective = effectivePollInterval(activity.operation, interval)
                    val last = lastRunAt[activity.id.value]
                    if (last != null && now.isBefore(last.plus(effective))) {
                        skipped.add(activity.id.value)
                        continue
                    }
                    when (controller.execute(activity)) {
                        is Decision.Allowed -> {
                            executed.add(activity.id.value)
                            lastRunAt[activity.id.value] = now
                        }
                        is Decision.Refused -> refused.add(activity.id.value)
                    }
                }
            }
            lastTickAt = clock.instant()
            lastExecuted = executed.size
            consecutiveFailures = 0
        } catch (e: Exception) {
            consecutiveFailures++
            logger.warn("hierarchy poll failed: exception={}", e.javaClass.simpleName)
        }
        return PollOutcome(executed, refused, skipped)
    }

    /** Runs [tick] every [interval] in [scope]. It stops when the scope is cancelled. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            try {
                tick()
            } catch (e: CancellationException) {
                throw e
            }
            delay(interval.toMillis())
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(HierarchyPoller::class.java)
    }
}

/** Per-activity polling cadence, in seconds (the global [HierarchyPollSettings] range). */
internal const val MIN_ACTIVITY_INTERVAL_SECONDS = 5L

/** Per-activity polling cadence, in seconds (the global [HierarchyPollSettings] range). */
internal const val MAX_ACTIVITY_INTERVAL_SECONDS = 3600L

/**
 * The interval at which a polling activity is due: `operation.config["intervalSeconds"]`
 * when it parses to 5..3600, else [default]. Invalid values fall back (with a warn log)
 * so a typo never busy-loops faster than 5 seconds and never silently stops the activity.
 */
internal fun effectivePollInterval(operation: net.kigawa.kivra.core.hierarchy.OperationDefinition, default: Duration): Duration {
    val raw = operation.config["intervalSeconds"] ?: return default
    val seconds = raw.toLongOrNull()
    if (seconds == null || seconds !in MIN_ACTIVITY_INTERVAL_SECONDS..MAX_ACTIVITY_INTERVAL_SECONDS) {
        LoggerFactory.getLogger(HierarchyPoller::class.java)
            .warn("hierarchy poll: invalid intervalSeconds={} kind={}, using default", raw, operation.kind)
        return default
    }
    return Duration.ofSeconds(seconds)
}
