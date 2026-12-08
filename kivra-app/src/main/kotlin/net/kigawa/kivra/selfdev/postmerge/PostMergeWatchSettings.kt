package net.kigawa.kivra.selfdev.postmerge

import java.time.Duration

/**
 * How long `main` is watched after an automatic merge (ADR 0014 section 4, ADR 0030). Read only when the automatic merge is enabled:
 * with it off nothing is read and nothing is watched.
 *
 * `KIVRA_SELFDEV_MAIN_CI_WATCH_MINUTES` is a whole number of minutes in 1..1440; the default is the 60 of ADR 0014 (暫定). Anything else
 * fails the startup, naming the variable but never echoing the value (the same shape as the other settings).
 */
class PostMergeWatchSettings private constructor(val window: Duration) {
    companion object {
        const val ENV_WINDOW_MINUTES = "KIVRA_SELFDEV_MAIN_CI_WATCH_MINUTES"
        const val DEFAULT_MINUTES = 60L
        const val MAX_MINUTES = 1440L

        /** The default window; used when the automatic merge is off, so nothing is read. */
        val DEFAULT = PostMergeWatchSettings(Duration.ofMinutes(DEFAULT_MINUTES))

        fun fromEnv(env: Map<String, String>): PostMergeWatchSettings {
            val raw = env[ENV_WINDOW_MINUTES] ?: return DEFAULT
            val minutes = raw.trim().toLongOrNull()
                ?: throw IllegalArgumentException("$ENV_WINDOW_MINUTES must be an integer")
            require(minutes in 1..MAX_MINUTES) { "$ENV_WINDOW_MINUTES must be between 1 and $MAX_MINUTES" }
            return PostMergeWatchSettings(Duration.ofMinutes(minutes))
        }
    }
}
