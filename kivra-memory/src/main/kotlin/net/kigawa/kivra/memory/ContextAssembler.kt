package net.kigawa.kivra.memory

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Weights of the selection score (design #6 section 5.1 step 3):
 * `score = w_rel*relevance + w_imp*importance + w_fresh*freshness + w_prov*provenance_weight`.
 * They are configuration, not policy: tuning them never widens what may be handed to a model.
 */
data class AssemblerWeights(
    val relevance: Double = 0.4,
    val importance: Double = 0.3,
    val freshness: Double = 0.2,
    val provenance: Double = 0.1,
) {
    init {
        val all = listOf(relevance, importance, freshness, provenance)
        require(all.all { it >= 0.0 }) { "weights must not be negative" }
        require(all.sum() > 0.0) { "at least one weight must be positive" }
    }
}

/** Hard caps applied while assembling. [maxSensitivity] is the Policy-decided ceiling for the audience. */
data class ContextLimits(
    val maxSensitivity: Sensitivity = Sensitivity.INTERNAL,
    val maxItems: Int = 40,
    val maxItemsPerSection: Int = 20,
) {
    init {
        require(maxSensitivity != Sensitivity.RESTRICTED) { "restricted memory is never handed to a model" }
        require(maxItems > 0 && maxItemsPerSection > 0) { "limits must be positive" }
    }
}

/**
 * Context Assembler (design #6 section 5.1 steps 3-5). Turns provider results into a [ContextBundle]:
 * exclusion (unauthorized / not ACTIVE / expired / above the sensitivity cap), duplicate removal, conflict
 * detection, selection scoring, fixed section order and a budget trim. Everything the provider returns is
 * re-verified here; a faulty adapter can only cause omissions, never a leak.
 */
class ContextAssembler(
    private val clock: Clock = Clock.systemUTC(),
    private val weights: AssemblerWeights = AssemblerWeights(),
    /** Age at which freshness halves. */ private val freshnessHalfLife: Duration = Duration.ofDays(30),
) {
    init {
        require(!freshnessHalfLife.isNegative && !freshnessHalfLife.isZero) { "freshness half-life must be positive" }
    }

    fun assemble(
        ctx: AccessContext,
        hits: List<MemoryHit>,
        pinned: List<MemoryEntry> = emptyList(),
        degraded: Boolean = false,
        limits: ContextLimits = ContextLimits(),
        bundleId: String = UUID.randomUUID().toString(),
    ): ContextBundle {
        val now = clock.instant()
        val omitted = LinkedHashMap<OmitReason, Int>()

        // Fail closed FIRST, then deduplicate: a faulty provider could return the same id twice with a different
        // scope, and a tampered duplicate must never shadow the entry the caller is allowed to see.
        val permitted = LinkedHashMap<String, Candidate>()
        for ((entry, relevance) in pinned.map { it to 1.0 } + hits.map { it.entry to it.score }) {
            when {
                !ctx.permitsEntry(entry) -> omitted.merge(OmitReason.UNAUTHORIZED, 1, Int::plus)
                entry.status != MemoryStatus.ACTIVE -> omitted.merge(OmitReason.STALE, 1, Int::plus)
                entry.sensitivity > limits.maxSensitivity -> omitted.merge(OmitReason.SENSITIVITY, 1, Int::plus)
                entry.validUntil != null && !entry.validUntil.isAfter(now) -> omitted.merge(OmitReason.STALE, 1, Int::plus)
                entry.validFrom != null && entry.validFrom.isAfter(now) -> omitted.merge(OmitReason.STALE, 1, Int::plus)
                else -> {
                    val current = permitted[entry.id.value]
                    permitted[entry.id.value] = when {
                        current == null -> Candidate(entry, relevance)
                        entry.version > current.entry.version -> Candidate(entry, maxOf(relevance, current.relevance))
                        entry.version == current.entry.version -> current.copy(relevance = maxOf(relevance, current.relevance))
                        else -> current
                    }
                }
            }
        }
        val kept = permitted.values.map { it.copy(score = scoreOf(it.entry, it.relevance, now)) }

        val warnings = LinkedHashSet<ContextWarning>()
        if (degraded) warnings += ContextWarning.MEMORY_UNAVAILABLE
        if (kept.any { it.entry.provenance == MemoryProvenance.AGENT_INFERRED }) warnings += ContextWarning.STALE_UNVERIFIED
        if (hasUnresolvedConflict(kept)) warnings += ContextWarning.CONFLICT_UNRESOLVED

        // Pinned entries were explicitly requested: they take their section slots first (in score order)
        // so the budget never silently drops them in favour of search hits. They still consume budget;
        // if pinned alone exceed the room, the excess is BUDGET-omitted like everything else.
        val pinnedIds = pinned.map { it.id }.toSet()
        val bySection = kept.groupBy { sectionOf(it.entry.kind) }
            .toSortedMap(compareBy { SECTION_ORDER.indexOf(it) })

        val sections = ArrayList<ContextSection>()
        var remaining = limits.maxItems
        for ((name, group) in bySection) {
            if (remaining <= 0) {
                omitted.merge(OmitReason.BUDGET, group.size, Int::plus)
                continue
            }
            val sorted = group.sortedWith(compareByDescending<Candidate> { it.score }.thenBy { it.entry.id.value })
            val (pinnedFirst, rest) = sorted.partition { it.entry.id in pinnedIds }
            val room = minOf(limits.maxItemsPerSection, remaining)
            val taken = (pinnedFirst + rest).take(room)
            if (taken.size < sorted.size) omitted.merge(OmitReason.BUDGET, sorted.size - taken.size, Int::plus)
            remaining -= taken.size
            sections += ContextSection(name, taken.map { ContextItem.from(it.entry) })
        }

        return ContextBundle(
            bundleId = bundleId,
            traceId = ctx.traceId,
            executionId = ctx.executionId,
            taskId = ctx.taskId,
            maxSensitivity = limits.maxSensitivity,
            sections = sections,
            omitted = omitted.map { (reason, count) -> Omitted(reason, count) },
            warnings = warnings,
        )
    }

    private data class Candidate(val entry: MemoryEntry, val relevance: Double, val score: Double = 0.0)

    private fun scoreOf(e: MemoryEntry, relevance: Double, now: Instant): Double {
        val age = Duration.between(e.updatedAt, now).let { if (it.isNegative) Duration.ZERO else it }
        val halfLife = freshnessHalfLife.toMillis().coerceAtLeast(1)
        val freshness = Math.pow(0.5, age.toMillis().toDouble() / halfLife)
        return weights.relevance * relevance.coerceIn(0.0, 1.0) +
            weights.importance * e.importance +
            weights.freshness * freshness +
            weights.provenance * PROVENANCE_WEIGHT.getValue(e.provenance)
    }

    /**
     * Conflicting entries (same kind and title, different summary) are BOTH kept and flagged, never silently
     * resolved: the caller decides (design #6 section 6.3, test T-CONF-2).
     */
    private fun hasUnresolvedConflict(kept: List<Candidate>): Boolean =
        kept.groupBy { it.entry.kind to it.entry.title.trim().lowercase() }
            .any { (_, group) -> group.map { it.entry.summary }.distinct().size > 1 }

    private fun sectionOf(kind: MemoryKind): String = when (kind) {
        MemoryKind.PREFERENCE -> "preferences"
        MemoryKind.SEMANTIC, MemoryKind.PROCEDURAL -> "knowledge"
        MemoryKind.EPISODIC -> "experience"
    }

    private companion object {
        /** Fixed order (design #6 section 5.1 step 5). The task and working sections are supplied outside this class. */
        val SECTION_ORDER = listOf("preferences", "knowledge", "experience")
        val PROVENANCE_WEIGHT = mapOf(
            MemoryProvenance.USER_STATED to 1.0,
            MemoryProvenance.PRIMARY_SOURCE to 0.9,
            MemoryProvenance.AGENT_OBSERVED to 0.6,
            MemoryProvenance.AGENT_INFERRED to 0.3,
        )
    }
}
