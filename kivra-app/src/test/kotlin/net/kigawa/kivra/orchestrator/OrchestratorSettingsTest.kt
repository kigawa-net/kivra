package net.kigawa.kivra.orchestrator

import java.time.Duration
import kotlin.test.*

class OrchestratorSettingsTest {
    @Test
    fun `missing or false enabled value yields disabled settings with null config`() {
        assertEquals(OrchestratorSettings(enabled = false, config = null), OrchestratorSettings.fromEnv(emptyMap()))
        assertEquals(
            OrchestratorSettings(enabled = false, config = null),
            OrchestratorSettings.fromEnv(
                mapOf(
                    "KIVRA_ORCHESTRATOR_ENABLED" to "false",
                    "KIVRA_ORCHESTRATOR_TICK_INTERVAL_SECONDS" to "10",
                ),
            ),
        )
    }

    @Test
    fun `non-boolean enabled value is rejected by toBooleanStrict`() {
        assertFailsWith<IllegalArgumentException> {
            OrchestratorSettings.fromEnv(mapOf("KIVRA_ORCHESTRATOR_ENABLED" to "yes"))
        }
    }

    @Test
    fun `enabled without other variables applies default values`() {
        val settings = OrchestratorSettings.fromEnv(mapOf("KIVRA_ORCHESTRATOR_ENABLED" to "true"))

        assertTrue(settings.enabled)
        val config = assertNotNull(settings.config)
        assertEquals(Duration.ofSeconds(30), config.tickInterval)
        assertEquals(5, config.maxConcurrentRuns)
        assertEquals(Duration.ofSeconds(60), config.leaderLeaseTtl)
        assertEquals(Duration.ofSeconds(20), config.leaderLeaseRenewInterval)
    }

    @Test
    fun `custom values are applied and renew interval is one third of lease ttl`() {
        val settings = OrchestratorSettings.fromEnv(
            mapOf(
                "KIVRA_ORCHESTRATOR_ENABLED" to "true",
                "KIVRA_ORCHESTRATOR_TICK_INTERVAL_SECONDS" to "10",
                "KIVRA_ORCHESTRATOR_MAX_CONCURRENT_RUNS" to "2",
                "KIVRA_ORCHESTRATOR_LEASE_TTL_SECONDS" to "90",
            ),
        )

        assertTrue(settings.enabled)
        val config = assertNotNull(settings.config)
        assertEquals(Duration.ofSeconds(10), config.tickInterval)
        assertEquals(2, config.maxConcurrentRuns)
        assertEquals(Duration.ofSeconds(90), config.leaderLeaseTtl)
        assertEquals(Duration.ofSeconds(30), config.leaderLeaseRenewInterval)
    }

    @Test
    fun `zero or negative tick interval and lease ttl are rejected`() {
        for (value in listOf("0", "-1")) {
            assertFailsWith<IllegalArgumentException> {
                OrchestratorSettings.fromEnv(
                    mapOf(
                        "KIVRA_ORCHESTRATOR_ENABLED" to "true",
                        "KIVRA_ORCHESTRATOR_TICK_INTERVAL_SECONDS" to value,
                    ),
                )
            }
            assertFailsWith<IllegalArgumentException> {
                OrchestratorSettings.fromEnv(
                    mapOf(
                        "KIVRA_ORCHESTRATOR_ENABLED" to "true",
                        "KIVRA_ORCHESTRATOR_LEASE_TTL_SECONDS" to value,
                    ),
                )
            }
        }
    }

    @Test
    fun `zero or negative max concurrent runs is rejected`() {
        for (value in listOf("0", "-1")) {
            assertFailsWith<IllegalArgumentException> {
                OrchestratorSettings.fromEnv(
                    mapOf(
                        "KIVRA_ORCHESTRATOR_ENABLED" to "true",
                        "KIVRA_ORCHESTRATOR_MAX_CONCURRENT_RUNS" to value,
                    ),
                )
            }
        }
    }
}
