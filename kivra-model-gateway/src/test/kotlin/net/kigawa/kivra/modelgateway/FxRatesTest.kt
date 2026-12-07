package net.kigawa.kivra.modelgateway

import java.math.BigDecimal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FxRatesTest {

    private val env = FxConfig(
        usdJpyRate = BigDecimal("150"),
        fxAsOf = Instant.parse("2026-12-01T00:00:00Z"),
        fxMarginRatio = BigDecimal("0.01"),
        taxMarginRatio = BigDecimal("0.02"),
    )

    @Test
    fun `a stored rate newer than the env replaces only the rate and the as-of`() {
        val rates = FxRates(env)
        val storedAsOf = Instant.parse("2026-12-03T00:00:00Z")

        val applied = rates.withStoredRate(env, BigDecimal("155.5"), storedAsOf)

        assertEquals(BigDecimal("155.5"), applied.usdJpyRate)
        assertEquals(storedAsOf, applied.fxAsOf)
        // The margins and the maximum age stay the environment's.
        assertEquals(env.fxMarginRatio, applied.fxMarginRatio)
        assertEquals(env.taxMarginRatio, applied.taxMarginRatio)
        assertEquals(env.maxAgeDays, applied.maxAgeDays)
    }

    @Test
    fun `a stored rate older than the env keeps the env`() {
        val storedAsOf = Instant.parse("2026-11-30T00:00:00Z")
        assertFalse(FxRates(env).storedIsNewer(env, storedAsOf))
        assertSame(env, FxRates(env).withStoredRate(env, BigDecimal("155"), storedAsOf))
    }

    @Test
    fun `a tie keeps the env, so an operator's change is not silently overridden`() {
        assertFalse(FxRates(env).storedIsNewer(env, env.fxAsOf!!))
    }

    @Test
    fun `a stored rate is used when the env has no as-of`() {
        val noEnv = env.copy(usdJpyRate = null, fxAsOf = null)
        val storedAsOf = Instant.parse("2026-12-03T00:00:00Z")
        assertTrue(FxRates(noEnv).storedIsNewer(noEnv, storedAsOf))
        assertEquals(BigDecimal("155"), FxRates(noEnv).withStoredRate(noEnv, BigDecimal("155"), storedAsOf).usdJpyRate)
    }

    @Test
    fun `current reflects update`() {
        val rates = FxRates(env)
        val next = env.copy(usdJpyRate = BigDecimal("160"))
        rates.update(next)
        assertSame(next, rates.current())
    }
}
