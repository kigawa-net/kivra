package net.kigawa.kivra.db

import com.zaxxer.hikari.HikariDataSource
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kigawa.kivra.config.DatabaseConfig
import net.kigawa.kivra.modelgateway.BudgetDenial
import net.kigawa.kivra.modelgateway.BudgetLimit
import net.kigawa.kivra.modelgateway.BudgetPort
import net.kigawa.kivra.modelgateway.ReserveResult
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory

/** A store over [db] with the production limits (hard 10,000 JPY, soft 80%) and a run limit of [runHard] (null: none). */
internal fun newDbStore(
    db: TestDb,
    clock: Clock,
    runHard: String? = "1000",
    hard: String = "10000",
    database: Database = db.database,
    daily: String? = null,
): DbBudgetStore {
    val h = BigDecimal(hard)
    return DbBudgetStore(
        database = database,
        tenantScope = BUDGET_TENANT,
        tenantLimit = BudgetLimit(h, soft = h.multiply(BigDecimal("0.8")), currency = "JPY"),
        runLimit = runHard?.let { BudgetLimit(BigDecimal(it), currency = "JPY") },
        clock = clock,
        dailyLimit = daily?.let { BudgetLimit(BigDecimal(it), currency = "JPY") },
    )
}

/** A second connection pool on the same database: a separate replica for the cross-replica tests. */
internal fun TestDb.replicaDataSource(): DataSource {
    val h = dataSource as HikariDataSource
    return createDataSource(DatabaseConfig(h.jdbcUrl, h.username, h.password))
}

/** Runs the shared contract over [DbBudgetStore], one fresh migrated database per test. */
class DbBudgetStoreContractTest : BudgetPortContract() {
    override fun withBudget(tenantHard: String, runHard: String?, replicas: Int, clock: MutableClock, block: (BudgetFixture) -> Unit) {
        TestDb().use { db ->
            val extra = mutableListOf<DataSource>()
            try {
                val ports: List<BudgetPort> = List(replicas) { i ->
                    if (i == 0) {
                        newDbStore(db, clock, runHard, tenantHard)
                    } else {
                        val ds = db.replicaDataSource().also { extra.add(it) }
                        // Same limits as replica 0, over a separate connection pool (a separate replica).
                        newDbStore(db, clock, runHard, tenantHard, database = connectDatabase(ds))
                    }
                }
                block(BudgetFixture(clock, ports))
            } finally {
                extra.forEach { closeDataSource(it) }
            }
        }
    }
}

/** DB-only behaviour: periods, rounding, rollback, restart. */
class DbBudgetStoreTest {
    private val t = BUDGET_TENANT

    @Test
    fun `daily limit uses the stored override including null and falls back to the environment after clear`() = TestDb().use { db ->
        val clock = MutableClock(Instant.parse("2026-11-14T01:00:00Z"))
        val store = newDbStore(db, clock, daily = "100")
        assertEquals("env", store.operatorStatus().dailyLimitSource)
        assertEquals(BigDecimal("100"), store.operatorStatus().daily?.limitJpy)

        store.setDailyLimit(BigDecimal("200"), "first")
        store.setDailyLimit(BigDecimal("300"), "second")
        val fresh = newDbStore(db, clock, daily = "100")
        assertEquals("db", fresh.operatorStatus().dailyLimitSource)
        assertEquals(BigDecimal("300"), fresh.operatorStatus().daily?.limitJpy)
        transaction(db.database) {
            val actor = execQuery("SELECT updated_by FROM tenant_budget_settings WHERE tenant_id = ?", t) { it.getString(1) }.single()
            assertEquals("second", actor)
            execUpdate("UPDATE tenant_budget_settings SET daily_limit_jpy = NULL WHERE tenant_id = ?", t)
        }
        assertEquals("none", fresh.operatorStatus().dailyLimitSource)
        assertNull(fresh.operatorStatus().daily)
        assertNull(fresh.admission(listOf(t), jpy("400")))
        assertEquals(ReserveResult.Reserved, fresh.reserve("without-daily", listOf(t), jpy("400")))

        fresh.clearDailyLimit()
        fresh.clearDailyLimit()
        assertEquals("env", store.operatorStatus().dailyLimitSource)
        assertEquals(BigDecimal("100"), store.operatorStatus().daily?.limitJpy)
        assertEquals("none", newDbStore(db, clock).operatorStatus().dailyLimitSource)
    }

    @Test
    fun `changing the daily limit affects new admissions and keeps the scopes of an open reservation`() = TestDb().use { db ->
        val clock = MutableClock(Instant.parse("2026-11-14T01:00:00Z"))
        val store = newDbStore(db, clock, daily = "100")
        assertEquals(ReserveResult.Reserved, store.reserve("open", listOf(t), jpy("70")))
        store.setDailyLimit(BigDecimal("75"), "operator")
        val dailyScope = t + DbBudgetStore.DAILY_SUFFIX
        assertEquals(dailyScope, store.admission(listOf(t), jpy("6"))?.scopeId)
        assertEquals(BudgetDenial.BUDGET, assertIs<ReserveResult.Denied>(store.reserve("denied", listOf(t), jpy("6"))).code)
        assertSame("70", store.operatorStatus().daily!!.reservedJpy)

        store.clearDailyLimit()
        store.commit("open", jpy("65"))
        assertEquals(ReserveResult.Reserved, store.reserve("after-clear", listOf(t), jpy("35")))
        assertSame("65", store.operatorStatus().daily!!.committedJpy)

        store.setDailyLimit(BigDecimal("150"), "operator")
        store.recordSpend("coding:one", jpy("40"), unpriced = false)
        assertSame("105", store.operatorStatus().daily!!.committedJpy)
        assertEquals(dailyScope, store.admission(listOf(t), jpy("11"))?.scopeId)
    }

    @Test
    fun `a new JST month starts at zero, carries nothing over, and a month-crossing commit settles in its own month`() {
        TestDb().use { db ->
            // 2026-10-31 23:59:59 JST
            val clock = MutableClock(Instant.parse("2026-10-31T14:59:59Z"))
            val store = newDbStore(db, clock)
            assertEquals(ReserveResult.Reserved, store.reserve("oct", listOf(t, BUDGET_RUN), jpy("500")))
            assertEquals(ReserveResult.Reserved, store.reserve("oct-2", listOf(t), jpy("3000")))

            // 2026-11-01 00:00:00 JST
            clock.now = Instant.parse("2026-10-31T15:00:00Z")
            val nov = store.usage(t)
            assertTrue(nov.committed.signum() == 0 && nov.reserved.signum() == 0 && nov.unpricedCalls == 0L)
            assertEquals(ReserveResult.Reserved, store.reserve("nov", listOf(t), jpy("9000")))
            assertTrue(store.reserve("nov-over", listOf(t), jpy("1001")) is ReserveResult.Denied)

            // The October reservations are settled in October.
            store.commit("oct", jpy("400"))
            store.commit("oct-2", jpy("3000"))
            assertSame("3400", micro(db, t, "2026-10"))
            assertSame("0", micro(db, t, "2026-11"))
            assertSame("400", micro(db, BUDGET_RUN, "ALL"))

            // Run limits are lifetime: the run's 400 JPY still counts after the rollover.
            assertEquals(BudgetDenial.BUDGET, (store.reserve("run-nov", listOf(t, BUDGET_RUN), jpy("601")) as ReserveResult.Denied).code)
            assertEquals(ReserveResult.Reserved, store.reserve("run-nov-ok", listOf(t, BUDGET_RUN), jpy("600")))
        }
    }

    @Test
    fun `usage survives a restart of the store`() {
        TestDb().use { db ->
            val clock = MutableClock()
            assertEquals(ReserveResult.Reserved, newDbStore(db, clock).reserve("rs", listOf(t), jpy("2500")))
            newDbStore(db, clock).commit("rs", jpy("2400"))
            val restarted = DbBudgetStore(connectDatabase(db.dataSource), t, BudgetLimit(BigDecimal("10000"), currency = "JPY"), clock = clock)
            assertSame("2400", restarted.usage(t).committed)
        }
    }

    @Test
    fun `costs are rounded up to whole micro-yen and overflow is unknown cost`() {
        TestDb().use { db ->
            val store = newDbStore(db, MutableClock())
            assertEquals(ReserveResult.Reserved, store.reserve("tiny", listOf(t), jpy("0.0000001")))
            assertSame("0.000001", store.usage(t).reserved)
            store.commit("tiny", jpy("0.0000004"))
            assertSame("0.000001", store.usage(t).committed)
            assertEquals(BudgetDenial.UNKNOWN_COST, (store.reserve("huge", listOf(t), jpy("1e30")) as ReserveResult.Denied).code)
        }
    }

    @Test
    fun `an exception inside reserve rolls back the whole reservation`() {
        TestDb().use { db ->
            val store = newDbStore(db, MutableClock())
            store.afterReservationWrite = { error("injected failure") }
            val denied = store.reserve("rb", listOf(t, BUDGET_RUN), jpy("300")) as ReserveResult.Denied
            assertEquals(BudgetDenial.STORE_UNAVAILABLE, denied.code)
            store.afterReservationWrite = null

            assertEquals(0, db.count("budget_reservations", "reservation_key = 'rb'"))
            assertEquals(0, db.count("budget_reservation_scopes", "reservation_key = 'rb'"))
            assertSame("0", store.usage(t).reserved)
            assertSame("0", store.usage(BUDGET_RUN).reserved)
            // The key was never reserved, so it can be reserved now.
            assertEquals(ReserveResult.Reserved, store.reserve("rb", listOf(t, BUDGET_RUN), jpy("300")))
        }
    }

    @Test
    fun `the tenant period row is created on first use of a month and is unique per scope and period`() {
        TestDb().use { db ->
            val store = newDbStore(db, MutableClock())
            assertEquals(0, db.count("budget_periods", "scope_id = '$t'"))
            store.reserve("p1", listOf(t), jpy("1"))
            assertEquals(1, db.count("budget_periods", "scope_id = '$t' AND period = '2026-10'"))
            assertNull(store.admission(listOf(t), jpy("1")))
        }
    }

    @Test
    fun `reserving in a month whose period row exists logs no warning, because no insert is attempted`() {
        TestDb().use { db ->
            val store = newDbStore(db, MutableClock())
            store.reserve("first", listOf(t), jpy("1")) // creates the row
            val (_, warnings) = collectWarnings {
                assertEquals(ReserveResult.Reserved, store.reserve("second", listOf(t), jpy("1")))
                assertEquals(ReserveResult.Reserved, store.reserve("third", listOf(t), jpy("1")))
            }
            assertEquals(emptyList(), warnings, "an existing period row must not produce a duplicate-key warning")
        }
    }

    @Test
    fun `two replicas creating the same missing month row at once both succeed, and the row is created once`() {
        repeat(5) { round ->
            TestDb().use { db ->
                val first = db.replicaDataSource()
                val second = db.replicaDataSource()
                try {
                    val stores = listOf(newDbStore(db, MutableClock(), database = connectDatabase(first)), newDbStore(db, MutableClock(), database = connectDatabase(second)))
                    val barrier = java.util.concurrent.CyclicBarrier(stores.size)
                    val results = java.util.concurrent.CopyOnWriteArrayList<ReserveResult>()
                    val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
                    val threads = stores.mapIndexed { i, store ->
                        Thread {
                            try {
                                barrier.await()
                                results.add(store.reserve("race-$round-$i", listOf(t), jpy("1")))
                            } catch (e: Throwable) {
                                errors.add(e)
                            }
                        }
                    }
                    threads.forEach { it.start() }
                    threads.forEach { it.join(30_000) }
                    assertTrue(errors.isEmpty(), "no thread may fail: $errors")
                    assertEquals(stores.size, results.size)
                    assertTrue(results.all { it == ReserveResult.Reserved }, "every reserve succeeds: $results")
                    assertEquals(1, db.count("budget_periods", "scope_id = '$t' AND period = '2026-10'"))
                } finally {
                    closeDataSource(first)
                    closeDataSource(second)
                }
            }
        }
    }

    /**
     * Captures WARN and above from the Exposed transaction logger (its name is "Exposed": the retry warning
     * "Transaction attempt #n failed" is logged there) and from the application loggers. Not root.
     */
    private fun <T> collectWarnings(block: () -> T): Pair<T, List<String>> {
        val events = java.util.concurrent.CopyOnWriteArrayList<ch.qos.logback.classic.spi.ILoggingEvent>()
        val loggers = listOf("Exposed", "net.kigawa").map { LoggerFactory.getLogger(it) as ch.qos.logback.classic.Logger }
        val appender = object : ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent>() {
            override fun append(event: ch.qos.logback.classic.spi.ILoggingEvent) {
                if (event.level.isGreaterOrEqual(ch.qos.logback.classic.Level.WARN)) events.add(event)
            }
        }.also { a -> a.start(); loggers.forEach { it.addAppender(a) } }
        try {
            return block() to events.map { it.formattedMessage }
        } finally {
            loggers.forEach { it.detachAppender(appender) }
        }
    }

    private fun assertSame(expected: String, actual: BigDecimal) =
        assertTrue(BigDecimal(expected).compareTo(actual) == 0, "expected $expected but was $actual")

    private fun micro(db: TestDb, scope: String, period: String): BigDecimal = transaction(db.database) {
        execQuery("SELECT committed_micro_yen FROM budget_periods WHERE scope_id = ? AND period = ?", scope, period) { it.getLong(1) }
            .single()
            .let { BigDecimal.valueOf(it, 6) }
    }
}
