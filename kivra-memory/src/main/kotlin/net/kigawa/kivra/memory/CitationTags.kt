package net.kigawa.kivra.memory

/**
 * Citation tags of the agent's output (design #6 section 5.3, test T-CITE-1): `[M:<id>@v<n>]`, optionally without the brackets.
 * The extractor returns ids only — never the surrounding text — deduplicated in first-seen order and capped, so a summary that
 * repeats or floods tags cannot produce an unbounded audit.
 */
object CitationTags {
    /** The version must end at the tag boundary: `@v12345` inside a longer number is not a citation. */
    private val TAG = Regex("""\[?(M:[A-Za-z0-9._-]{1,128}@v[0-9]{1,9})(?![0-9])]?""")

    fun extract(text: String, limit: Int = MAX_TAGS): List<CitationId> {
        require(limit > 0) { "limit must be positive" }
        val out = LinkedHashSet<CitationId>()
        for (m in TAG.findAll(text)) {
            if (out.size >= limit) break
            // CitationId validates the shape again; a malformed capture is skipped rather than failing the caller.
            runCatching { CitationId(m.groupValues[1]) }.getOrNull()?.let { out += it }
        }
        return out.toList()
    }

    /** The most tags one summary can report. */
    const val MAX_TAGS = 50
}
