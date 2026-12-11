package net.kigawa.kivra.orchestrator

/**
 * ai-scheduler integration settings (design #3 section 11, Phase C5).
 *
 * ai-scheduler is only the "wake-up" role. The Orchestrator keeps its own internal timer
 * and continues working when ai-scheduler is down. ai-scheduler adds extra wake-ups:
 * periodic tick, approval-deadline resume, and periodic Reaper scans.
 *
 * Best-effort: if ai-scheduler is unavailable, the Orchestrator falls back to the internal timer.
 * Delivery is two-channel: ai-scheduler callbacks (`POST /api/scheduler/callback`, at-least-once)
 * plus a local poll loop ([SchedulePollLoop]) that re-observes each job's `lastRunAt`.
 * Both channels share one dedup handler per job, so a wake-up arriving twice starts once.
 */
data class SchedulerSettings(
    val enabled: Boolean,
    val baseUrl: String?,
    val env: String?,
    val tickCron: String?,
    val reaperCron: String?,
    val callbackSecret: String?,
    /** The poll-loop fallback. Only effective while the scheduler is enabled. */
    val pollEnabled: Boolean,
    /** Re-observation interval, clamped to 5..3600 seconds. */
    val pollInterval: java.time.Duration,
) {
    companion object {
        private const val ENV_ENABLED = "KIVRA_SCHEDULER_ENABLED"
        private const val ENV_BASE_URL = "KIVRA_SCHEDULER_BASE_URL"
        private const val ENV_ENV = "KIVRA_SCHEDULER_ENV"
        private const val ENV_TICK_CRON = "KIVRA_SCHEDULER_TICK_CRON"
        private const val ENV_REAPER_CRON = "KIVRA_SCHEDULER_REAPER_CRON"
        const val ENV_CALLBACK_SECRET = "KIVRA_SCHEDULER_CALLBACK_SECRET"
        private const val ENV_POLL_ENABLED = "KIVRA_SCHEDULER_POLL_ENABLED"
        private const val ENV_POLL_INTERVAL_SECONDS = "KIVRA_SCHEDULER_POLL_INTERVAL_SECONDS"

        fun fromEnv(env: Map<String, String>): SchedulerSettings {
            val enabled = env[ENV_ENABLED]?.toBooleanStrict() ?: false
            if (!enabled) {
                return SchedulerSettings(enabled = false, null, null, null, null, callbackSecret(env), pollEnabled(env), pollInterval(env))
            }

            val baseUrl = env[ENV_BASE_URL]
            val envName = env[ENV_ENV] ?: "dev"
            val tickCron = env[ENV_TICK_CRON] ?: "*/5 * * * *"
            val reaperCron = env[ENV_REAPER_CRON] ?: "0 */1 * * *"

            require(baseUrl != null && baseUrl.isNotBlank()) {
                "$ENV_BASE_URL is required when $ENV_ENABLED=true"
            }

            return SchedulerSettings(
                enabled = true,
                baseUrl = baseUrl,
                env = envName,
                tickCron = tickCron,
                reaperCron = reaperCron,
                callbackSecret = callbackSecret(env),
                pollEnabled = pollEnabled(env),
                pollInterval = pollInterval(env),
            )
        }

        private fun callbackSecret(env: Map<String, String>): String? =
            env[ENV_CALLBACK_SECRET]?.takeIf { it.isNotBlank() }

        private fun pollEnabled(env: Map<String, String>): Boolean =
            env[ENV_POLL_ENABLED]?.toBooleanStrict() ?: true

        private fun pollInterval(env: Map<String, String>): java.time.Duration {
            val raw = env[ENV_POLL_INTERVAL_SECONDS]?.trim()?.takeIf { it.isNotEmpty() }
            val seconds = raw?.toLongOrNull()
                ?: if (raw == null) 60 else throw IllegalStateException("$ENV_POLL_INTERVAL_SECONDS must be a whole number")
            require(seconds in 5..3600) { "$ENV_POLL_INTERVAL_SECONDS must be 5 to 3600" }
            return java.time.Duration.ofSeconds(seconds)
        }
    }
}
