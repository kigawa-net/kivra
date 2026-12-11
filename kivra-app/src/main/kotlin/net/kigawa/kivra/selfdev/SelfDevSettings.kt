package net.kigawa.kivra.selfdev

import java.io.File
import java.time.Duration
import net.kigawa.kivra.auth.AgentApiSettings
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.github.RsaJwtSigner
import net.kigawa.kivra.modelgateway.FxConfig

/** A secret value. [toString] never shows it, so a settings dump cannot leak it. */
class Secret(private val value: String) {
    fun reveal(): String = value
    override fun toString(): String = "Secret(***)"
}

/**
 * How the self-development worker authenticates to GitHub. Exactly one method is configured (fail-closed). [toString]
 * never shows a value.
 */
sealed class GitHubAuth {
    /** A personal access token. Kept for compatibility; a GitHub App is recommended. */
    class Pat(val token: Secret) : GitHubAuth() {
        override fun toString(): String = "GitHubAuth.Pat(***)"
    }

    /** A GitHub App installation: the App ID, the installation ID and the PEM private key. */
    class App(val appId: String, val installationId: Long, val privateKeyPem: Secret) : GitHubAuth() {
        override fun toString(): String = "GitHubAuth.App(***)"
    }
}

/** Which forge the self-development worker writes to. Forgejo is the canonical forge of this deployment; GitHub is kept for compatibility. */
enum class SelfDevForge { GITHUB, FORGEJO }

/**
 * Forgejo (Gitea API) settings. [apiBase] ends at the API root (for example `https://git.kigawa.net/api/v1`). [botUserId] is the Gitea
 * user id of the pull request author. [toString] never shows the token.
 */
class ForgejoSettings(val token: Secret, val apiBase: String, val botUserId: Secret) {
    override fun toString(): String = "ForgejoSettings(apiBase=$apiBase, token=***)"
}

/**
 * Anthropic Workload Identity Federation settings (ADR 0008 part 7). The IDs are not secret, but they are held in [Secret] so a
 * settings dump cannot print them. [identityTokenFile] is a path to the projected ServiceAccount token; it is read at exchange time,
 * not at startup, because the pod may start before the file appears.
 */
class AnthropicWifSettings(
    val federationRuleId: Secret,
    val organizationId: Secret,
    val serviceAccountId: Secret,
    val workspaceId: Secret?,
    val identityTokenFile: Secret,
) {
    override fun toString(): String = "AnthropicWifSettings(***)"
}

/**
 * Self-development settings from the environment (ADR 0008 part 7, Issue #56). Fail-closed:
 *
 * - `KIVRA_SELFDEV_ENABLED` is on by default: unset or empty means on, `true` means on, and only an explicit `false` turns it off.
 *   Any other value is a startup failure. While it is off, **no other self-development variable is read**: no secret, no registry
 *   file, no GitHub or model client. [enabled] is false and [config] is null.
 * - When it is `true`, the deployment must use `KIVRA_AUTH_MODE=oidc-jwt` and must not be `KIVRA_RUNTIME_ENV=development`.
 *   The required settings must all be present. Every failure message names the variable, never its value.
 * - GitHub authentication is either `KIVRA_SELFDEV_GITHUB_TOKEN` (a PAT) or the three `KIVRA_SELFDEV_GITHUB_APP_*` variables
 *   (a GitHub App). Both, or neither, is a startup failure.
 * - Anthropic authentication is either `KIVRA_SELFDEV_ANTHROPIC_API_KEY` (a static key) or the Workload Identity Federation
 *   variables (`KIVRA_SELFDEV_ANTHROPIC_FEDERATION_RULE_ID`, `_ORGANIZATION_ID`, `_SERVICE_ACCOUNT_ID`, `_IDENTITY_TOKEN_FILE`,
 *   and the optional `_WORKSPACE_ID`). Exactly one method: both, neither, or a partial federation setup is a startup failure.
 * - `KIVRA_SELFDEV_GITHUB_APP_BOT_USER_ID` is required (a positive integer, the GitHub user id of the PR author: the App bot, or the
 *   owner of the PAT). A merge is verified only when the pull request was opened by this id (ADR 0008 part 7, #56).
 *
 * [toString] never shows a secret or a path to a secret.
 */
class SelfDevSettings private constructor(
    val enabled: Boolean,
    /** Present only when [enabled]. */
    val config: SelfDevConfig?,
    val advanceInterval: Duration,
    val maxActiveRuns: Int,
    /** Present only when [enabled]. */
    val githubAuth: GitHubAuth?,
    /** Present only when [enabled] and the static key is used. The name of the secret env var, passed to the credential binding. */
    val anthropicApiKeyEnvVar: String?,
    /** Present only when [enabled] and Workload Identity Federation is used. */
    val anthropicWif: AnthropicWifSettings?,
    /**
     * Present only when [enabled]. The forge user id that must have opened a merged pull request: the GitHub App bot / PAT owner, or the
     * Forgejo bot user. The field keeps its GitHub-era name so callers do not change.
     */
    val githubBotUserId: Secret?,
    /** Present only when [enabled]. */
    val modelRegistryPath: String?,
    val fx: FxConfig?,
    /**
     * `KIVRA_SELFDEV_PR_REBASE_ENABLED` (issue #276). Off by default. When off, nothing about the pull request branch update runs. Read only
     * when [enabled].
     */
    val prRebaseEnabled: Boolean = false,
    /** `KIVRA_SELFDEV_PR_REBASE_MAX_READS_PER_TICK` (issue #351). Read only when [prRebaseEnabled]. */
    val prRebaseMaxReadsPerTick: Int = PrRebaseSettings.DEFAULT_MAX_READS_PER_TICK,
    /**
     * `KIVRA_SELFDEV_PR_REBASE_UPDATE_MARKER` (ADR 0014 addendum U-11 option A). On by default when [prRebaseEnabled]: a verified re-bind also
     * moves the pull request's `kivra-head-sha:` marker, so the Run stays eligible for the automatic merge. Off: the marker stays, and the
     * Run is refused with HEAD_MISMATCH.
     */
    val prRebaseMarkerUpdateEnabled: Boolean = true,
    /**
     * `KIVRA_SELFDEV_PR_ABANDON_CLOSE_ENABLED` (ADR 0008 追補 2026-11-18). Off by default: a timed-out pull request is left open, as before.
     * Read only when [enabled].
     */
    val prAbandonCloseEnabled: Boolean = false,
    /** `KIVRA_SELFDEV_FORGE`: `github` (default) or `forgejo`. */
    val forge: SelfDevForge = SelfDevForge.GITHUB,
    /** Present only when [enabled] and [forge] is [SelfDevForge.FORGEJO]. */
    val forgejo: ForgejoSettings? = null,
) {
    override fun toString(): String = "SelfDevSettings(enabled=$enabled)"

    companion object {
        const val ENV_ENABLED = "KIVRA_SELFDEV_ENABLED"

        /** Keeps waiting pull requests on top of the base (issue #276). Off by default. */
        const val ENV_PR_REBASE_ENABLED = "KIVRA_SELFDEV_PR_REBASE_ENABLED"

        /** Closes kivra's own pull request when its review times out (ADR 0008 追補 2026-11-18). Off by default. */
        const val ENV_PR_ABANDON_CLOSE_ENABLED = "KIVRA_SELFDEV_PR_ABANDON_CLOSE_ENABLED"

        /** The GitHub read budget of one tick for the pull request branch update (issue #351). Read only when the update is on. */
        const val ENV_PR_REBASE_MAX_READS_PER_TICK = "KIVRA_SELFDEV_PR_REBASE_MAX_READS_PER_TICK"

        /** Moves the `kivra-head-sha:` marker on a re-bind (ADR 0014 addendum U-11 option A). On by default. */
        const val ENV_PR_REBASE_UPDATE_MARKER = "KIVRA_SELFDEV_PR_REBASE_UPDATE_MARKER"
        const val ENV_TARGET_REPO = "KIVRA_SELFDEV_TARGET_REPO"
        const val ENV_BASE_BRANCH = "KIVRA_SELFDEV_BASE_BRANCH"
        const val ENV_GITHUB_TOKEN = "KIVRA_SELFDEV_GITHUB_TOKEN"
        const val ENV_GITHUB_APP_ID = "KIVRA_SELFDEV_GITHUB_APP_ID"
        const val ENV_GITHUB_APP_INSTALLATION_ID = "KIVRA_SELFDEV_GITHUB_APP_INSTALLATION_ID"
        /** A path to the PEM file (preferred, e.g. a mounted Secret), or the PEM text itself. */
        const val ENV_GITHUB_APP_PRIVATE_KEY = "KIVRA_SELFDEV_GITHUB_APP_PRIVATE_KEY"
        const val ENV_ANTHROPIC_API_KEY = "KIVRA_SELFDEV_ANTHROPIC_API_KEY"
        const val ENV_ANTHROPIC_FEDERATION_RULE_ID = "KIVRA_SELFDEV_ANTHROPIC_FEDERATION_RULE_ID"
        const val ENV_ANTHROPIC_ORGANIZATION_ID = "KIVRA_SELFDEV_ANTHROPIC_ORGANIZATION_ID"
        const val ENV_ANTHROPIC_SERVICE_ACCOUNT_ID = "KIVRA_SELFDEV_ANTHROPIC_SERVICE_ACCOUNT_ID"
        const val ENV_ANTHROPIC_IDENTITY_TOKEN_FILE = "KIVRA_SELFDEV_ANTHROPIC_IDENTITY_TOKEN_FILE"
        const val ENV_ANTHROPIC_WORKSPACE_ID = "KIVRA_SELFDEV_ANTHROPIC_WORKSPACE_ID"
        /** The GitHub user id of the pull request author (the App bot, or the PAT owner). A positive integer, required when enabled. */
        const val ENV_GITHUB_APP_BOT_USER_ID = "KIVRA_SELFDEV_GITHUB_APP_BOT_USER_ID"
        /** The forge to write to: `github` (the default) or `forgejo`. */
        const val ENV_FORGE = "KIVRA_SELFDEV_FORGE"

        /** A Forgejo token with write access to the target repository. Required when [ENV_FORGE] is `forgejo`. */
        const val ENV_FORGEJO_TOKEN = "KIVRA_SELFDEV_FORGEJO_TOKEN"

        /** The Forgejo API root. Defaults to `https://git.kigawa.net/api/v1`. */
        const val ENV_FORGEJO_API_BASE = "KIVRA_SELFDEV_FORGEJO_API_BASE"

        /** The Forgejo user id of the bot that opens the pull requests. Falls back to [ENV_GITHUB_APP_BOT_USER_ID]. */
        const val ENV_FORGEJO_BOT_USER_ID = "KIVRA_SELFDEV_FORGEJO_BOT_USER_ID"

        const val DEFAULT_FORGEJO_API_BASE = "https://git.kigawa.net/api/v1"
        const val ENV_MODEL_REGISTRY_PATH = "KIVRA_SELFDEV_MODEL_REGISTRY_PATH"
        const val ENV_CONTEXT_PREFIXES = "KIVRA_SELFDEV_CONTEXT_PREFIXES"
        const val ENV_MAX_CONTEXT_FILE_BYTES = "KIVRA_SELFDEV_MAX_CONTEXT_FILE_BYTES"
        const val ENV_PR_REVIEW_TIMEOUT_DAYS = "KIVRA_SELFDEV_PR_REVIEW_TIMEOUT_DAYS"
        const val ENV_ADVANCE_INTERVAL_SECONDS = "KIVRA_SELFDEV_ADVANCE_INTERVAL_SECONDS"
        const val ENV_MAX_ACTIVE_RUNS = "KIVRA_SELFDEV_MAX_ACTIVE_RUNS"
        /** Automatic CI check of self-development pull requests (issue #XXX). Off by default. */
        const val ENV_AUTO_TEST_ENABLED = "KIVRA_SELFDEV_AUTOTEST_ENABLED"

        /** Comma-separated check run names that must succeed. Read only when [ENV_AUTO_TEST_ENABLED]. */
        const val ENV_AUTO_TEST_REQUIRED_CHECKS = "KIVRA_SELFDEV_AUTOTEST_REQUIRED_CHECKS"
        /** `api` (default) or `cli`. Read only when enabled. See [runtime]. */
        const val ENV_RUNTIME = "KIVRA_SELFDEV_RUNTIME"

        const val DEFAULT_TARGET_REPO = "kigawa-net/kivra"
        const val DEFAULT_BASE_BRANCH = "main"
        const val DEFAULT_CONTEXT_PREFIXES = "README.md,docs/"
        const val DEFAULT_MAX_CONTEXT_FILE_BYTES = 102_400L
        const val DEFAULT_PR_REVIEW_TIMEOUT_DAYS = 7L
        const val DEFAULT_ADVANCE_INTERVAL_SECONDS = 30L
        const val MIN_ADVANCE_INTERVAL_SECONDS = 10L
        const val DEFAULT_MAX_ACTIVE_RUNS = 1

        /** The settings when self-development is off. Reads nothing but [ENV_ENABLED]. */
        fun disabled(): SelfDevSettings = SelfDevSettings(
            enabled = false,
            config = null,
            advanceInterval = Duration.ofSeconds(DEFAULT_ADVANCE_INTERVAL_SECONDS),
            maxActiveRuns = DEFAULT_MAX_ACTIVE_RUNS,
            githubAuth = null,
            anthropicApiKeyEnvVar = null,
            anthropicWif = null,
            githubBotUserId = null,
            modelRegistryPath = null,
            fx = null,
        )

        fun fromEnv(env: Map<String, String>): SelfDevSettings {
            when (val flag = env[ENV_ENABLED]?.trim()) {
                null, "", "true" -> Unit
                "false" -> return disabled()
                else -> throw IllegalStateException("$ENV_ENABLED must be true or false")
            }
            check(env["KIVRA_AUTH_MODE"]?.trim() == "oidc-jwt") {
                "$ENV_ENABLED=true requires KIVRA_AUTH_MODE=oidc-jwt"
            }
            check(env["KIVRA_RUNTIME_ENV"]?.trim() != "development") {
                "$ENV_ENABLED=true is not allowed with KIVRA_RUNTIME_ENV=development"
            }

            val repo = parseRepo(env[ENV_TARGET_REPO]?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_TARGET_REPO)
            val baseBranch = env[ENV_BASE_BRANCH]?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_BASE_BRANCH
            val forge = forge(env)
            val auth = if (forge == SelfDevForge.GITHUB) githubAuth(env) else null
            val wif = anthropicAuth(env)
            val botUserId = botUserId(env, forge)
            val forgejo = if (forge == SelfDevForge.FORGEJO) forgejoSettings(env, botUserId) else null
            val registry = required(env, ENV_MODEL_REGISTRY_PATH)
            val fx = FxConfig.fromEnv(env)
            check(fx.usdJpyRate != null && fx.fxAsOf != null) {
                "$ENV_ENABLED=true requires ${FxConfig.ENV_USD_JPY} and ${FxConfig.ENV_AS_OF}"
            }
            val prefixes = (env[ENV_CONTEXT_PREFIXES]?.takeIf { it.isNotBlank() } ?: DEFAULT_CONTEXT_PREFIXES)
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val contextBytes = number(env, ENV_MAX_CONTEXT_FILE_BYTES, DEFAULT_MAX_CONTEXT_FILE_BYTES)
            val timeoutDays = number(env, ENV_PR_REVIEW_TIMEOUT_DAYS, DEFAULT_PR_REVIEW_TIMEOUT_DAYS)
            val interval = number(env, ENV_ADVANCE_INTERVAL_SECONDS, DEFAULT_ADVANCE_INTERVAL_SECONDS)
            check(interval >= MIN_ADVANCE_INTERVAL_SECONDS) { "$ENV_ADVANCE_INTERVAL_SECONDS must be at least $MIN_ADVANCE_INTERVAL_SECONDS" }
            val maxActive = number(env, ENV_MAX_ACTIVE_RUNS, DEFAULT_MAX_ACTIVE_RUNS.toLong())
            check(maxActive >= 1) { "$ENV_MAX_ACTIVE_RUNS must be at least 1" }

            val autoTestEnabled = env[ENV_AUTO_TEST_ENABLED]?.trim() == "true"
            val autoTestRequiredChecks = if (autoTestEnabled) {
                val raw = env[ENV_AUTO_TEST_REQUIRED_CHECKS]?.takeIf { it.isNotBlank() }
                if (raw != null) {
                    raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                } else {
                    setOf("test", "build")
                }
            } else {
                emptySet()
            }

            val config = SelfDevConfig(
                enabled = true,
                runtime = runtime(env),
                repo = repo,
                baseBranch = baseBranch,
                prReviewTimeout = Duration.ofDays(timeoutDays),
                contextPathPrefixes = prefixes,
                maxContextFileBytes = contextBytes,
                autoTestEnabled = autoTestEnabled,
                autoTestRequiredChecks = autoTestRequiredChecks,
            )
            val prRebase = prRebaseEnabled(env)
            return SelfDevSettings(
                enabled = true,
                config = config,
                advanceInterval = Duration.ofSeconds(interval),
                maxActiveRuns = maxActive.toInt(),
                githubAuth = auth,
                anthropicApiKeyEnvVar = if (wif == null) ENV_ANTHROPIC_API_KEY else null,
                anthropicWif = wif,
                githubBotUserId = Secret(botUserId),
                modelRegistryPath = registry,
                fx = fx,
                prRebaseEnabled = prRebase,
                prRebaseMaxReadsPerTick = if (prRebase) prRebaseMaxReadsPerTick(env) else PrRebaseSettings.DEFAULT_MAX_READS_PER_TICK,
                prRebaseMarkerUpdateEnabled = prRebase && prRebaseMarkerUpdateEnabled(env),
                prAbandonCloseEnabled = prAbandonCloseEnabled(env),
                forge = forge,
                forgejo = forgejo,
            )
        }

        /** `KIVRA_SELFDEV_FORGE`: `github` (the default, kept for compatibility) or `forgejo`. The message names the variable. */
        private fun forge(env: Map<String, String>): SelfDevForge =
            when (val raw = env[ENV_FORGE]?.trim()?.takeIf { it.isNotEmpty() } ?: "github") {
                "github" -> SelfDevForge.GITHUB
                "forgejo" -> SelfDevForge.FORGEJO
                else -> throw IllegalStateException("$ENV_FORGE must be github or forgejo")
            }

        /** The Forgejo token and API base. The failure messages name the variables, never the values. */
        private fun forgejoSettings(env: Map<String, String>, botUserId: String): ForgejoSettings {
            val token = required(env, ENV_FORGEJO_TOKEN)
            val apiBase = env[ENV_FORGEJO_API_BASE]?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_FORGEJO_API_BASE
            val uri = try {
                java.net.URI(apiBase)
            } catch (_: Exception) {
                throw IllegalStateException("$ENV_FORGEJO_API_BASE is not a valid URL")
            }
            check(
                uri.scheme.equals("https", ignoreCase = true) && uri.host != null &&
                    uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null,
            ) { "$ENV_FORGEJO_API_BASE must be an HTTPS URL without credentials, query or fragment" }
            return ForgejoSettings(Secret(token), apiBase, Secret(botUserId))
        }

        /** The message names the variable, never the value. */
        private fun prAbandonCloseEnabled(env: Map<String, String>): Boolean =
            when (env[ENV_PR_ABANDON_CLOSE_ENABLED]?.trim()) {
                null, "", "false" -> false
                "true" -> true
                else -> throw IllegalStateException("$ENV_PR_ABANDON_CLOSE_ENABLED must be true or false")
            }

        private fun prRebaseEnabled(env: Map<String, String>): Boolean =
            when (env[ENV_PR_REBASE_ENABLED]?.trim()) {
                null, "", "false" -> false
                "true" -> true
                else -> throw IllegalStateException("$ENV_PR_REBASE_ENABLED must be true or false")
            }

        private fun prRebaseMarkerUpdateEnabled(env: Map<String, String>): Boolean =
            when (env[ENV_PR_REBASE_UPDATE_MARKER]?.trim()) {
                null, "", "true" -> true
                "false" -> false
                else -> throw IllegalStateException("$ENV_PR_REBASE_UPDATE_MARKER must be true or false")
            }

        /** The per-tick read budget of the pull request branch update. The message names the variable, never the value. */
        private fun prRebaseMaxReadsPerTick(env: Map<String, String>): Int {
            val raw = number(env, ENV_PR_REBASE_MAX_READS_PER_TICK, PrRebaseSettings.DEFAULT_MAX_READS_PER_TICK.toLong())
            check(raw >= PrRebaseSettings.MIN_MAX_READS_PER_TICK) {
                "$ENV_PR_REBASE_MAX_READS_PER_TICK must be at least ${PrRebaseSettings.MIN_MAX_READS_PER_TICK}"
            }
            check(raw <= PrRebaseSettings.MAX_MAX_READS_PER_TICK) {
                "$ENV_PR_REBASE_MAX_READS_PER_TICK must be at most ${PrRebaseSettings.MAX_MAX_READS_PER_TICK}"
            }
            return raw.toInt()
        }

        /**
         * `KIVRA_SELFDEV_RUNTIME`: `api` (the default, the single model call) or `cli` (the local coding agent, ADR 0010).
         * `cli` is allowed only when the agent API is switched on (`KIVRA_AGENT_API_ENABLED=true`): the coding attempts are claimed through
         * that API, so without it a `cli` deployment would queue attempts that nothing ever claims. Any other `cli` start is refused, with a
         * message that names the variable and not its value. The agent API itself is validated by [AgentApiSettings].
         */
        private fun runtime(env: Map<String, String>): SelfDevRuntime =
            when (val raw = env[ENV_RUNTIME]?.trim()?.takeIf { it.isNotEmpty() } ?: "api") {
                "api" -> SelfDevRuntime.API
                "cli" -> {
                    check(env[AgentApiSettings.ENV_ENABLED]?.trim() == "true") {
                        "$ENV_RUNTIME=cli requires ${AgentApiSettings.ENV_ENABLED}=true (ADR 0010). Use api, or enable the agent API."
                    }
                    SelfDevRuntime.CLI
                }
                else -> throw IllegalStateException("$ENV_RUNTIME must be api or cli")
            }

        private fun githubAuth(env: Map<String, String>): GitHubAuth {
            val pat = env[ENV_GITHUB_TOKEN]?.trim()?.takeIf { it.isNotEmpty() }
            val appVars = listOf(ENV_GITHUB_APP_ID, ENV_GITHUB_APP_INSTALLATION_ID, ENV_GITHUB_APP_PRIVATE_KEY)
            val appSet = appVars.any { env[it]?.trim()?.isNotEmpty() == true }
            check(!(pat != null && appSet)) {
                "$ENV_GITHUB_TOKEN and ${appVars.joinToString(", ")} are mutually exclusive: configure one GitHub authentication method"
            }
            if (pat != null) return GitHubAuth.Pat(Secret(pat))
            check(appSet) {
                "$ENV_ENABLED=true requires either $ENV_GITHUB_TOKEN or all of ${appVars.joinToString(", ")}"
            }
            val appId = required(env, ENV_GITHUB_APP_ID)
            check(appId.all { it in '0'..'9' }) { "$ENV_GITHUB_APP_ID must be a positive integer" }
            val installationId = required(env, ENV_GITHUB_APP_INSTALLATION_ID).toLongOrNull()?.takeIf { it > 0 }
                ?: throw IllegalStateException("$ENV_GITHUB_APP_INSTALLATION_ID must be a positive integer")
            val pem = readPrivateKey(required(env, ENV_GITHUB_APP_PRIVATE_KEY))
            try {
                RsaJwtSigner(pem)
            } catch (_: IllegalArgumentException) {
                throw IllegalStateException("$ENV_GITHUB_APP_PRIVATE_KEY is not a usable RSA private key")
            }
            return GitHubAuth.App(appId, installationId, Secret(pem))
        }

        /**
         * The PR author id. Validated as a positive decimal integer; the message names the variable, never the value. In Forgejo mode
         * `KIVRA_SELFDEV_FORGEJO_BOT_USER_ID` is preferred, with the GitHub-era variable as the shared fallback.
         */
        private fun botUserId(env: Map<String, String>, forge: SelfDevForge): String {
            val name = if (forge == SelfDevForge.FORGEJO) ENV_FORGEJO_BOT_USER_ID else ENV_GITHUB_APP_BOT_USER_ID
            val raw = env[name]?.trim()?.takeIf { it.isNotEmpty() }
                ?: env[ENV_GITHUB_APP_BOT_USER_ID]?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw IllegalStateException("$name is required when $ENV_ENABLED=true")
            check(raw.all { it in '0'..'9' } && (raw.toLongOrNull() ?: 0L) > 0) {
                "$name must be a positive integer"
            }
            return raw
        }

        private val UUID_PATTERN = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

        /**
         * Returns the Workload Identity Federation settings, or null when the static key is used. Exactly one method must be
         * configured. Failure messages name variables only, never values.
         */
        private fun anthropicAuth(env: Map<String, String>): AnthropicWifSettings? {
            val key = env[ENV_ANTHROPIC_API_KEY]?.trim()?.takeIf { it.isNotEmpty() }
            val wifVars = listOf(
                ENV_ANTHROPIC_FEDERATION_RULE_ID, ENV_ANTHROPIC_ORGANIZATION_ID, ENV_ANTHROPIC_SERVICE_ACCOUNT_ID,
                ENV_ANTHROPIC_IDENTITY_TOKEN_FILE, ENV_ANTHROPIC_WORKSPACE_ID,
            )
            val wifSet = wifVars.any { env[it]?.trim()?.isNotEmpty() == true }
            check(!(key != null && wifSet)) {
                "$ENV_ANTHROPIC_API_KEY and ${wifVars.joinToString(", ")} are mutually exclusive: configure one Anthropic authentication method"
            }
            if (key != null) return null
            check(wifSet) {
                "$ENV_ENABLED=true requires either $ENV_ANTHROPIC_API_KEY or all of ${wifVars.take(4).joinToString(", ")}"
            }
            val ruleId = required(env, ENV_ANTHROPIC_FEDERATION_RULE_ID)
            check(ruleId.startsWith("fdrl_")) { "$ENV_ANTHROPIC_FEDERATION_RULE_ID must be a federation rule id (fdrl_...)" }
            val orgId = required(env, ENV_ANTHROPIC_ORGANIZATION_ID)
            check(UUID_PATTERN.matches(orgId)) { "$ENV_ANTHROPIC_ORGANIZATION_ID must be a UUID" }
            val serviceAccountId = required(env, ENV_ANTHROPIC_SERVICE_ACCOUNT_ID)
            check(serviceAccountId.startsWith("svac_")) { "$ENV_ANTHROPIC_SERVICE_ACCOUNT_ID must be a service account id (svac_...)" }
            val identityFile = required(env, ENV_ANTHROPIC_IDENTITY_TOKEN_FILE)
            val workspaceId = env[ENV_ANTHROPIC_WORKSPACE_ID]?.trim()?.takeIf { it.isNotEmpty() }
            check(workspaceId == null || workspaceId.startsWith("wrkspc_")) { "$ENV_ANTHROPIC_WORKSPACE_ID must be a workspace id (wrkspc_...)" }
            return AnthropicWifSettings(
                federationRuleId = Secret(ruleId),
                organizationId = Secret(orgId),
                serviceAccountId = Secret(serviceAccountId),
                workspaceId = workspaceId?.let { Secret(it) },
                identityTokenFile = Secret(identityFile),
            )
        }

        /** A value that names an existing file is read as the file; anything else is taken as the PEM text. Failures never echo it. */
        private fun readPrivateKey(value: String): String {
            val file = File(value)
            if (!file.isFile) return value.replace("\\n", "\n")
            return try {
                file.readText(Charsets.UTF_8)
            } catch (_: Exception) {
                throw IllegalStateException("$ENV_GITHUB_APP_PRIVATE_KEY could not be read")
            }
        }

        private fun required(env: Map<String, String>, name: String): String =
            env[name]?.trim()?.takeIf { it.isNotEmpty() } ?: throw IllegalStateException("$name is required when $ENV_ENABLED=true")

        private fun number(env: Map<String, String>, name: String, default: Long): Long {
            val raw = env[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return default
            return raw.toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalStateException("$name must be a positive integer")
        }

        private fun parseRepo(raw: String): RepoRef {
            val parts = raw.split("/")
            check(parts.size == 2) { "$ENV_TARGET_REPO must be owner/repo" }
            return try {
                RepoRef(parts[0], parts[1])
            } catch (_: IllegalArgumentException) {
                throw IllegalStateException("$ENV_TARGET_REPO is not a valid repository name")
            }
        }
    }
}
