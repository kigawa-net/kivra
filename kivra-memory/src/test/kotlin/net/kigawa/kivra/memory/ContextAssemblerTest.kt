package net.kigawa.kivra.memory

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The read pipeline (design #6 section 5.1 steps 3-5): exclusion, scoring, sections, conflicts and the budget trim. */
class ContextAssemblerTest {
    private val now = Instant.parse("2026-10-12T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val ctx = T.ctx(T.project)
    private val assembler = ContextAssembler(clock)

    private fun entry(
        id: String = "m1",
        version: Int = 1,
        status: MemoryStatus = MemoryStatus.ACTIVE,
        kind: MemoryKind = MemoryKind.SEMANTIC,
        scope: List<ScopeRef> = listOf(T.project),
        title: String = "gradle",
        summary: String = "use JDK 21",
        sensitivity: Sensitivity = Sensitivity.INTERNAL,
        provenance: MemoryProvenance = MemoryProvenance.PRIMARY_SOURCE,
        importance: Double = 0.5,
        confidence: Double = 0.9,
        pinned: Boolean = false,
        updatedAt: Instant = now,
        validFrom: Instant? = null,
        validUntil: Instant? = null,
        supersedes: List<MemoryId> = emptyList(),
    ) = MemoryEntry(
        id = MemoryId(id), version = version, status = status, kind = kind, scope = scope,
        title = title, summary = summary, body = null, sources = listOf(T.source()),
        provenance = provenance, confidence = confidence, importance = importance, sensitivity = sensitivity,
        validFrom = validFrom, validUntil = validUntil, retention = "default", supersedes = supersedes,
        pinned = pinned, createdAt = now, updatedAt = updatedAt,
        writtenBy = WriteProvenance("task-1", "exec-1", "agent:dev"),
    )

    private fun hit(e: MemoryEntry, score: Double = 0.5) = MemoryHit(e, score)

    @Test
    fun `unauthorized, superseded, expired and too sensitive entries are dropped and counted`() {
        val bundle = assembler.assemble(
            ctx,
            hits = listOf(
                hit(entry(id = "foreign", scope = listOf(ScopeRef.project("t2", "other")))),
                hit(entry(id = "superseded", status = MemoryStatus.SUPERSEDED)),
                hit(entry(id = "expired", validUntil = now.minusSeconds(60))),
                hit(entry(id = "future", validFrom = now.plusSeconds(60))),
                hit(entry(id = "secret", sensitivity = Sensitivity.CONFIDENTIAL)),
            ),
        )
        assertTrue(bundle.sections.isEmpty())
        assertEquals(
            listOf(Omitted(OmitReason.UNAUTHORIZED, 1), Omitted(OmitReason.STALE, 3), Omitted(OmitReason.SENSITIVITY, 1)),
            bundle.omitted,
        )
    }

    @Test
    fun `sections follow the fixed order and group by kind`() {
        val bundle = assembler.assemble(
            ctx,
            hits = listOf(
                hit(entry(id = "ex", kind = MemoryKind.EPISODIC, title = "e")),
                hit(entry(id = "kn", kind = MemoryKind.SEMANTIC, title = "k")),
                hit(entry(id = "pre", kind = MemoryKind.PREFERENCE, title = "p", provenance = MemoryProvenance.USER_STATED)),
            ),
        )
        assertEquals(listOf("preferences", "knowledge", "experience"), bundle.sections.map { it.name })
        assertEquals(listOf("pre"), bundle.sections[0].items.map { it.citationId.memoryId.value })
    }

    @Test
    fun `pinned entries are included without a search score`() {
        val pinned = entry(id = "pin", kind = MemoryKind.PREFERENCE, pinned = true, provenance = MemoryProvenance.USER_STATED)
        val bundle = assembler.assemble(ctx, hits = listOf(hit(entry(id = "hit"))), pinned = listOf(pinned))
        assertEquals(setOf("pin", "hit"), bundle.sections.flatMap { s -> s.items.map { it.citationId.memoryId.value } }.toSet())
        assertEquals("preferences", bundle.sections.first().name)
    }

    @Test
    fun `higher relevance and importance rank first`() {
        val bundle = assembler.assemble(
            ctx,
            hits = listOf(
                hit(entry(id = "low", title = "a"), score = 0.1),
                hit(entry(id = "high", title = "b"), score = 0.9),
            ),
        )
        assertEquals(
            listOf("high", "low"),
            bundle.sections.single().items.map { it.citationId.memoryId.value },
        )
    }

    @Test
    fun `conflicting entries are both kept and flagged`() {
        val bundle = assembler.assemble(
            ctx,
            hits = listOf(
                hit(entry(id = "a", title = "jdk", summary = "use JDK 21")),
                hit(entry(id = "b", title = "JDK", summary = "use JDK 25")),
            ),
        )
        assertEquals(2, bundle.sections.sumOf { it.items.size })
        assertTrue(ContextWarning.CONFLICT_UNRESOLVED in bundle.warnings)
    }

    @Test
    fun `agent_inferred entries are kept but flagged unverified`() {
        val bundle = assembler.assemble(
            ctx,
            hits = listOf(hit(entry(id = "guess", provenance = MemoryProvenance.AGENT_INFERRED, confidence = 0.4))),
        )
        assertTrue(ContextWarning.STALE_UNVERIFIED in bundle.warnings)
        assertFalse(bundle.sections.single().items.single().verified)
    }

    @Test
    fun `primary source entries are marked verified`() {
        val bundle = assembler.assemble(ctx, hits = listOf(hit(entry(id = "doc"))))
        assertTrue(bundle.sections.single().items.single().verified)
        assertFalse(ContextWarning.STALE_UNVERIFIED in bundle.warnings)
    }

    @Test
    fun `the budget trim drops the lowest scores and counts them`() {
        val bundle = assembler.assemble(
            ctx,
            hits = listOf(
                hit(entry(id = "a", title = "a"), score = 0.9),
                hit(entry(id = "b", title = "b"), score = 0.8),
                hit(entry(id = "c", title = "c"), score = 0.2),
                hit(entry(id = "d", title = "d"), score = 0.1),
            ),
            limits = ContextLimits(maxItems = 2),
        )
        assertEquals(listOf("a", "b"), bundle.sections.single().items.map { it.citationId.memoryId.value })
        assertEquals(listOf(Omitted(OmitReason.BUDGET, 2)), bundle.omitted)
    }

    @Test
    fun `a pinned entry is kept ahead of higher scoring hits under budget pressure`() {
        val stalePin = entry(
            id = "pin", title = "p", pinned = true, provenance = MemoryProvenance.AGENT_OBSERVED,
            importance = 0.0, updatedAt = now.minusSeconds(365L * 86400),
        )
        val bundle = assembler.assemble(
            ctx,
            hits = listOf(hit(entry(id = "a", title = "a"), score = 0.9)),
            pinned = listOf(stalePin),
            limits = ContextLimits(maxItems = 1),
        )
        assertEquals(listOf("pin"), bundle.sections.single().items.map { it.citationId.memoryId.value })
        assertEquals(listOf(Omitted(OmitReason.BUDGET, 1)), bundle.omitted)
    }

    @Test
    fun `pinned entries share the section room in score order`() {
        val bundle = assembler.assemble(
            ctx,
            hits = listOf(hit(entry(id = "a", title = "a"), score = 0.9)),
            pinned = listOf(
                entry(id = "pin1", title = "p1", pinned = true, provenance = MemoryProvenance.USER_STATED),
                entry(id = "pin2", title = "p2", pinned = true, provenance = MemoryProvenance.USER_STATED),
            ),
            limits = ContextLimits(maxItems = 2),
        )
        assertEquals(
            setOf("pin1", "pin2"),
            bundle.sections.flatMap { s -> s.items.map { it.citationId.memoryId.value } }.toSet(),
        )
        assertEquals(listOf(Omitted(OmitReason.BUDGET, 1)), bundle.omitted)
    }

    @Test
    fun `the newest version of a duplicated entry wins`() {
        val bundle = assembler.assemble(
            ctx,
            hits = listOf(hit(entry(id = "dup", version = 1)), hit(entry(id = "dup", version = 3), score = 0.1)),
        )
        assertEquals(listOf("M:dup@v3"), bundle.sections.single().items.map { it.citationId.value })
    }

    @Test
    fun `a degraded recall yields an empty bundle with the explicit warning`() {
        val bundle = assembler.assemble(ctx, hits = emptyList(), degraded = true)
        assertTrue(bundle.sections.isEmpty())
        assertEquals(setOf(ContextWarning.MEMORY_UNAVAILABLE), bundle.warnings)
    }
}
