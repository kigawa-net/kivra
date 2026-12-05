package net.kigawa.kivra.github

/**
 * The `kivra-head-sha:` marker that kivra writes into its own pull request bodies (design #9 section 5.3, ADR 0014 C4). A marker is a
 * line of exactly `kivra-head-sha:<40 hex>`. The helpers here only read and move that one line; every other line of the body is kept as it
 * is, so a person's edits survive a marker update.
 */
object HeadMarker {
    private val LINE = Regex("(?m)^kivra-head-sha:([0-9a-f]{40})$")
    private val SHA40 = Regex("[0-9a-f]{40}")

    /** The SHA of the marker line of [body], or null when there is no such line (or more than one). */
    fun of(body: String): String? {
        val found = LINE.findAll(body).map { it.groupValues[1] }.toList()
        return found.singleOrNull()
    }

    /**
     * [body] with its single marker line set to [headSha]. Null when the body has no marker line, or more than one (an ambiguous body is
     * never rewritten), or when [headSha] is not a lowercase 40-character SHA.
     */
    fun withHead(body: String, headSha: String): String? {
        if (!SHA40.matches(headSha)) return null
        val matches = LINE.findAll(body).toList()
        if (matches.size != 1) return null
        return body.replaceRange(matches.single().range, "kivra-head-sha:$headSha")
    }
}
