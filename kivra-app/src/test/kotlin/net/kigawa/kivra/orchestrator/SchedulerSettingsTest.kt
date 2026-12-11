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
}
