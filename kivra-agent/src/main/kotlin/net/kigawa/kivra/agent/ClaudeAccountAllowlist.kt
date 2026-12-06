package net.kigawa.kivra.agent

import net.kigawa.kivra.agent.docker.DockerPatterns

/**
 * The named Claude accounts this agent may use (ADR 0010 追補 9).
 *
 * It implements [Set] so every existing check reads it unchanged: the executor's check of a claimed account, the Job builders and the
 * guards that re-read `ANTHROPIC_BASE_URL`. The set is *refreshable* instead of frozen at the start: when the operator does not pin the
 * list with [AgentConfig.ENV_ALLOWED_CLAUDE_ACCOUNTS], the agent reads it from kivra, so an account registered on the settings screen is
 * accepted without editing the deployment and without a restart.
 *
 * The refreshed part is replaced atomically, so a request never reads a half-applied refresh. An id that is not the shape the proxy and
 * the builders accept is refused and the previous set stays: a bad answer from kivra can never widen the set with a value that could
 * reach a container. Duplicates are folded away rather than refused.
 *
 * [fixed] is always allowed and is never refreshed: it is the operator's `KIVRA_AGENT_ALLOWED_CLAUDE_ACCOUNTS`, or the configured
 * fallback account when that list is not pinned.
 */
class ClaudeAccountAllowlist(
    /** Always allowed, never refreshed. */
    private val fixed: Set<String> = emptySet(),
    /** False when the operator pinned the list with the environment: kivra cannot add to it. */
    private val refreshable: Boolean = false,
) : AbstractSet<String>() {
    @Volatile
    private var registered: Set<String> = emptySet()

    /** Whether kivra's registry may add to [fixed]. The agent starts the refresher only when this is true. */
    val isRefreshable: Boolean get() = refreshable

    /**
     * Replaces the refreshed part with [ids]. Returns false, keeping the previous set, when an id is not a valid account id or when this
     * list is not refreshable. Nothing here logs an id.
     */
    fun refresh(ids: Collection<String>): Boolean {
        if (!refreshable) return false
        val validated = HashSet<String>(ids.size)
        for (id in ids) {
            if (!DockerPatterns.ACCOUNT.matches(id)) return false
            validated.add(id)
        }
        registered = validated
        return true
    }

    /** The effective set: the fixed part plus the last good answer. */
    private fun effective(): Set<String> = if (registered.isEmpty()) fixed else fixed + registered

    override val size: Int get() = effective().size

    override fun isEmpty(): Boolean = effective().isEmpty()

    override fun contains(element: String): Boolean = element in fixed || element in registered

    override fun containsAll(elements: Collection<String>): Boolean = elements.all { contains(it) }

    override fun iterator(): Iterator<String> = effective().iterator()

    override fun toString(): String = "ClaudeAccountAllowlist(size=${size})"
}
