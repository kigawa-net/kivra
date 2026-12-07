package net.kigawa.kivra.db

import java.time.Clock
import java.time.LocalDateTime
import net.kigawa.kivra.config.CLAUDE_ACCOUNT_ID_PATTERN
import net.kigawa.kivra.config.ClaudeAccountOption
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction

/**
 * A named Claude account (V68, ADR 0010 追補 9). Only the non-secret WIF ids are kept here; the credentials stay in the proxy.
 * [toString] never shows the ids.
 */
data class ClaudeAccountRow(
    val accountId: String,
    val label: String,
    val federationRuleId: String,
    val organizationId: String,
    val serviceAccountId: String,
    val workspaceId: String,
    val createdAt: LocalDateTime,
) {
    override fun toString(): String = "ClaudeAccountRow(accountId=$accountId, labelChars=${label.length})"
}

/**
 * The registry of named Claude accounts that an operator adds from the settings screen. The ids are validated with the same
 * pattern as the agent and the proxy. A row is replaced on PUT of the same id; nothing is cascaded to projects.
 */
class ClaudeAccountRepository(private val database: Database, private val clock: Clock) {

    fun list(): List<ClaudeAccountRow> = transaction(database) {
        execQuery(
            "SELECT account_id, label, federation_rule_id, organization_id, service_account_id, workspace_id, created_at " +
                "FROM claude_accounts ORDER BY account_id",
        ) { rs ->
            ClaudeAccountRow(
                accountId = rs.getString(1),
                label = rs.getString(2),
                federationRuleId = rs.getString(3),
                organizationId = rs.getString(4),
                serviceAccountId = rs.getString(5),
                workspaceId = rs.getString(6),
                createdAt = rs.getTimestamp(7).toLocalDateTime(),
            )
        }
    }

    fun get(accountId: String): ClaudeAccountRow? = transaction(database) {
        execQuery(
            "SELECT account_id, label, federation_rule_id, organization_id, service_account_id, workspace_id, created_at " +
                "FROM claude_accounts WHERE account_id = ?",
            accountId,
        ) { rs ->
            ClaudeAccountRow(
                accountId = rs.getString(1),
                label = rs.getString(2),
                federationRuleId = rs.getString(3),
                organizationId = rs.getString(4),
                serviceAccountId = rs.getString(5),
                workspaceId = rs.getString(6),
                createdAt = rs.getTimestamp(7).toLocalDateTime(),
            )
        }.firstOrNull()
    }

    /** Inserts or replaces the account. The caller validates the values; this only re-checks the id shape. */
    fun put(
        accountId: String,
        label: String,
        federationRuleId: String,
        organizationId: String,
        serviceAccountId: String,
        workspaceId: String,
    ): Boolean = transaction(database) {
        require(CLAUDE_ACCOUNT_ID_PATTERN.matches(accountId)) { "Invalid Claude account ID" }
        execUpdate(
            """
            INSERT INTO claude_accounts (account_id, label, federation_rule_id, organization_id, service_account_id, workspace_id, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE label = VALUES(label), federation_rule_id = VALUES(federation_rule_id),
                organization_id = VALUES(organization_id), service_account_id = VALUES(service_account_id),
                workspace_id = VALUES(workspace_id)
            """.trimIndent(),
            accountId, label, federationRuleId, organizationId, serviceAccountId, workspaceId,
            LocalDateTime.now(clock),
        )
        true
    }

    /** Returns false when the account does not exist. */
    fun delete(accountId: String): Boolean = transaction(database) {
        execUpdate("DELETE FROM claude_accounts WHERE account_id = ?", accountId) > 0
    }
}

/**
 * The choices the settings screen offers: the accounts an operator registered (V68) plus the environment seed
 * (`KIVRA_CLAUDE_ACCOUNTS`, kept for the deployments that set it). A registered account wins on a duplicate id.
 */
internal class ClaudeAccountCatalog(
    private val repo: ClaudeAccountRepository? = null,
    private val seed: List<ClaudeAccountOption> = emptyList(),
) {
    fun available(): List<ClaudeAccountOption> {
        val registered = repo?.list()?.map { ClaudeAccountOption(it.accountId, it.label) } ?: emptyList()
        return (registered + seed).distinctBy { it.id }.sortedBy { it.id }
    }

    fun contains(id: String): Boolean = available().any { it.id == id }

    /** The ids the proxy may route: every registered account and every seed. */
    fun ids(): List<String> = available().map { it.id }
}
