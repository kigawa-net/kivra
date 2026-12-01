package net.kigawa.kivra.recl

import kotlinx.coroutines.CancellationException
import net.kigawa.kivra.agent.AgentRunOutcome
import net.kigawa.kivra.core.TaskSnapshot
import net.kigawa.kivra.memory.ScopeRef
import net.kigawa.kivra.memory.SecretFilter
import net.kigawa.kivra.memory.WorkingMemoryStore
import org.slf4j.LoggerFactory

/**
 * What happens to memory when a run reaches a terminal outcome (design #6 section 5.5 / 6.2):
 * the Working Memory of the run is closed with the right retention window (24h on success, 7d on failure) and an
 * episodic summary is written through [ReclSummaryWriter].
 *
 * Both steps are best-effort and independent: a failure of one is logged (class name only) and never fails the run.
 * Only terminal outcomes are recorded; Busy / NotAcquired / Halted and the like mean the run continues elsewhere.
 */
class RunCompletionRecorder(
    private val workingMemory: WorkingMemoryStore?,
    private val summaryWriter: ReclSummaryWriter?,
    /** Null when recl is off: the Working Memory is still closed, but nothing is written to memory. */
    private val memoryScope: ScopeRef?,
) {
    private val logger = LoggerFactory.getLogger(RunCompletionRecorder::class.java)

    suspend fun record(runId: String, task: TaskSnapshot, outcome: AgentRunOutcome, traceId: String) {
        val kind = classify(outcome) ?: return
        workingMemory?.let { wm ->
            try {
                wm.finish(runId, failed = kind == Kind.FAILED)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("run completion: working memory finish failed runId={}, exception={}", runId, e.javaClass.simpleName)
            }
        }
        val writer = summaryWriter
        val scope = memoryScope
        if (writer == null || scope == null) return
        val summary = summaryOf(outcome)
        if (SecretFilter.containsSecret(summary)) {
            // The summary is derived from run data; a secret must never reach memory. Skip the write, keep the run.
            logger.warn("run completion: summary looks like a secret, skipping memory write runId={}", runId)
            return
        }
        try {
            writer.writeRunSummary(
                runId = runId,
                taskId = task.id.value,
                scope = scope,
                title = task.title,
                summary = summary,
                outcome = kind.toRunOutcome(),
                traceId = traceId,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("run completion: summary write failed runId={}, exception={}", runId, e.javaClass.simpleName)
        }
    }

    private enum class Kind { SUCCEEDED, FAILED, CANCELLED }

    private fun classify(outcome: AgentRunOutcome): Kind? = when (outcome) {
        is AgentRunOutcome.Completed -> Kind.SUCCEEDED
        is AgentRunOutcome.Failed -> Kind.FAILED
        AgentRunOutcome.Cancelled -> Kind.CANCELLED
        else -> null
    }

    private fun Kind.toRunOutcome(): ReclSummaryWriter.RunOutcome = when (this) {
        Kind.SUCCEEDED -> ReclSummaryWriter.RunOutcome.SUCCEEDED
        Kind.FAILED -> ReclSummaryWriter.RunOutcome.FAILED
        Kind.CANCELLED -> ReclSummaryWriter.RunOutcome.CANCELLED
    }

    private fun summaryOf(outcome: AgentRunOutcome): String = when (outcome) {
        is AgentRunOutcome.Completed -> "run completed, state=${outcome.runState.name}"
        is AgentRunOutcome.Failed -> "run failed: ${outcome.reason}".take(2000)
        else -> "run cancelled"
    }
}
