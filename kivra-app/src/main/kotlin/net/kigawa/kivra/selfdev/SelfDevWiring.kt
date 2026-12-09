package net.kigawa.kivra.selfdev

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.time.Clock
import java.time.Duration
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.db.AuditRepository
import net.kigawa.kivra.db.DevelopmentRunRepository
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.SelfDevAutopilotControlRepository
import net.kigawa.kivra.db.SelfDevOperatorRepository
import net.kigawa.kivra.db.SqlLeaseStore
import net.kigawa.kivra.db.WorkerRepository
import net.kigawa.kivra.developer.DeveloperConfig
import net.kigawa.kivra.developer.LlmDeveloper
import net.kigawa.kivra.github.ForgejoAdapter
import net.kigawa.kivra.github.GitHubAdapterConfig
import net.kigawa.kivra.github.GitHubIssueReader
import net.kigawa.kivra.github.GitHubPort
import net.kigawa.kivra.github.GitHubPrMergeAuthority
import net.kigawa.kivra.github.GitHubAppTokenMinter
import net.kigawa.kivra.github.HttpGitHubAdapter
import net.kigawa.kivra.github.InstallationTokenProvider
import net.kigawa.kivra.github.PrBranchPort
import net.kigawa.kivra.github.PrClosePort
import net.kigawa.kivra.github.RsaJwtSigner
import net.kigawa.kivra.github.StaticTokenProvider
import net.kigawa.kivra.github.githubHttpClient
import net.kigawa.kivra.github.map
import net.kigawa.kivra.modelgateway.AnthropicAuth
import net.kigawa.kivra.modelgateway.AnthropicProvider
import net.kigawa.kivra.modelgateway.AnthropicWifAuth
import net.kigawa.kivra.modelgateway.AnthropicWifConfig
import net.kigawa.kivra.modelgateway.BoundCredentialSource
import net.kigawa.kivra.modelgateway.BudgetPort
import net.kigawa.kivra.modelgateway.Capability
import net.kigawa.kivra.modelgateway.CredentialBinding
import net.kigawa.kivra.modelgateway.DataClass
import net.kigawa.kivra.modelgateway.DifficultyRouter
import net.kigawa.kivra.modelgateway.DifficultyRoutingSettings
import net.kigawa.kivra.modelgateway.Lifecycle
import net.kigawa.kivra.modelgateway.ModelGateway
import net.kigawa.kivra.modelgateway.ModelRegistry
import net.kigawa.kivra.modelgateway.RegistryLoader
import net.kigawa.kivra.modelgateway.StaticKeyAuth
import net.kigawa.kivra.modelgateway.Requirements
import net.kigawa.kivra.routes.SelfDevRouteDeps
import net.kigawa.kivra.selfdev.automerge.AutoMergeActiveSettings
import net.kigawa.kivra.selfdev.automerge.AutoMergeActiveWatch
import net.kigawa.kivra.selfdev.automerge.AutoMergeShadowWatch
import net.kigawa.kivra.selfdev.automerge.DbAutoMergeActiveStore
import net.kigawa.kivra.selfdev.automerge.GitHubAutoMergeActivePort
import net.kigawa.kivra.selfdev.automerge.buildAutoMergeActiveWatch
import net.kigawa.kivra.selfdev.postmerge.DbPostMergeHalt
import net.kigawa.kivra.selfdev.postmerge.DbPostMergeWatchStore
import net.kigawa.kivra.selfdev.postmerge.GitHubPostMergeChecks
import net.kigawa.kivra.selfdev.postmerge.PostMergeWatch
import net.kigawa.kivra.selfdev.automerge.DbAutoMergeShadowStore
import net.kigawa.kivra.selfdev.automerge.GitHubAutoMergeShadowPort
import net.kigawa.kivra.selfdev.automerge.buildAutoMergeShadowWatch
import net.kigawa.kivra.selfdev.incident.DbIncidentSource
import net.kigawa.kivra.selfdev.incident.DbIncidentStore
import net.kigawa.kivra.selfdev.incident.IncidentIssueSettings
import net.kigawa.kivra.selfdev.incident.IncidentIssueWatch
import net.kigawa.kivra.selfdev.autofix.DbIncidentFixStore
import net.kigawa.kivra.selfdev.autofix.DbIncidentRunOrigin
import net.kigawa.kivra.selfdev.autofix.IncidentFixSettings
import net.kigawa.kivra.selfdev.autofix.IncidentFixWatch
import net.kigawa.kivra.selfdev.autofix.OperatorIncidentTasks
import net.kigawa.kivra.selfdev.review.DbPrReviewStore
import net.kigawa.kivra.selfdev.review.PrReviewSettings
import net.kigawa.kivra.selfdev.review.PrReviewWatch
import net.kigawa.kivra.selfdev.memory.SelfDevMemoryRecorder
import net.kigawa.kivra.selfdev.memory.SuppressShadow
import net.kigawa.kivra.llm.GatewayFactory
import org.jetbrains.exposed.sql.Database

/** The self-development components built by [buildSelfDev]. Built only when [SelfDevSettings.enabled] is true. */
internal class SelfDevParts(
    val worker: SelfDevWorker,
    val routes: SelfDevRouteDeps,
    /** The autopilot Planner's loop. Non-null only when [AutopilotSettings.enabled] (ADR 0011). */
    val planWorker: PlannerWorker? = null,
    /** The shadow judgement of the automatic merge (ADR 0014 S1). Non-null only with the autopilot and its shadow switch on. */
    val autoMergeShadow: AutoMergeShadowWatch? = null,
    /** The automatic merge (ADR 0014 active). Non-null only when KIVRA_SELFDEV_AUTOMERGE_ACTIVE_ENABLED is true. */
    val autoMergeActive: AutoMergeActiveWatch? = null,
    /** The post-merge watch of main (ADR 0014 section 4). Non-null only with the automatic merge. */
    val postMergeWatch: PostMergeWatch? = null,
    /** The AI review of self-development pull requests (comment only). Non-null only when KIVRA_SELFDEV_PR_REVIEW_ENABLED is true. */
    val prReview: PrReviewWatch? = null,
    /** The incident issue detector (issue #225). Non-null only when KIVRA_SELFDEV_AUTO_ISSUE_ENABLED is true. */
    val incidentIssue: IncidentIssueWatch? = null,
    /** The incident fix (issue #226): one autopilot task per opened incident. Non-null only when KIVRA_SELFDEV_AUTO_FIX_ENABLED is true. */
    val incidentFix: IncidentFixWatch? = null,
    /** The Anthropic HTTP client and credential the developer uses. Reused by the LLM stop judgement (ADR 0021 L4); nothing else reads it. */
    val anthropic: AnthropicHandle? = null,
    /** The DeveloperPort instance for code auto-fix worker (C4). */
    val developer: net.kigawa.kivra.developer.DeveloperPort? = null,
    /** The model gateway the developer and the planner share. The project chat's AI reply uses it too (its own request policy). */
    val gateway: ModelGateway? = null,
    /** The difficulty router of the project chat's reply (ADR 0023 追補). Null when there is no model gateway. */
    val chatRouter: DifficultyRouter? = null,
    /** The project chat AI's repository reads (ADR 0023 追補 7): the same GitHub reader and context rules as the developer's. */
    val chatRepo: net.kigawa.kivra.chat.ChatRepoSource? = null,
)

/** The Anthropic client and its credential (Workload Identity Federation, or the bound static key), shared by the callers of the model. */
internal class AnthropicHandle(val http: HttpClient, val auth: AnthropicAuth) {
    override fun toString(): String = "AnthropicHandle(***)"
}

/** The principal the developer's model calls are made under. Not a user identity. */
internal const val SELF_DEV_PRINCIPAL = "selfdev-runner"
private val logger = org.slf4j.LoggerFactory.getLogger("net.kigawa.kivra.selfdev.SelfDevWiring")

/** A non-reversible fingerprint for diagnostics: the first 12 hex chars of SHA-256. Never the token itself. */
private fun tokenFingerprint(token: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }.take(12)
private const val PROVIDER_ID = "anthropic"
private const val ANTHROPIC_HOST = "api.anthropic.com"
private const val ANTHROPIC_CREDENTIAL_REF = "ANTHROPIC_API_KEY"
/** The registry adapter name of an on-premises OpenAI-compatible provider (vLLM / Ollama / llama.cpp). */
private const val DEVELOPER_MAX_OUTPUT_TOKENS = 8_000

/**
 * Builds the self-development components (ADR 0008 part 7). Called only when [settings] is enabled: it is the only place that creates
 * the GitHub and model clients and that reads the secrets. [env] is the same environment map the settings were read from.
 *
 * It also installs the production merge Authority ([GitHubPrMergeAuthority], expecting the configured bot user id as the PR author)
 * into [prMergeAuthority]. This happens before the caller starts the worker, so no merged run is advanced without it.
 *
 * [coding] is the change-set source of the CLI runtime (ADR 0010). It is required when the runtime is `cli` (the runner refuses it otherwise)
 * and unused for `api`. The caller builds it from the agent API's coding service.
 *
 * The developer's data class is INTERNAL: repository content goes to the model, so the provider must have a CONFIRMED data-handling
 * status in the registry before the feature is enabled (see docs/provider-compatibility-matrix.md).
 */
internal fun buildSelfDev(
    settings: SelfDevSettings,
    env: Map<String, String>,
    database: Database,
    runs: DevelopmentRunRepository,
    budget: BudgetPort,
    tenantId: String,
    identity: TaskApiIdentity,
    prMergeAuthority: DeferredPrMergeAuthority,
    coding: CodingPatchSource? = null,
    autopilot: AutopilotSettings = AutopilotSettings.disabled(),
    /** The shadow record of the self-development memory (ADR 0016 P1). Used by the Planner only. */
    memory: SelfDevMemoryRecorder = SelfDevMemoryRecorder.OFF,
    /** The suppression shadow (ADR 0016 P3). Used by the Planner only. */
    suppress: SuppressShadow = SuppressShadow.OFF,
    /** The orders' settings. The Planner reads the child depth and the cycle cap from it (ADR 0015 addendum 2026-11-22). */
    orderSettings: OrderSettings = OrderSettings.disabled(),
    /** The rate in force, swapped by the automatic refresher. Null keeps the env value only (the previous behaviour). */
    fxRates: net.kigawa.kivra.modelgateway.FxRates? = null,
): SelfDevParts {
    val config = checkNotNull(settings.config) { "self-development settings are not enabled" }
    val fx = checkNotNull(settings.fx) { "fx settings are missing" }
    val botUserId = checkNotNull(settings.githubBotUserId) { "self-development bot user id is missing" }

    // The forge is selected once: GitHub (kept for compatibility) or Forgejo (the canonical forge). Every component below uses the same
    // adapter, viewed through the port it needs, so reads and writes cannot diverge between two clients.
    val githubConfig: GitHubAdapterConfig
    val github: GitHubPort
    val prBranch: PrBranchPort
    val prClose: PrClosePort
    val issueReader: GitHubIssueReader
    when (settings.forge) {
        SelfDevForge.GITHUB -> {
            val auth = checkNotNull(settings.githubAuth) { "self-development GitHub authentication is missing" }
            githubConfig = GitHubAdapterConfig(requestTimeoutMillis = githubRequestTimeoutMillis(env))
            val client = githubHttpClient(CIO.create(), githubConfig)
            // The adapter asks for a token on every request; a GitHub App token is cached and refreshed inside the provider.
            val tokens = when (auth) {
                is GitHubAuth.Pat -> StaticTokenProvider(auth.token.reveal())
                is GitHubAuth.App -> InstallationTokenProvider(
                    appId = auth.appId,
                    installationId = auth.installationId,
                    signer = RsaJwtSigner(auth.privateKeyPem.reveal()),
                    minter = GitHubAppTokenMinter(client, githubConfig.apiBase),
                )
            }
            val adapter = HttpGitHubAdapter(client, tokens, githubConfig)
            github = adapter
            prBranch = adapter
            prClose = adapter
            issueReader = adapter
        }
        SelfDevForge.FORGEJO -> {
            val forgejo = checkNotNull(settings.forgejo) { "self-development Forgejo settings are missing" }
            val host = java.net.URI(forgejo.apiBase).host.lowercase()
            githubConfig = GitHubAdapterConfig(
                apiBase = forgejo.apiBase,
                trustedApiHosts = setOf(host),
                requestTimeoutMillis = githubRequestTimeoutMillis(env),
            )
            val client = githubHttpClient(CIO.create(), githubConfig)
            val adapter = ForgejoAdapter(client, StaticTokenProvider(forgejo.token.reveal()), githubConfig)
            github = adapter
            prBranch = adapter
            prClose = adapter
            issueReader = adapter
        }
    }
    logger.info(
        "selfdev forge selected: forge={} apiBase={} botUserId={} tokenFp={}",
        settings.forge,
        githubConfig.apiBase,
        botUserId.reveal(),
        when (settings.forge) {
            SelfDevForge.GITHUB -> "n/a"
            SelfDevForge.FORGEJO -> tokenFingerprint(checkNotNull(settings.forgejo).token.reveal())
        },
    )
    prMergeAuthority.install(GitHubPrMergeAuthority(github, botUserId.reveal().toLong(), behindBy = github::getBehindBy))
    val reader = GitHubRepoReader(github)

    val registry: ModelRegistry = loadRegistry(checkNotNull(settings.modelRegistryPath))
    val anthropicClient = HttpClient(CIO) { AnthropicProvider.installDefaults(this) }
    // Workload Identity Federation when configured; otherwise the static key, released only to the bound host.
    val anthropicAuth: AnthropicAuth = settings.anthropicWif?.let { wif ->
        AnthropicWifAuth(
            anthropicClient,
            AnthropicWifConfig(
                federationRuleId = wif.federationRuleId.reveal(),
                organizationId = wif.organizationId.reveal(),
                serviceAccountId = wif.serviceAccountId.reveal(),
                workspaceId = wif.workspaceId?.reveal(),
                identityTokenFile = File(wif.identityTokenFile.reveal()).toPath(),
            ),
        )
    } ?: StaticKeyAuth(
        BoundCredentialSource(
            listOf(CredentialBinding(PROVIDER_ID, ANTHROPIC_HOST, ANTHROPIC_CREDENTIAL_REF, checkNotNull(settings.anthropicApiKeyEnvVar))),
            env,
        ),
    )
    val localProviders = registry.providers.values.filter { it.adapter == "openai" }
    val gateway = GatewayFactory.create(
        registry = registry,
        anthropicClient = anthropicClient,
        anthropicAuth = anthropicAuth,
        budget = budget,
        database = database,
        fx = fx,
        env = env,
        fxRates = fxRates,
    )
    // The self-development calls' difficulty routing (ADR 0023 追補 2). Off with KIVRA_MODEL_ROUTING_SELFDEV_ENABLED=false; with no
    // on-premises provider in the registry, every call stays as before.
    val selfDevRouter = DifficultyRouter(
        gateway, registry, localProviders.firstOrNull()?.id, PROVIDER_ID, DifficultyRoutingSettings.fromEnv(env).selfDevEnabled,
    )
    val developer = LlmDeveloper(
        gateway,
        DeveloperConfig(
            principal = SELF_DEV_PRINCIPAL,
            dataClass = DataClass.INTERNAL,
            budgetScopes = listOf(tenantId),
            requirements = Requirements(
                requiredCapabilities = setOf(Capability.TEXT, Capability.STRUCTURED_OUTPUT_NATIVE),
                allowedProviders = setOf(PROVIDER_ID),
            ),
            maxOutputTokens = DEVELOPER_MAX_OUTPUT_TOKENS,
        ),
        router = selfDevRouter,
    )
    // Off unless KIVRA_SELFDEV_PR_REBASE_ENABLED=true (issue #276). When off, the runner gets no rebaser and makes no extra call.
    val prRebaser = if (settings.prRebaseEnabled) {
        PrBranchRebaser(
            repo = config.repo,
            baseBranch = config.baseBranch,
            botUserId = botUserId.reveal().toLong(),
            port = prBranch,
            github = github,
            runs = DbDevelopmentRunStore(runs),
            settings = PrRebaseSettings(maxReadsPerTick = settings.prRebaseMaxReadsPerTick),
            markers = if (settings.prRebaseMarkerUpdateEnabled) prClose else null,
        )
    } else {
        null
    }
    // Off unless KIVRA_SELFDEV_PR_ABANDON_CLOSE_ENABLED=true (ADR 0008 追補 2026-11-18). When off, a timed-out pull request is left open.
    val abandonCloser = if (settings.prAbandonCloseEnabled) {
        PrAbandonCloser(
            repo = config.repo,
            botUserId = botUserId.reveal().toLong(),
            github = github,
            closer = prClose,
            runs = DbDevelopmentRunStore(runs),
        )
    } else {
        null
    }
    // Issue #226: the incident fix. Off unless its switch is exactly true. It needs the autopilot, which plans and dispatches the task it submits;
    // off, the runner gets no origin, so a Run is never marked as a fix.
    val fixSettings = IncidentFixSettings.fromEnv(env)
    if (fixSettings.enabled) {
        check(autopilot.enabled) { "${IncidentFixSettings.ENV_ENABLED}=true requires ${AutopilotSettings.ENV_ENABLED}=true" }
    }
    val incidentOrigin = if (fixSettings.enabled) DbIncidentRunOrigin(database) else null
    val runner = SelfDevRunner(
        config = config,
        runs = DbDevelopmentRunStore(runs),
        leases = SqlLeaseStore(database, workers = WorkerRepository(database)),
        developer = developer,
        github = github,
        repoReader = reader,
        taskTexts = DbTaskTextSource,
        coding = coding,
        references = TaskReferenceResolvers(listOf(GitHubIssueResolver(issueReader, config.repo))),
        // The approval setting picks the path scope of the re-check (stage 2 or stage 3). Without the autopilot, no task is auto-approved.
        autoScope = PlanTaskAutoScopeGuard(
            SelfDevOperatorRepository(database),
            autopilot.config?.approval ?: AutopilotApproval.REQUIRED,
        ),
        prRebaser = prRebaser,
        incidentOrigin = incidentOrigin,
        abandonCloser = abandonCloser,
    )
    val worker = SelfDevWorker(
        activeRunIds = { runs.activeSelfDevRunIds() },
        advance = { runId -> runner.advance(runId) },
        interval = settings.advanceInterval,
        beginTick = { prRebaser?.beginTick() },
    )
    // Built only when the autopilot is enabled. Nothing about planning exists otherwise (ADR 0011, PR B).
    val planWorker: PlannerWorker? = autopilot.config?.takeIf { autopilot.enabled }?.let { autopilotConfig ->
        // The Planner's file list reads the same GitHub adapter, on the configured base branch (Issue #293). The list is off when its switch
        // is off. The file sizes for the target-path pre-check (ADR 0011 section 3) come from the same reader and are always read.
        val repoTree = PlannerRepoFiles(github, config.repo, config.baseBranch)
        val repoFiles = if (autopilotConfig.plannerRepoTree) repoTree else null
        buildPlanWorker(
            autopilotConfig, registry, gateway, SelfDevOperatorRepository(database), tenantId, repoFiles, repoTree, memory, suppress, selfDevRouter,
            orderSettings,
        )
    }
    // ADR 0014 S1: the shadow judgement. Built only with the autopilot and its shadow switch on; it reads GitHub and writes the audit only.
    val autoMergeShadow: AutoMergeShadowWatch? = buildAutoMergeShadowWatch(
        autopilot = autopilot,
        store = DbAutoMergeShadowStore(
            database, runs, SelfDevOperatorRepository(database), SelfDevAutopilotControlRepository(database), AuditRepository(),
        ),
        port = GitHubAutoMergeShadowPort(github, prBranch),
        repo = config.repo,
        baseBranch = config.baseBranch,
        botAuthorId = botUserId.reveal().toLong(),
    )
    // ADR 0008 addendum: the AI review of the bot's pull requests, a comment only. Off unless its switch is exactly true: the settings read
    // no other variable then, and nothing is built. The result is recorded; it is not an input of the automatic merge (ADR 0014).
    val prReviewSettings = PrReviewSettings.fromEnv(env)
    val prReview: PrReviewWatch? = if (prReviewSettings.enabled) {
        PrReviewWatch(
            settings = prReviewSettings,
            store = DbPrReviewStore(database, runs, SelfDevOperatorRepository(database), AuditRepository()),
            github = github,
            gateway = gateway,
            repo = config.repo,
            botUserId = botUserId.reveal().toLong(),
            budgetScopes = listOf(tenantId),
            router = selfDevRouter,
        )
    } else {
        null
    }
    // ADR 0014 active: the automatic merge. Off unless KIVRA_SELFDEV_AUTOMERGE_ACTIVE_ENABLED is exactly true, and read only then. It needs the
    // shadow judgement (built above only with the autopilot and its shadow switch) and the PR AI review; any other combination fails at startup.
    val autoMergeActiveSettings = AutoMergeActiveSettings.fromEnv(
        env,
        shadowOn = autoMergeShadow != null,
        reviewOn = prReviewSettings.enabled,
    )
    // ADR 0014 section 4: after an automatic merge, main is watched until its CI settles. A red main pauses the automatic
    // merge AND the intake, and only a person resumes it. Built (and read from the environment) only with the automatic merge.
    val postMergeWatch: PostMergeWatch? = if (autoMergeActiveSettings.enabled) {
        val control = SelfDevAutopilotControlRepository(database)
        PostMergeWatch(
            store = DbPostMergeWatchStore(database),
            checks = GitHubPostMergeChecks(github),
            halt = DbPostMergeHalt(database, control, AuditRepository()),
            // The window is read only with the automatic merge on; the default is the 60 minutes of ADR 0014.
            window = net.kigawa.kivra.selfdev.postmerge.PostMergeWatchSettings.fromEnv(env).window,
        )
    } else {
        null
    }
    val autoMergeActive: AutoMergeActiveWatch? = buildAutoMergeActiveWatch(
        active = autoMergeActiveSettings,
        autopilot = autopilot,
        shadowStore = DbAutoMergeShadowStore(
            database, runs, SelfDevOperatorRepository(database), SelfDevAutopilotControlRepository(database), AuditRepository(),
        ),
        activeStore = DbAutoMergeActiveStore(database, SelfDevAutopilotControlRepository(database), AuditRepository()),
        port = GitHubAutoMergeShadowPort(github, prBranch),
        merge = GitHubAutoMergeActivePort(prBranch),
        repo = config.repo,
        baseBranch = config.baseBranch,
        botAuthorId = botUserId.reveal().toLong(),
        postMerge = postMergeWatch,
    )
    // Issue #225: the incident issue of a self-development failure. Off unless its switch is exactly true; it reads the Runs and the
    // breaker and creates at most one issue per cause and window. It never starts a Run and never changes a Run.
    val incidentSettings = IncidentIssueSettings.fromEnv(env)
    val incidentIssue: IncidentIssueWatch? = if (incidentSettings.enabled) {
        IncidentIssueWatch(
            settings = incidentSettings,
            store = DbIncidentStore(database),
            source = DbIncidentSource(
                database,
                SelfDevAutopilotControlRepository(database),
                // The same settings the start-up warning reads. Null when USD is not configured, then age never fires.
                net.kigawa.kivra.fx.fxSettingsForWarning(env),
                // Follow the automatic refresher: after a successful fetch the env's expired as-of is no longer the one in force.
                fxProvider = { fxRates?.current() ?: net.kigawa.kivra.fx.fxSettingsForWarning(env) },
            ),
            github = github,
            repo = config.repo,
        )
    } else {
        null
    }
    val incidentFix: IncidentFixWatch? = if (fixSettings.enabled) {
        IncidentFixWatch(
            settings = fixSettings,
            store = DbIncidentFixStore(database),
            tasks = OperatorIncidentTasks(SelfDevOperatorRepository(database), "${config.repo.owner}/${config.repo.repo}"),
        )
    } else {
        null
    }
    return SelfDevParts(
        chatRepo = net.kigawa.kivra.chat.ChatRepoSource(
            reader = reader,
            branchHead = { repo, branch -> github.getBranch(repo, branch).map { it?.headSha } },
            defaultRepo = config.repo,
            baseBranch = config.baseBranch,
            // The chat's own readable paths, so widening them does not change what the Developer is shown (KIVRA_SELFDEV_CONTEXT_PREFIXES).
            prefixes = chatRepoPrefixes(env) ?: config.contextPathPrefixes,
            maxFileBytes = config.maxContextFileBytes,
        ),
        chatRouter = gateway.let { DifficultyRouter(it, registry, localProviders.firstOrNull()?.id, PROVIDER_ID, DifficultyRoutingSettings.fromEnv(env).chatEnabled) },
        worker = worker,
        routes = SelfDevRouteDeps(runs, identity, config.repo, settings.maxActiveRuns, github, ProjectRepository(database, Clock.systemUTC())),
        planWorker = planWorker,
        autoMergeShadow = autoMergeShadow,
        autoMergeActive = autoMergeActive,
        prReview = prReview,
        incidentIssue = incidentIssue,
        incidentFix = incidentFix,
        anthropic = AnthropicHandle(anthropicClient, anthropicAuth),
        developer = developer,
        gateway = gateway,
    )
}

/**
 * The Planner, pinned to [PLANNER_MODEL_ID]. Startup fails when that model is not in the registry or not active, so the feature never runs
 * on an unlisted model. The budget is the tenant's (the same scope as the developer). The worker starts only if the caller starts it.
 */
private fun buildPlanWorker(
    config: AutopilotConfig,
    registry: ModelRegistry,
    gateway: ModelGateway,
    operations: SelfDevOperatorRepository,
    tenantId: String,
    repoFiles: PlannerRepoFiles?,
    repoSizes: PlannerRepoFiles,
    memory: SelfDevMemoryRecorder,
    suppress: SuppressShadow,
    router: DifficultyRouter?,
    orderSettings: OrderSettings,
): PlannerWorker {
    check(registry.models.any { it.id == PLANNER_MODEL_ID && it.lifecycle == Lifecycle.ACTIVE }) {
        "the autopilot planner model is not an active model in the registry"
    }
    val planner = AutopilotPlanner(
        operations = operations,
        gateway = gateway,
        config = PlannerConfig(
            budgetScopes = listOf(tenantId),
            autopilot = config,
            childOrderMaxDepth = orderSettings.maxDepth,
            childOrderMaxCyclesCap = orderSettings.maxCyclesCap,
        ),
        repoFiles = repoFiles,
        repoSizes = repoSizes,
        memory = memory,
        suppress = suppress,
        router = router,
    )
    return PlannerWorker(operations, planner, Duration.ofSeconds(config.planIntervalSeconds))
}

/** Loads the model registry. The failure message carries no path and no file content. */
private fun loadRegistry(path: String): ModelRegistry = try {
    RegistryLoader.fromYaml(File(path).readText(Charsets.UTF_8))
} catch (_: Exception) {
    throw IllegalStateException("${SelfDevSettings.ENV_MODEL_REGISTRY_PATH} could not be loaded")
}

/** `KIVRA_CHAT_REPO_PREFIXES`: the paths the project chat may read (comma separated; a trailing `/` is a directory). Null when unset or blank. */
internal const val ENV_CHAT_REPO_PREFIXES = "KIVRA_CHAT_REPO_PREFIXES"

internal fun chatRepoPrefixes(env: Map<String, String>): List<String>? =
    env[ENV_CHAT_REPO_PREFIXES]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }

/**
 * `KIVRA_GITHUB_REQUEST_TIMEOUT_MILLIS`: the total timeout of one GitHub API request. Unset or blank keeps [DEFAULT_GITHUB_REQUEST_TIMEOUT_MILLIS].
 *
 * Why this exists: a squash merge is a slow write (the merge itself, then the branch update). On a loaded Forgejo it took 46 seconds and
 * answered 200 OK, while the default 30s timeout had already given up: the caller saw `Unknown`, treated the merge as having an unknown
 * outcome and halted the automatic merge, even though the pull request was merged. The timeout must cover the slowest legitimate write.
 * A value that is not a positive integer is a startup failure, naming the variable only (fail-closed, like the other settings).
 */
internal const val ENV_GITHUB_REQUEST_TIMEOUT_MILLIS = "KIVRA_GITHUB_REQUEST_TIMEOUT_MILLIS"

/** The default of [ENV_GITHUB_REQUEST_TIMEOUT_MILLIS]. */
internal const val DEFAULT_GITHUB_REQUEST_TIMEOUT_MILLIS = 30_000L

internal fun githubRequestTimeoutMillis(env: Map<String, String>): Long {
    val raw = env[ENV_GITHUB_REQUEST_TIMEOUT_MILLIS]?.trim()
    if (raw.isNullOrEmpty()) return DEFAULT_GITHUB_REQUEST_TIMEOUT_MILLIS
    val parsed = raw.toLongOrNull()
    if (parsed == null || parsed <= 0) {
        throw IllegalStateException("$ENV_GITHUB_REQUEST_TIMEOUT_MILLIS must be a positive number of milliseconds")
    }
    return parsed
}
