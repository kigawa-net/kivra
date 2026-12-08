package net.kigawa.kivra.modelgateway

import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * The FX settings in force, swapped at run time by the automatic refresher (design 13 B2). Readers get a consistent
 * [FxConfig] through [current]; the refresher calls [update] after it stored a newer rate.
 *
 * The environment stays authoritative for the margins and the maximum age: [withStoredRate] only replaces the rate and the
 * as-of, and only when the stored as-of is newer than the environment's. An operator's env change therefore still wins
 * until the next refresh, and a stored rate can never make the settings older than the env.
 */
class FxRates(initial: FxConfig) {
    private val ref = AtomicReference(initial)

    fun current(): FxConfig = ref.get()

    fun update(config: FxConfig) {
        ref.set(config)
    }

    /** True when the stored as-of is newer than the env's as-of (or the env has none). Ties keep the env. */
    fun storedIsNewer(env: FxConfig, storedAsOf: Instant): Boolean {
        val envAsOf = env.fxAsOf ?: return true
        return storedAsOf.isAfter(envAsOf)
    }

    /**
     * Applies a stored rate (the reference rate before the margins) and its as-of to [env] when the stored one is newer.
     * Returns the config actually in force after the call; the caller writes it to [update].
     */
    fun withStoredRate(env: FxConfig, storedRate: BigDecimal, storedAsOf: Instant): FxConfig =
        if (storedIsNewer(env, storedAsOf)) env.copy(usdJpyRate = storedRate, fxAsOf = storedAsOf) else env
}
