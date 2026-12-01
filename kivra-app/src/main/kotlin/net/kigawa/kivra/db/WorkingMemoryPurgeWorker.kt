package net.kigawa.kivra.db

import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * Periodic removal of expired Working Memory rows (design #6 section 5.5). Working Memory is a rebuildable scratch
 * space, so a failed pass is only logged (class name, no content) and retried on the next tick; nothing here blocks
 * the Core.
 */
class WorkingMemoryPurgeWorker(
    private val purge: suspend () -> Int,
    private val interval: Duration = DEFAULT_INTERVAL,
) {
    init {
        require(!interval.isNegative && !interval.isZero) { "interval must be positive" }
    }

    /** One pass. Returns the number of removed rows, or null when it failed (logged). */
    suspend fun tick(): Int? = try {
        purge().also { if (it > 0) logger.info("working memory purge: removed={}", it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn("working memory purge failed: exception={}", e.javaClass.simpleName)
        null
    }

    /** Runs [tick] every [interval] in [scope] until the scope is cancelled. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            try {
                tick()
            } catch (e: CancellationException) {
                throw e
            }
            delay(interval.toMillis())
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(WorkingMemoryPurgeWorker::class.java)

        val DEFAULT_INTERVAL: Duration = Duration.ofHours(1)
    }
}
