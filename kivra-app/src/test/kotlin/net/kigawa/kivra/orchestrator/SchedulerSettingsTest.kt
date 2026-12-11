package net.kigawa.kivra.orchestrator

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SchedulerSettingsTest {
    @Test
    fun `disabled by default with poll fallback armed`() {
        val settings = SchedulerSettings.fromEnv(emptyMap())
        assertFalse(settings.enabled)
        assertTrue(settings.pollEnabled, "the fallback is armed; it only runs while the scheduler is enabled")
        assertEquals(Duration.ofSeconds(60), settings.pollInterval)
    }

    @Test
    fun `enabled scheduler keeps poll defaults`() {
        val settings = SchedulerSettings.fromEnv(mapOf(
            "KIVRA_SCHEDULER_ENABLED" to "true",
            "KIVRA_SCHEDULER_BASE_URL" to "http://localhost:8080",
        ))
        assertTrue(settings.enabled)
        assertTrue(settings.pollEnabled)
        assertEquals(Duration.ofSeconds(60), settings.pollInterval)
    }

    @Test
    fun `poll loop is tunable and strictly validated`() {
        val off = SchedulerSettings.fromEnv(mapOf(
            "KIVRA_SCHEDULER_ENABLED" to "true",
            "KIVRA_SCHEDULER_BASE_URL" to "http://localhost:8080",
            "KIVRA_SCHEDULER_POLL_ENABLED" to "false",
            "KIVRA_SCHEDULER_POLL_INTERVAL_SECONDS" to "300",
        ))
        assertFalse(off.pollEnabled)
        assertEquals(Duration.ofSeconds(300), off.pollInterval)

        assertFailsWith<IllegalStateException> {
            SchedulerSettings.fromEnv(mapOf(
                "KIVRA_SCHEDULER_ENABLED" to "true",
                "KIVRA_SCHEDULER_BASE_URL" to "http://localhost:8080",
                "KIVRA_SCHEDULER_POLL_INTERVAL_SECONDS" to "not-a-number",
            ))
        }
        assertFailsWith<IllegalArgumentException> {
            SchedulerSettings.fromEnv(mapOf(
                "KIVRA_SCHEDULER_ENABLED" to "true",
                "KIVRA_SCHEDULER_BASE_URL" to "http://localhost:8080",
                "KIVRA_SCHEDULER_POLL_INTERVAL_SECONDS" to "1",
            ))
        }
    }

    @Test
    fun `missing, false, or invalid enabled value yields disabled settings with null fields`() {
        val disabled = SchedulerSettings(
            enabled = false, null, null, null, null, null, true, Duration.ofSeconds(60),
        )
        assertEquals(disabled, SchedulerSettings.fromEnv(emptyMap()))
        assertEquals(
            disabled,
            SchedulerSettings.fromEnv(
                mapOf(
                    "KIVRA_SCHEDULER_ENABLED" to "false",
                    "KIVRA_SCHEDULER_BASE_URL" to "http://localhost:8080",
                    "KIVRA_SCHEDULER_ENV" to "prod",
                ),
            ),
        )
    }

    @Test
    fun `non-boolean enabled value is rejected by toBooleanStrict`() {
        assertFailsWith<IllegalArgumentException> {
            SchedulerSettings.fromEnv(mapOf("KIVRA_SCHEDULER_ENABLED" to "yes"))
        }
    }

    @Test
    fun `enabled without a base url fails with the variable name in the message`() {
        for (baseUrl in listOf(null, "", "   ")) {
            val env = buildMap {
                put("KIVRA_SCHEDULER_ENABLED", "true")
                if (baseUrl != null) put("KIVRA_SCHEDULER_BASE_URL", baseUrl)
            }
            val error = assertFailsWith<IllegalArgumentException> { SchedulerSettings.fromEnv(env) }
            assertTrue(error.message.orEmpty().contains("KIVRA_SCHEDULER_BASE_URL"), error.message)
        }
    }

    @Test
    fun `enabled with base url applies default env and cron values`() {
        val settings = SchedulerSettings.fromEnv(
            mapOf(
                "KIVRA_SCHEDULER_ENABLED" to "true",
                "KIVRA_SCHEDULER_BASE_URL" to "http://localhost:8080",
            ),
        )
        assertEquals(
            SchedulerSettings(
                enabled = true,
                baseUrl = "http://localhost:8080",
                env = "dev",
                tickCron = "*/5 * * * *",
                reaperCron = "0 */1 * * *",
                callbackSecret = null,
                pollEnabled = true,
                pollInterval = Duration.ofSeconds(60),
            ),
            settings,
        )
    }

    @Test
    fun `custom env and cron values are used as given`() {
        val settings = SchedulerSettings.fromEnv(
            mapOf(
                "KIVRA_SCHEDULER_ENABLED" to "true",
                "KIVRA_SCHEDULER_BASE_URL" to "https://scheduler.example.com",
                "KIVRA_SCHEDULER_ENV" to "staging",
                "KIVRA_SCHEDULER_TICK_CRON" to "*/10 * * * *",
                "KIVRA_SCHEDULER_REAPER_CRON" to "30 2 * * *",
            ),
        )
        assertEquals(
            SchedulerSettings(
                enabled = true,
                baseUrl = "https://scheduler.example.com",
                env = "staging",
                tickCron = "*/10 * * * *",
                reaperCron = "30 2 * * *",
                callbackSecret = null,
                pollEnabled = true,
                pollInterval = Duration.ofSeconds(60),
            ),
            settings,
        )
    }
}
