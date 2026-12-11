package net.kigawa.kivra.agent

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * AutoRecoveryConfig validation tests.
 */
class AutoRecoveryConfigTest {

    @Test
    fun `default config has expected values`() {
        val config = AutoRecoveryConfig()
        assertEquals(Duration.ofMinutes(1), config.interval)
        assertEquals(10, config.maxRetryRunsPerTick)
        assertEquals(50, config.maxReconcileOpsPerTick)
        assertEquals(Duration.ofMinutes(5), config.retryWaitDelay)
        assertEquals(Duration.ofMinutes(10), config.unknownOpDelay)
        assertEquals(Duration.ofMinutes(15), config.reconcileDelay)
    }

    @Test
    fun `rejects zero interval`() {
        assertFailsWith<IllegalArgumentException> {
            AutoRecoveryConfig(interval = Duration.ZERO)
        }
    }

    @Test
    fun `rejects negative interval`() {
        assertFailsWith<IllegalArgumentException> {
            AutoRecoveryConfig(interval = Duration.ofMinutes(-1))
        }
    }

    @Test
    fun `rejects zero maxRetryRunsPerTick`() {
        assertFailsWith<IllegalArgumentException> {
            AutoRecoveryConfig(maxRetryRunsPerTick = 0)
        }
    }

    @Test
    fun `rejects negative maxRetryRunsPerTick`() {
        assertFailsWith<IllegalArgumentException> {
            AutoRecoveryConfig(maxRetryRunsPerTick = -1)
        }
    }

    @Test
    fun `rejects zero maxReconcileOpsPerTick`() {
        assertFailsWith<IllegalArgumentException> {
            AutoRecoveryConfig(maxReconcileOpsPerTick = 0)
        }
    }

    @Test
    fun `rejects negative maxReconcileOpsPerTick`() {
        assertFailsWith<IllegalArgumentException> {
            AutoRecoveryConfig(maxReconcileOpsPerTick = -1)
        }
    }

    @Test
    fun `rejects negative retryWaitDelay`() {
        assertFailsWith<IllegalArgumentException> {
            AutoRecoveryConfig(retryWaitDelay = Duration.ofMinutes(-1))
        }
    }

    @Test
    fun `accepts zero retryWaitDelay`() {
        val config = AutoRecoveryConfig(retryWaitDelay = Duration.ZERO)
        assertEquals(Duration.ZERO, config.retryWaitDelay)
    }

    @Test
    fun `rejects negative unknownOpDelay`() {
        assertFailsWith<IllegalArgumentException> {
            AutoRecoveryConfig(unknownOpDelay = Duration.ofMinutes(-1))
        }
    }

    @Test
    fun `accepts zero unknownOpDelay`() {
        val config = AutoRecoveryConfig(unknownOpDelay = Duration.ZERO)
        assertEquals(Duration.ZERO, config.unknownOpDelay)
    }

    @Test
    fun `rejects negative reconcileDelay`() {
        assertFailsWith<IllegalArgumentException> {
            AutoRecoveryConfig(reconcileDelay = Duration.ofMinutes(-1))
        }
    }

    @Test
    fun `accepts zero reconcileDelay`() {
        val config = AutoRecoveryConfig(reconcileDelay = Duration.ZERO)
        assertEquals(Duration.ZERO, config.reconcileDelay)
    }

    @Test
    fun `accepts valid custom values`() {
        val config = AutoRecoveryConfig(
            interval = Duration.ofSeconds(30),
            maxRetryRunsPerTick = 3,
            maxReconcileOpsPerTick = 20,
            retryWaitDelay = Duration.ofMinutes(2),
            unknownOpDelay = Duration.ofMinutes(4),
            reconcileDelay = Duration.ofMinutes(8),
        )
        assertEquals(Duration.ofSeconds(30), config.interval)
        assertEquals(3, config.maxRetryRunsPerTick)
        assertEquals(20, config.maxReconcileOpsPerTick)
    }
}
