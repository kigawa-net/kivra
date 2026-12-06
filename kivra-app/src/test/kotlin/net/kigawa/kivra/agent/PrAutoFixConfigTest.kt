package net.kigawa.kivra.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import java.time.Duration

/**
 * PrAutoFixConfig validation tests.
 */
class PrAutoFixConfigTest {

    @Test
    fun `default config is valid`() {
        val config = PrAutoFixConfig()
        assertEquals(Duration.ofMinutes(5), config.interval)
        assertEquals(5, config.maxPrsPerTick)
        assertEquals(3, config.maxAttemptsPerPr)
        assertEquals(Duration.ofMinutes(10), config.ciFailureDelay)
        assertEquals(Duration.ofMinutes(5), config.reviewCommentDelay)
    }

    @Test
    fun `rejects zero interval`() {
        try {
            PrAutoFixConfig(interval = Duration.ZERO)
            throw AssertionError("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("interval must be positive", e.message)
        }
    }

    @Test
    fun `rejects zero maxPrsPerTick`() {
        try {
            PrAutoFixConfig(maxPrsPerTick = 0)
            throw AssertionError("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `rejects zero maxAttemptsPerPr`() {
        try {
            PrAutoFixConfig(maxAttemptsPerPr = 0)
            throw AssertionError("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `rejects negative ciFailureDelay`() {
        try {
            PrAutoFixConfig(ciFailureDelay = Duration.ofMinutes(-1))
            throw AssertionError("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `accepts zero ciFailureDelay`() {
        val config = PrAutoFixConfig(ciFailureDelay = Duration.ZERO)
        assertEquals(Duration.ZERO, config.ciFailureDelay)
    }

    @Test
    fun `rejects negative reviewCommentDelay`() {
        try {
            PrAutoFixConfig(reviewCommentDelay = Duration.ofMinutes(-1))
            throw AssertionError("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `accepts zero reviewCommentDelay`() {
        val config = PrAutoFixConfig(reviewCommentDelay = Duration.ZERO)
        assertEquals(Duration.ZERO, config.reviewCommentDelay)
    }
}
