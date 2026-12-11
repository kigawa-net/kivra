package net.kigawa.kivra.fx

import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import net.kigawa.kivra.modelgateway.FxConfig
import net.kigawa.kivra.modelgateway.FxRates
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("net.kigawa.kivra.fx.FxRateRefresher")

/** One reference rate as reported by the source: the rate before the margins, and the date it applies to. */
data class FxQuote(val usdJpy: BigDecimal, val asOf: LocalDate)

/** Where the refresher reads the reference rate. Implementations throw on failure; the refresher never fabricates a rate. */
interface FxQuoteSource {
    fun latest(): FxQuote
}

/**
 * Frankfurter (the ECB reference rate; no key). The same source as `scripts/fx-refresh.py`, so the automatic and the manual
 * refreshes agree. The response body is never put in an error message (it is not a secret, but it is large).
 */
class FrankfurterFxQuoteSource(
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
    private val baseUrl: String = "https://api.frankfurter.dev/v1",
) : FxQuoteSource {
    private val json = Json { ignoreUnknownKeys = true }

    override fun latest(): FxQuote {
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/latest?base=USD&symbols=JPY"))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .header("User-Agent", "kivra-fx-refresher")
            .GET()
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) throw IllegalStateException("fx api answered ${response.statusCode()}")
        val obj = json.parseToJsonElement(response.body()).let { it as? kotlinx.serialization.json.JsonObject }
            ?: throw IllegalStateException("fx api response is not an object")
        val date = (obj["date"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            ?: throw IllegalStateException("fx api response has no date")
        val rates = obj["rates"] as? kotlinx.serialization.json.JsonObject
            ?: throw IllegalStateException("fx api response has no rates")
        val jpy = (rates["JPY"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBigDecimalOrNull()
            ?: throw IllegalStateException("fx api response has no JPY rate")
        return FxQuote(jpy, LocalDate.parse(date))
    }
}

/** Settings for the automatic refresh. Off by default: turning it on changes where the rate comes from. */
data class FxRefreshSettings(val enabled: Boolean, val interval: Duration) {
    companion object {
        const val ENV_ENABLED = "KIVRA_FX_REFRESH_ENABLED"
        const val ENV_INTERVAL_HOURS = "KIVRA_FX_REFRESH_INTERVAL_HOURS"
        val DEFAULT_INTERVAL: Duration = Duration.ofHours(24)
        val DISABLED = FxRefreshSettings(false, DEFAULT_INTERVAL)

        fun fromEnv(env: Map<String, String>): FxRefreshSettings {
            val raw = env[ENV_ENABLED]?.trim()
            if (raw != "true") return DISABLED
            val hours = env[ENV_INTERVAL_HOURS]?.trim()?.takeIf { it.isNotEmpty() }?.let {
                it.toLongOrNull()?.takeIf { h -> h in 1..168 } ?: throw IllegalArgumentException("$ENV_INTERVAL_HOURS must be 1..168")
            }
            return FxRefreshSettings(true, hours?.let { Duration.ofHours(it) } ?: DEFAULT_INTERVAL)
        }
    }
}

/**
 * Fetches the reference rate once a day and stores it (V69), so an operator's env no longer has to be refreshed by hand.
 * The env stays the seed and the manual override: a stored rate is used only when its as-of is newer than the env's
 * ([FxRates.withStoredRate]). Every failure is logged (class name only) and leaves the settings in force untouched: a
 * failed fetch must never make the rate older or fabricate one.
 */
class FxRateRefresher(
    private val envConfig: FxConfig,
    private val store: DbFxRateStore,
    private val rates: FxRates,
    private val source: FxQuoteSource,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
    private val interval: Duration = FxRefreshSettings.DEFAULT_INTERVAL,
) {
    /** Applies the newest stored rate to the settings in force. Call once at startup, before the first refresh. */
    fun loadStored() {
        try {
            val latest = store.latest() ?: return
            rates.update(rates.withStoredRate(envConfig, latest.usdJpy, latest.asOf.atStartOfDay(java.time.ZoneOffset.UTC).toInstant()))
        } catch (e: Exception) {
            logger.warn("fx rate: loading the stored rate failed, exception={}", e.javaClass.simpleName)
        }
    }

    /**
     * Fetches, validates and stores one rate, then applies it. Returns the quote when it was stored, null when it was
     * rejected or the fetch failed. The source's rate is refused when it is outside 1..1000 JPY, dated in the future, or
     * more than five days old (the same bounds as the manual script).
     */
    fun refreshOnce(): FxQuote? {
        val quote = try {
            source.latest()
        } catch (e: Exception) {
            logger.warn("fx rate: fetch failed, exception={}", e.javaClass.simpleName)
            return null
        }
        if (quote.usdJpy < BigDecimal.ONE || quote.usdJpy > BigDecimal(1000)) {
            logger.warn("fx rate: fetched rate is outside 1..1000, ignored")
            return null
        }
        val today = LocalDate.ofInstant(clock.instant(), java.time.ZoneOffset.UTC)
        if (quote.asOf.isAfter(today)) {
            logger.warn("fx rate: fetched as-of is in the future, ignored")
            return null
        }
        val asOfInstant = quote.asOf.atStartOfDay(java.time.ZoneOffset.UTC).toInstant()
        if (Duration.between(asOfInstant, clock.instant()) > Duration.ofDays(5)) {
            logger.warn("fx rate: fetched as-of is more than 5 days old, ignored")
            return null
        }
        return try {
            store.record(quote.usdJpy, quote.asOf, "FRANKFURTER", clock)
            rates.update(rates.withStoredRate(envConfig, quote.usdJpy, asOfInstant))
            logger.info("fx rate: stored asOf={} (USD/JPY accepted)", quote.asOf)
            quote
        } catch (e: Exception) {
            logger.warn("fx rate: storing the fetched rate failed, exception={}", e.javaClass.simpleName)
            null
        }
    }

    /** Runs [refreshOnce] at startup and then once per [interval] in [scope]. Stops when the scope is cancelled. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            try {
                refreshOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("fx rate: refresh failed, exception={}", e.javaClass.simpleName)
            }
            delay(interval.toMillis())
        }
    }
}
