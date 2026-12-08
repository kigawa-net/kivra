package net.kigawa.kivra.fx

import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import net.kigawa.kivra.db.execQuery
import net.kigawa.kivra.db.execUpdate
import net.kigawa.kivra.db.utcNow
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction

/** The newest stored reference rate (V69 `fx_rate`). [asOf] is the date the source reported; [fetchedAt] is when we wrote it. */
data class StoredFxRate(val usdJpy: BigDecimal, val asOf: LocalDate, val fetchedAt: Instant)

/** The database side of the automatic FX refresh. One row per successful fetch; readers take the newest by as-of. */
class DbFxRateStore(private val database: Database) {

    fun latest(): StoredFxRate? = transaction(database) {
        execQuery(
            "SELECT usd_jpy, as_of, fetched_at FROM fx_rate ORDER BY as_of DESC, id DESC LIMIT 1",
        ) { rs ->
            StoredFxRate(
                usdJpy = rs.getBigDecimal(1),
                asOf = rs.getDate(2).toLocalDate(),
                // Stored as UTC DATETIME. Read it as a LocalDateTime to avoid the JVM's default zone shifting it.
                fetchedAt = rs.getObject(3, java.time.LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
            )
        }.firstOrNull()
    }

    fun record(usdJpy: BigDecimal, asOf: LocalDate, source: String, clock: Clock = Clock.systemUTC()) {
        transaction(database) {
            execUpdate(
                "INSERT INTO fx_rate (usd_jpy, as_of, fetched_at, source) VALUES (?, ?, ?, ?)",
                usdJpy, asOf, utcNow(clock), source,
            )
        }
    }

    /** Keeps the table small: deletes rows fetched before [before]. Not required for correctness. */
    fun purgeFetchedBefore(before: Instant): Int = transaction(database) {
        execUpdate(
            "DELETE FROM fx_rate WHERE fetched_at < ?",
            java.time.LocalDateTime.ofInstant(before, ZoneOffset.UTC),
        )
    }
}
