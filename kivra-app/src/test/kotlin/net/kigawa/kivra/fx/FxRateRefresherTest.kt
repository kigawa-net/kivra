package net.kigawa.kivra.fx

import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.modelgateway.FxConfig
import net.kigawa.kivra.modelgateway.FxRates

class FxRateRefresherTest {

    private val now = Instant.parse("2026-12-04T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val env = FxConfig(usdJpyRate = BigDecimal("150"), fxAsOf = Instant.parse("2026-12-01T00:00:00Z"))

    private fun rateSource(quote: FxQuote) = object : FxQuoteSource {
        override fun latest(): FxQuote = quote
    }

    private fun failingSource() = object : FxQuoteSource {
        override fun latest(): FxQuote = throw IllegalStateException("down")
    }

    private fun TestDb.refresher(rates: FxRates, source: FxQuoteSource) =
        FxRateRefresher(envConfig = env, store = DbFxRateStore(database), rates = rates, source = source, clock = clock)

    @Test
    fun `a fresh quote is stored and applied`() = TestDb().use { db ->
        val rates = FxRates(env)
        val quote = FxQuote(BigDecimal("155.25"), LocalDate.parse("2026-12-03"))
        assertEquals(quote, db.refresher(rates, rateSource(quote)).refreshOnce())
        assertEquals(0, BigDecimal("155.25").compareTo(rates.current().usdJpyRate))
        assertEquals(Instant.parse("2026-12-03T00:00:00Z"), rates.current().fxAsOf)
        assertEquals(0, BigDecimal("155.25").compareTo(DbFxRateStore(db.database).latest()!!.usdJpy))
    }

    @Test
    fun `loadStored applies the newest stored rate when it is newer than the env`() = TestDb().use { db ->
        DbFxRateStore(db.database).record(BigDecimal("160"), LocalDate.parse("2026-12-03"), "FRANKFURTER", clock)
        val rates = FxRates(env)
        db.refresher(rates, failingSource()).loadStored()
        assertEquals(0, BigDecimal("160").compareTo(rates.current().usdJpyRate))
    }

    @Test
    fun `loadStored keeps the env when nothing is stored`() = TestDb().use { db ->
        val rates = FxRates(env)
        db.refresher(rates, failingSource()).loadStored()
        assertEquals(BigDecimal("150"), rates.current().usdJpyRate)
    }

    @Test
    fun `an out-of-range quote is refused and nothing is written`() = TestDb().use { db ->
        val rates = FxRates(env)
        for (rate in listOf(BigDecimal("0.5"), BigDecimal("2000"))) {
            assertNull(db.refresher(rates, rateSource(FxQuote(rate, LocalDate.parse("2026-12-03")))).refreshOnce())
        }
        assertEquals(BigDecimal("150"), rates.current().usdJpyRate)
        assertNull(DbFxRateStore(db.database).latest())
    }

    @Test
    fun `a quote dated in the future or too far in the past is refused`() = TestDb().use { db ->
        val rates = FxRates(env)
        assertNull(db.refresher(rates, rateSource(FxQuote(BigDecimal("155"), LocalDate.parse("2026-12-05")))).refreshOnce())
        assertNull(db.refresher(rates, rateSource(FxQuote(BigDecimal("155"), LocalDate.parse("2026-11-01")))).refreshOnce())
        assertEquals(BigDecimal("150"), rates.current().usdJpyRate)
        assertNull(DbFxRateStore(db.database).latest())
    }

    @Test
    fun `a failing source leaves the settings in force untouched`() = TestDb().use { db ->
        val rates = FxRates(env)
        assertNull(db.refresher(rates, failingSource()).refreshOnce())
        assertEquals(BigDecimal("150"), rates.current().usdJpyRate)
    }
}
