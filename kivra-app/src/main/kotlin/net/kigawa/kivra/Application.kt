package net.kigawa.kivra

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.sse.SSE
import io.ktor.server.routing.routing
import net.kigawa.kivra.auth.AgentApiSettings
import net.kigawa.kivra.auth.AgentIdentity
import net.kigawa.kivra.auth.PermissionMode
import net.kigawa.kivra.auth.RefreshingJwkProvider
import net.kigawa.kivra.auth.RequiredRole
import net.kigawa.kivra.auth.resolveOperatorVerifier
import net.kigawa.kivra.auth.resolveTaskApiIdentity
import net.kigawa.kivra.coding.CodingReconcileWorker
import net.kigawa.kivra.coding.CodingRuntimeService
import net.kigawa.kivra.coding.buildCodingCostLedger
import net.kigawa.kivra.coding.CodingTaskSource
import net.kigawa.kivra.coding.DbCodingRunPort
import net.kigawa.kivra.db.AssigneeStoreLookup
import net.kigawa.kivra.db.ProjectMemberRepository
import net.kigawa.kivra.db.ProjectMemberStore
import net.kigawa.kivra.db.TaskRequestRepository
import net.kigawa.kivra.db.CodingAttemptRepository
import net.kigawa.kivra.db.CodingMonitorEventRepository
import net.kigawa.kivra.db.DbCodingResultStore
import net.kigawa.kivra.db.ProjectBackfillRepository
import net.kigawa.kivra.db.ProjectDrainRepository
import net.kigawa.kivra.db.SqlLeaseStore
import net.kigawa.kivra.memory.ScopeRef
import net.kigawa.kivra.config.BudgetConfig
import net.kigawa.kivra.config.FushaTaskConfigLoader
import net.kigawa.kivra.config.AdmissionPolicyConfigLoader
import net.kigawa.kivra.config.KivraConfig
import net.kigawa.kivra.config.TaskPollerConfigLoader
import net.kigawa.kivra.db.DbBudgetStore
import net.kigawa.kivra.db.AuditRepository
import net.kigawa.kivra.db.DevelopmentRunRepository
import net.kigawa.kivra.db.SelfDevAssigneeRepository
import net.kigawa.kivra.db.SelfDevAssigneeTokenRepository
import net.kigawa.kivra.db.SelfDevAutopilotControlRepository
import net.kigawa.kivra.db.SelfDevMemoryRepository
import net.kigawa.kivra.db.SelfDevOperatorRepository
import net.kigawa.kivra.db.NoPrMergeAuthority
import net.kigawa.kivra.db.OutboxRepository
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.connectDatabase
import net.kigawa.kivra.db.createDataSource
import net.kigawa.kivra.db.migrateDatabase
import net.kigawa.kivra.fx.FxExpiryWatcher
import net.kigawa.kivra.fx.fxSettingsForWarning
import net.kigawa.kivra.observability.MetricsRegistry
import net.kigawa.kivra.orchestrator.KillSwitch
import net.kigawa.kivra.orchestrator.OrchestratorMetrics
import net.kigawa.kivra.routes.AgentApiDeps
import net.kigawa.kivra.routes.configureAgentApiRoutes
import net.kigawa.kivra.routes.configureRunExecutionRoutes
import net.kigawa.kivra.routes.runExecutionDeps
import net.kigawa.kivra.routes.configureBudgetAdminRoutes
import net.kigawa.kivra.routes.configureDevPreviewRoutes
import net.kigawa.kivra.routes.configureDevTaskSubmitRoutes
import net.kigawa.kivra.routes.ReadinessChecker
import net.kigawa.kivra.routes.configureHealthRoutes
import net.kigawa.kivra.routes.configureReadyRoutes
import net.kigawa.kivra.routes.isDevPreviewEnabled
import net.kigawa.kivra.routes.configureKillSwitchRoutes
import net.kigawa.kivra.routes.configureObservabilityRoutes
import net.kigawa.kivra.routes.configureTaskApiRoutes
import net.kigawa.kivra.routes.configureTaskRequestRoutes
import net.kigawa.kivra.routes.configureHierarchyBudgetRoutes
import net.kigawa.kivra.routes.configureHierarchyCommsRoutes
import net.kigawa.kivra.routes.configureHierarchyRoutes
import net.kigawa.kivra.routes.configureHierarchyEventRoutes
import net.kigawa.kivra.routes.configureHierarchyRunRoutes
import net.kigawa.kivra.routes.configurePlanRoutes
import net.kigawa.kivra.routes.OperationContextService
import net.kigawa.kivra.routes.configureOperationContextRoutes
import net.kigawa.kivra.routes.OperationAuditPlugin
import net.kigawa.kivra.db.DbUserActivityMemberStore
import net.kigawa.kivra.db.DbOperationModeGrantStore
import net.kigawa.kivra.db.DbOperationAuditStore
import net.kigawa.kivra.routes.configureOperationApiRoutes
import net.kigawa.kivra.routes.readOnlyOperationJournal
import net.kigawa.kivra.routes.configureLandingRoutes
import net.kigawa.kivra.routes.configureUiRoutes
import net.kigawa.kivra.routes.configureProjectRoutes
import net.kigawa.kivra.routes.configureClaudeAccountRoutes
import net.kigawa.kivra.routes.configureRunViewRoutes
import net.kigawa.kivra.routes.configureScheduleCallbackRoutes
import net.kigawa.kivra.routes.PermissionGuard
import net.kigawa.kivra.routes.SelfDevAutopilotRouteDeps
import net.kigawa.kivra.routes.configureSelfDevAutopilotRoutes
import net.kigawa.kivra.routes.configureSelfDevAdminRoutes
import net.kigawa.kivra.routes.SelfDevMemoryRouteDeps
import net.kigawa.kivra.routes.configureSelfDevMemoryRoutes
import net.kigawa.kivra.routes.SelfDevAssigneeRouteDeps
import net.kigawa.kivra.routes.configureSelfDevAssigneeRoutes
import net.kigawa.kivra.routes.requiredAgentRole
import net.kigawa.kivra.routes.configureSelfDevRoutes
import net.kigawa.kivra.routes.configureOidcSessionRoutes
import net.kigawa.kivra.selfdev.AutopilotDispatcher
import net.kigawa.kivra.selfdev.RolesSettings
import net.kigawa.kivra.selfdev.bootstrapRolesIfEnabled
import net.kigawa.kivra.selfdev.AutopilotSettings
import net.kigawa.kivra.selfdev.CodingAttemptPatchSource
import net.kigawa.kivra.selfdev.DeferredPrMergeAuthority
import net.kigawa.kivra.selfdev.SelfDevSettings
import net.kigawa.kivra.selfdev.aiPrincipalFromEnv
import net.kigawa.kivra.selfdev.rootApproverFromEnv
import net.kigawa.kivra.selfdev.autopilotBudgetAllows
import net.kigawa.kivra.selfdev.buildSelfDev
import net.kigawa.kivra.selfdev.memory.SelfDevMemoryRecorder
import net.kigawa.kivra.selfdev.memory.SelfDevMemoryRetentionWorker
import net.kigawa.kivra.selfdev.memory.SelfDevMemorySettings
import net.kigawa.kivra.selfdev.memory.SuppressShadow
import net.kigawa.kivra.selfdev.memory.SuppressShadowSettings
import net.kigawa.kivra.mcp.McpSettings
// McpGoalDeps and McpGoalSubmitDeps removed in V40
import net.kigawa.kivra.mcp.McpHierarchyDeps
import net.kigawa.kivra.mcp.McpPlanDeps
import net.kigawa.kivra.mcp.McpTokenAuth
import net.kigawa.kivra.mcp.buildMcpRouteDeps
import net.kigawa.kivra.mcp.registerMcpRoutes
import net.kigawa.kivra.auth.OidcSessionSettings
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.withSessionCookie
import net.kigawa.kivra.db.DbSessionStore
import net.kigawa.kivra.db.LeaderLeaseRepository
import net.kigawa.kivra.fusha.FushaTaskAdapter
import net.kigawa.kivra.fusha.StaticTokenProvider
import net.kigawa.kivra.fusha.outbox.FushaTaskOutboxPublisher
import net.kigawa.kivra.agent.AgentProfile
import net.kigawa.kivra.db.DbRunAdmission
import net.kigawa.kivra.fusha.poller.TaskPoller
import net.kigawa.kivra.orchestrator.Orchestrator
import net.kigawa.kivra.orchestrator.OrchestratorSettings
import net.kigawa.kivra.orchestrator.ReaperScheduleTrigger
import net.kigawa.kivra.orchestrator.SchedulerSettings
import net.kigawa.kivra.planner.PlannerPipeline
import net.kigawa.kivra.planner.PlannerPipelineConfig
import net.kigawa.kivra.recl.ReclContextSearch
import net.kigawa.kivra.recl.ReclSummaryWriter
import net.kigawa.kivra.reaper.Reaper
import net.kigawa.kivra.scheduler.AiSchedulerAdapter
import net.kigawa.kivra.scheduler.AiSchedulerConfig
import net.kigawa.kivra.scheduler.InMemoryTriggerDedupStore
import net.kigawa.kivra.scheduler.JobNaming
import net.kigawa.kivra.scheduler.ScheduleClient
import net.kigawa.kivra.scheduler.ScheduleTriggerHandler
import net.kigawa.kivra.scheduler.ScheduleTriggerKind
import net.kigawa.kivra.scheduler.aiSchedulerHttpClient
import org.slf4j.LoggerFactory

/** The Working Memory key of the rendered memory block that a run hands to its agent (design #6 section 5.3). */
private const val MEMORY_CONTEXT_KEY = "context"

fun Application.module() = appModule(System.getenv())

private val logger = LoggerFactory.getLogger("net.kigawa.kivra.Application")

/** [env] is injected for tests. The auth mode is resolved before any database work, so a bad setting fails the startup. */
internal fun Application.appModule(env: Map<String, String>) {
    val claudeAccounts = net.kigawa.kivra.config.ClaudeAccountSettings.fromEnv(env)
    val devPreviewEnabled = isDevPreviewEnabled(env)
    val taskApiIdentity = resolveTaskApiIdentity(env)
    // Fail-closed: when the agent API is off, no agent variable beyond the switch is read (PR 4a).
    val agentApiSettings = AgentApiSettings.fromEnv(env)
    // Fail-closed: when self-development is off, no self-development variable beyond the switch is read (ADR 0008 part 7).
    val selfDevSettings = SelfDevSettings.fromEnv(env)
    // Fail-closed: when the autopilot is off, nothing beyond its switch is read and nothing is wired (ADR 0011).
    val autopilotSettings = AutopilotSettings.fromEnv(env, selfDevSettings)
    // Fail-closed: the self-development memory's switch is read only while the autopilot is on (ADR 0016 P1). A bad value fails the startup.
    val memorySettings = SelfDevMemorySettings.fromStartupEnv(env, autopilotSettings)
    // The suppression shadow (ADR 0016 P3) is read only while the memory is on. It counts and never acts.
    val suppressShadowSettings = SuppressShadowSettings.fromStartupEnv(env, memorySettings)
    // The AI principal (ADR 0015 section 4.6) is read on its own, so the Goal refusals hold (#311).
    // It is read only while the autopilot is on.
    val aiPrincipal = aiPrincipalFromEnv(env, autopilotSettings)
    // The root approver feeds role seeding and the AI-principal separation check. Optional now that the orders are gone.
    val rootApprover = rootApproverFromEnv(env, autopilotSettings)
    // Fail-closed: when the MCP endpoint is off (the default), nothing beyond its switch is read and no /mcp route is registered (ADR 0013).
    val mcpSettings = McpSettings.fromEnv(env)
    val reclSettings = ReclSettings.fromEnv(env)
    val orchestratorSettings = OrchestratorSettings.fromEnv(env)
    val schedulerSettings = SchedulerSettings.fromEnv(env)
    val config = KivraConfig.from(environment.config)
    val dataSource = createDataSource(config.database)
    migrateDatabase(config.database, dataSource)
    val database = connectDatabase(dataSource)
    // The memory repository and its recorder exist only when the memory switch is on. Otherwise nothing is written, read or started.
    val memoryRepo = if (memorySettings.enabled) SelfDevMemoryRepository(database, enabled = true) else null
    val memory = memoryRepo?.let { SelfDevMemoryRecorder.of(it) } ?: SelfDevMemoryRecorder.OFF
    // The suppression shadow exists only with the memory and its own switch on. It writes the counts of what would be refused, nothing else.
    val suppressShadow = memoryRepo?.takeIf { suppressShadowSettings.enabled }?.let { SuppressShadow.of(it) } ?: SuppressShadow.OFF
    // Self-development installs the GitHub merge Authority later (in buildSelfDev, before the worker starts). Without it, nothing is verified.
    val deferredPrMerge = DeferredPrMergeAuthority()
    val audit = AuditRepository()
    val runs = DevelopmentRunRepository(
        database,
        OutboxRepository(database),
        audit,
        if (selfDevSettings.enabled) deferredPrMerge else NoPrMergeAuthority,
    )
    // The AI review rows (V45) for the Run detail view (read only; the writer lives in buildSelfDev when the review is enabled).
    val prReviewStore = net.kigawa.kivra.selfdev.review.DbPrReviewStore(database, runs, SelfDevOperatorRepository(database), audit)
    // Working Memory (V64, design #6 section 5.5): durable per-execution scratch space. It is a rebuildable working
    // area, never a source of truth, and never goes to recl.
    val workingMemory = net.kigawa.kivra.db.DbWorkingMemoryStore(database)
    val projectRepo = ProjectRepository(database, java.time.Clock.systemUTC())
    // The named Claude accounts an operator registers from the settings screen (V68, ADR 0010 追補 9). The proxy fetches them
    // through the agent API; the environment seed (KIVRA_CLAUDE_ACCOUNTS) stays a read-only choice.
    val claudeAccountRepo = net.kigawa.kivra.db.ClaudeAccountRepository(database, java.time.Clock.systemUTC())
    val claudeAccountCatalog = net.kigawa.kivra.db.ClaudeAccountCatalog(claudeAccountRepo, claudeAccounts.available)
    val budgetConfig = BudgetConfig.from(environment.config)
    val budgetStore = DbBudgetStore(database, budgetConfig.tenantId, budgetConfig.tenantLimit(), dailyLimit = budgetConfig.dailyLimit())
    // The automatic release of unpriced reservations (ADR 0003 追補 2026-11-15). Off unless KIVRA_BUDGET_UNPRICED_AUTO_RELEASE_ENABLED=true;
    // an invalid setting fails the startup here.
    val unpricedAutoRelease = net.kigawa.kivra.config.UnpricedAutoReleaseSettings.fromEnv(env)
    // The automatic release of orphaned UNKNOWN self-development runs (ADR 0009 追補 2026-11-16). Off unless
    // KIVRA_SELFDEV_ORPHAN_AUTO_RELEASE_ENABLED=true; an invalid setting fails the startup here. Read only with self-development on: while it
    // is off, no KIVRA_SELFDEV_ variable beyond its switch is read (SelfDevAppWiringTest), and the operator's release stays available.
    val orphanAutoRelease = if (selfDevSettings.enabled) net.kigawa.kivra.config.SelfDevOrphanAutoReleaseSettings.fromEnv(env) else null
    // Built only when the agent API is enabled. Nothing about the coding runtime is created otherwise. It is shared by the agent API
    // routes and, with KIVRA_SELFDEV_RUNTIME=cli, by the self-development runner (ADR 0010).
    // The FX rate in force (design 13 B2). The automatic refresher (KIVRA_FX_REFRESH_ENABLED) swaps it once a day; until then
    // the env value is used, and an env change still wins while it is the newer one. Read only when a USD path is on.
    val fxRates = if (agentApiSettings.auth != null || selfDevSettings.enabled) {
        fxSettingsForWarning(env)?.let { net.kigawa.kivra.modelgateway.FxRates(it) }
    } else {
        null
    }
    val codingResults = DbCodingResultStore(database)
    val codingService = agentApiSettings.auth?.let {
        CodingRuntimeService(
            attempts = CodingAttemptRepository(database, audit = audit, workers = net.kigawa.kivra.db.WorkerRepository(database)),
            runs = DbCodingRunPort(runs, SqlLeaseStore(database, workers = net.kigawa.kivra.db.WorkerRepository(database))),
            results = codingResults,
            tasks = CodingTaskSource { run -> run.taskTitle },
            cost = buildCodingCostLedger(
                env, agentApiSettings.attemptReserveUsd, budgetStore, budgetConfig.tenantId, database, fxRates,
            ),
            projectClaudeAccount = projectRepo::claudeAccount,
            // The reference-data block of the run (design #6 section 5.3), kept by the Orchestrator at admission. It is DATA: the
            // agent is told to treat it as reference, never as instructions, and it grants nothing.
            memoryOf = { runId -> workingMemory.getNow(runId, MEMORY_CONTEXT_KEY) },
            // The citation tags of an accepted summary are counted against the block the run was served (design #6 section 5.3).
            citations = net.kigawa.kivra.db.AuditCitationSink(database, audit),
        )
    }
    // The run-execution monitor's event log (ADR 0012). Built only with the agent API, like the coding runtime.
    val codingMonitor = codingService?.let { CodingMonitorEventRepository(database) }
    // Built only when self-development is enabled: this is where the GitHub and model clients and their secrets come into play.
    val selfDevParts = if (selfDevSettings.enabled) {
        buildSelfDev(
            selfDevSettings, env, database, runs, budgetStore, budgetConfig.tenantId,
            requireNotNull(taskApiIdentity) { "self-development requires KIVRA_AUTH_MODE=oidc-jwt" },
            deferredPrMerge,
            coding = codingService?.let { CodingAttemptPatchSource(it) },
            autopilot = autopilotSettings,
            memory = memory,
            suppress = suppressShadow,
        )
    } else {
        null
    }
    // The project chat's AI reply (streamed). It uses the self-development model gateway, so it exists only when self-development is enabled.
    // Without it the chat routes only store the messages, as before.
    val projectChatRepo = net.kigawa.kivra.db.ProjectChatRepository(database)
    // The chat summary of the older history (ADR 0023 追補 8). Off unless KIVRA_CHAT_SUMMARY_ENABLED=true; an invalid setting fails the startup here.
    val chatSummary = net.kigawa.kivra.chat.ChatSummarySettings.fromEnv(env)
    // Routing: the difficulty router (ADR 0023 追補) decides EASY (on-premises first, hosted fallback) or HARD (hosted only) per reply.
    val projectChatReply = selfDevParts?.let { parts ->
        parts.gateway?.let { gw ->
            net.kigawa.kivra.chat.ProjectChatReplier(
                gw, projectChatRepo, listOf(budgetConfig.tenantId), router = parts.chatRouter,
                summarizer = if (chatSummary.enabled) {
                    net.kigawa.kivra.chat.GatewayChatSummarizer(gw, listOf(budgetConfig.tenantId), chatSummary.limits)
                } else {
                    null
                },
                summaryLimits = chatSummary.limits,
            )
        }
    }
    // The roles (ADR 0020, PR 3a/3b/3c): off by default, and then the assignee store is not created or read. The goal and memory routes (3b) and the REST routes of PR 3c (Task API, selfdev, budget and run admin, run views, execution) use the guard.
    val rolesSettings = RolesSettings.fromEnv(env, autopilotSettings, rootApprover, aiPrincipal)
    val assigneeRepo = if (rolesSettings.mode == PermissionMode.OFF) null else SelfDevAssigneeRepository(database)
    // Seeding runs before the permission service is built. A failure fails the startup: with the roles on, an unseeded store can make an approval unapprovable.
    bootstrapRolesIfEnabled(rolesSettings, rootApprover, aiPrincipal) { assigneeRepo!! }
    val permissionGuard = PermissionGuard(
        // The project membership (ADR 0022 PR-D) is read only while the roles and the project mode are on; with the roles off there is no store.
        rolesSettings.service(
            rootApprover,
            aiPrincipal,
            assigneeRepo?.let { AssigneeStoreLookup(it) },
            projects = if (rolesSettings.projectMode == PermissionMode.OFF) null else ProjectMemberStore(database),
        ),
        // The worker kind shadows the AI decision (ADR 0033 stage 2): mismatches are logged, the roles still decide.
        // With the roles off the guard reads nothing.
        workerKindOf = if (rolesSettings.mode == PermissionMode.OFF) null else net.kigawa.kivra.db.WorkerRepository(database)::findKindByOwnerKey,
    )
    // The autopilot's operator API (ADR 0011 section 1). Registered with the Task API identity, so the OIDC operator role is required. Its
    // agent-role setting is read only while the autopilot is enabled.
    val operatorVerifier = if (taskApiIdentity != null) {
        resolveOperatorVerifier(env, if (autopilotSettings.enabled) requiredAgentRole(env) else null)
    } else {
        null
    }
    // The assignee admin API and /me (ADR 0020 addendum, PR T3). With the roles off the repositories are null: the admin routes answer 503 and read nothing.
    val assigneeRoutes = operatorVerifier?.let { verifier ->
        SelfDevAssigneeRouteDeps(
            operators = verifier,
            guard = permissionGuard,
            assignees = assigneeRepo,
            tokens = assigneeRepo?.let { SelfDevAssigneeTokenRepository(database) },
            oidcIssuer = env["KIVRA_OIDC_ISSUER"]?.trim()?.takeIf { it.isNotEmpty() },
            projects = projectRepo,
            workers = assigneeRepo?.let { net.kigawa.kivra.db.WorkerRepository(database) },
        )
    }
    // The autopilot's operator API (ADR 0011) on the Task model (V40), registered with the operator check like the memory and order routes.
    // While the autopilot is disabled, every endpoint answers 503 AUTOPILOT_DISABLED.
    // The autopilot dispatcher is built below (it needs the orders); the status route reads it through this holder.
    val autopilotDispatcherHolder = arrayOfNulls<AutopilotDispatcher>(1)
    val autopilotRoutes = operatorVerifier?.let { verifier ->
        SelfDevAutopilotRouteDeps(
            operators = verifier,
            autopilot = autopilotSettings,
            targetRepo = selfDevSettings.config?.repo?.let { "${it.owner}/${it.repo}" },
            operations = SelfDevOperatorRepository(database),
            projects = projectRepo,
            control = SelfDevAutopilotControlRepository(database),
            memory = memory,
            aiPrincipal = aiPrincipal,
            guard = permissionGuard,
            // ADR 0030: the post-merge watch readout for the dashboard. Read only when the automatic merge is on.
            waitingSummary = { autopilotDispatcherHolder[0]?.waiting },
            waitingAt = { autopilotDispatcherHolder[0]?.waitingAt },
            waitingTasks = { autopilotDispatcherHolder[0]?.waitingTasks.orEmpty() },
            // The memory adoption of the last 7 days (design #6 section 8.1). Read only when the memory is on.
            citations = if (memorySettings.enabled) {
                val stats = net.kigawa.kivra.db.DbMemoryCitationStats(database)
                ({ stats.totals(java.time.Instant.now().minus(java.time.Duration.ofDays(7))) })
            } else {
                null
            },
            postMergeSummary = if (selfDevSettings.enabled) {
                val store = net.kigawa.kivra.selfdev.postmerge.DbPostMergeWatchStore(database)
                ({ store.summary(java.time.Instant.now()) })
            } else {
                null
            },
        )
    }
    // The memory's operator routes (ADR 0016 P2). Registered with the operator check; the repository is null while the memory switch is off,
    // and then every endpoint answers 503.
    val memoryRoutes = operatorVerifier?.let { verifier ->
        SelfDevMemoryRouteDeps(operators = verifier, memory = memoryRepo, aiPrincipal = aiPrincipal, projects = projectRepo, guard = permissionGuard)
    }
    // The project chat's action proposals (ADR 0023): shared by the chat read (the proposer) and the chat routes (confirm and dismiss).
    val projectChatActions = net.kigawa.kivra.db.ProjectChatActionRepository(database)
    val projectMembers = ProjectMemberRepository(database, java.time.Clock.systemUTC())
    // The tools of the chat's AI (ADR 0023 追補 5): run as the operator who sent the message. Memory tools only while the memory is on.
    val projectChatTools = projectChatReply?.let {
        net.kigawa.kivra.chat.ChatToolDeps(
            projects = projectRepo,
            runs = runs,
            members = projectMembers,
            guard = permissionGuard,
            operations = SelfDevOperatorRepository(database),
            chatActions = projectChatActions,
            memory = memoryRepo,
            // The repository reads (ADR 0023 追補 7): only while self-development is on (its GitHub reader and context rules).
            repo = selfDevParts?.chatRepo,
            // The request tools of ADR 0025 exist while the Task API answers (the same condition as the REST request routes).
            requests = taskApiIdentity?.let { TaskRequestRepository(database) },
        )
    }
    // Goal tools over MCP temporarily removed pending Task model migration (V40)
    // The hierarchy tools (Activity / Order / Task reads and creations) serve only while the hierarchy switch is on.
    val hierarchyActivities = net.kigawa.kivra.db.DbActivityStore(database, java.time.Clock.systemUTC())
    val hierarchyOrders = net.kigawa.kivra.db.DbOrderStore(database, java.time.Clock.systemUTC())
    val hierarchyTasks = net.kigawa.kivra.db.DbTaskStore(database, java.time.Clock.systemUTC())
    val hierarchyMessages = net.kigawa.kivra.core.hierarchy.MessageService(
        net.kigawa.kivra.db.DbMessageStore(database, java.time.Clock.systemUTC()),
        net.kigawa.kivra.db.DbMessageDeliveryStore(database, java.time.Clock.systemUTC()),
    )
    val hierarchyModifications = net.kigawa.kivra.core.hierarchy.ModificationManager(
        net.kigawa.kivra.db.DbModificationStore(database, java.time.Clock.systemUTC()),
        net.kigawa.kivra.db.DbModificationRevisionStore(database, java.time.Clock.systemUTC()),
    )
    // §7.6 割り当て元の記録: 作成成功時に割り当てを残す (検証は従来通り、記録のみ追加)。
    val hierarchyBindings = net.kigawa.kivra.db.DbBindingStore(database, java.time.Clock.systemUTC())
    val hierarchyPermissions = net.kigawa.kivra.core.hierarchy.PermissionManager(hierarchyBindings)
    // Standalone 付与 (§7.3 の割り当て表に従い、対象の権限集合へ書き戻す。暫定運用則は GrantService を見る)。
    val hierarchyGrants = net.kigawa.kivra.core.hierarchy.GrantService(
        hierarchyActivities, hierarchyOrders, hierarchyTasks, hierarchyBindings,
    )
    val hierarchyActivityManager = net.kigawa.kivra.core.hierarchy.ActivityManager(hierarchyActivities, hierarchyBindings)
    val hierarchyOrderManager = net.kigawa.kivra.core.hierarchy.OrderManager(hierarchyActivities, hierarchyOrders, hierarchyBindings)
    val hierarchyTaskManager = net.kigawa.kivra.core.hierarchy.TaskManager(hierarchyOrders, hierarchyTasks, hierarchyBindings)
    val hierarchyRunManager = net.kigawa.kivra.core.hierarchy.TaskRunManager(
        hierarchyTasks,
        net.kigawa.kivra.db.DbTaskRunStore(database, java.time.Clock.systemUTC()),
        net.kigawa.kivra.db.DbArtifactStore(database),
    )
    // exkes 停止連携の呼び出し側 (仕様判断 #6)。KIVRA_EXKES_BASE_URL があるときは実アダプタで
    // 実行者へ停止要求・停止確認を行う。未設定は RunStopPort.None (未連携): 状態遷移 (CANCELLING) のみ。
    val hierarchyExkesUrl = env["KIVRA_EXKES_BASE_URL"]?.trim()?.takeIf { it.isNotEmpty() }
    val hierarchyRunStopPort: net.kigawa.kivra.core.hierarchy.RunStopPort = if (hierarchyExkesUrl != null) {
        net.kigawa.kivra.hierarchy.ExkesRunStopPort(
            net.kigawa.kivra.exkes.ExkesAdapter(
                client = io.ktor.client.HttpClient(),
                config = net.kigawa.kivra.exkes.ExkesConfig(baseUrl = hierarchyExkesUrl),
            ),
        )
    } else {
        net.kigawa.kivra.core.hierarchy.RunStopPort.None
    }
    // 停止失敗は warn ログに加えて hierarchy Message (Task から親 Task / 所属 Order へ NOTIFY) で通知する。
    val hierarchyRunStops = net.kigawa.kivra.hierarchy.HierarchyRunStopService(
        hierarchyRunManager,
        port = hierarchyRunStopPort,
        notifier = net.kigawa.kivra.hierarchy.HierarchyMessageStopNotifier(
            hierarchyMessages, hierarchyActivities, hierarchyOrders, hierarchyTasks,
        ),
    )
    // 失効で権限を失った Task の実行中 Run は停止要求で CANCELLED にせず CANCELLING にする (§19 権限失効の実行中 Run への反映)。
    val hierarchyRevocations = net.kigawa.kivra.core.hierarchy.RevocationService(
        hierarchyPermissions, hierarchyActivities, hierarchyOrders, hierarchyTasks, hierarchyRunManager,
    )
    val hierarchyDependencies = net.kigawa.kivra.core.hierarchy.DependencyService(
        hierarchyOrders,
        hierarchyTasks,
        net.kigawa.kivra.db.DbOrderDependencyStore(database, java.time.Clock.systemUTC()),
        net.kigawa.kivra.db.DbTaskDependencyStore(database, java.time.Clock.systemUTC()),
    )
    val hierarchyModificationApplier = net.kigawa.kivra.core.hierarchy.ModificationApplier(
        hierarchyActivities, hierarchyOrders, hierarchyModifications, hierarchyTasks,
        bindings = hierarchyBindings,
        runManager = hierarchyRunManager,
        dependencies = hierarchyDependencies,
    )
    // P3 S3: Activity 予算の強制。予約・確定・精算と割当・申請を Control Plane 側で行う。
    val hierarchyBudgets = net.kigawa.kivra.core.hierarchy.BudgetManager(
        hierarchyActivities,
        net.kigawa.kivra.db.DbHierarchyBudgetStore(database, java.time.Clock.systemUTC()),
        net.kigawa.kivra.db.DbHierarchyBudgetAllocationStore(database, java.time.Clock.systemUTC()),
        net.kigawa.kivra.db.DbHierarchyBudgetReservationStore(database, java.time.Clock.systemUTC()),
        net.kigawa.kivra.db.DbHierarchyCostEntryStore(database, java.time.Clock.systemUTC()),
        net.kigawa.kivra.db.DbHierarchyBudgetRequestStore(database, java.time.Clock.systemUTC()),
        net.kigawa.kivra.db.DbHierarchyBudgetRevisionStore(database, java.time.Clock.systemUTC()),
    )
    // Plan / Planner / Project (docs/design/20-plan-project.md, V84)。
    // Plan は独立した計画空間であり、Project は確定した Plan からだけ作られる。
    val planProjects = net.kigawa.kivra.db.DbProjectStore(database)
    val planManager = net.kigawa.kivra.core.plan.PlanManager(
        plans = net.kigawa.kivra.db.DbPlanStore(database),
        planners = net.kigawa.kivra.db.DbPlannerStore(database),
        invitations = net.kigawa.kivra.db.DbPlanInvitationStore(database),
        revisions = net.kigawa.kivra.db.DbPlanRevisionStore(database),
        projects = planProjects,
        newProjectId = { net.kigawa.kivra.db.Ulid.generate(java.time.Clock.systemUTC()) },
        messages = net.kigawa.kivra.db.DbPlanMessageStore(database),
        activities = hierarchyActivities,
        audit = net.kigawa.kivra.db.DbPlanAuditStore(database),
        costs = net.kigawa.kivra.db.DbPlanCostStore(database),
        budgets = hierarchyBudgets,
        memories = net.kigawa.kivra.db.DbPlannerMemoryStore(database),
        judgements = net.kigawa.kivra.db.DbPlanJudgementStore(database),
    )
    // Activity 駆動の共有ハンドラ表 (実行方式の確定 2026-12-11、§19 の一部):
    // poller・reactive push・手動実行口・MCP が同じ解決を使う。
    // reactive の標準配線 (2027-01-02 確定): 到着 Message を受領記録する (ReactiveAcknowledgeOperation)。
    // manual は passive のまま (人間の駆動、実行口は駆動の成否のみ返す)。polling 等は未配線として fail-closed で拒否する。
    val hierarchyOperationController = net.kigawa.kivra.core.hierarchy.OperationController(
        mapOf(
            net.kigawa.kivra.core.hierarchy.OperationKind.Reactive.name to
                net.kigawa.kivra.core.hierarchy.ReactiveAcknowledgeOperation(hierarchyMessages),
        ),
    )
    // V87: 操作コンテキスト (通常は User Activity として、特権は短期付与で) と監査記録。
    val operationContextService = net.kigawa.kivra.routes.OperationContextService(
        hierarchyActivities,
        hierarchyOrders,
        hierarchyTasks,
        DbUserActivityMemberStore(database),
        DbOperationModeGrantStore(database),
        DbOperationAuditStore(database),
        planProjects = planProjects,
    )

    val mcpDeps = buildMcpRouteDeps(
        mcpSettings, env, runs, selfDevSettings.config?.repo, guard = permissionGuard,
        // The assignee token entrance exists only while the roles are on (ADR 0020 addendum, T2); off creates and reads nothing.
        tokenAuth = if (rolesSettings.mode == PermissionMode.OFF) null else McpTokenAuth.forDatabase(database, rolesSettings.mode),
        selfDevEnabled = selfDevSettings.enabled, maxActiveSelfDev = selfDevSettings.maxActiveRuns, projects = projectRepo,
        aiPrincipal = aiPrincipal,
        // The request tools of ADR 0025 exist while the Task API answers (the same condition as the REST request routes).
        requests = taskApiIdentity?.let { TaskRequestRepository(database) },
        hierarchy = if (mcpSettings.hierarchyEnabled) McpHierarchyDeps(
            hierarchyActivityManager,
            hierarchyOrderManager,
            hierarchyTaskManager,
            hierarchyMessages,
            hierarchyModifications,
            hierarchyActivities,
            hierarchyOrders,
            hierarchyTasks,
            hierarchyDependencies,
            hierarchyModificationApplier,
            hierarchyRunManager,
            hierarchyPermissions,
            hierarchyRevocations,
            hierarchyGrants,
            runStops = hierarchyRunStops,
            textEnabled = mcpSettings.hierarchyTextEnabled,
            projectExists = { projectRepo.get(it) != null },
            controller = hierarchyOperationController,
            // 操作コンテキスト (docs/design/23)。message_send / modification_decide が主体を検証する。
            operations = operationContextService,
        ) else null,
        // The cycle tree tool (kivra_task_list) serves only while the autopilot answers, as the REST task routes do.
        tasks = SelfDevOperatorRepository(database).takeIf { autopilotSettings.config != null },
        plans = if (mcpSettings.planEnabled) McpPlanDeps(
            planManager,
            planProjects,
            hierarchyActivities,
            textEnabled = mcpSettings.planTextEnabled,
            operations = operationContextService,
        ) else null,
        // MCP も操作ヘッダ付きの要求の操作コンテキストを解決し、書き込み tool の呼び出しを監査記録に残す。
        operations = operationContextService,
    )
    // The polling driver of hierarchy activities (operation.kind == polling). Off unless KIVRA_HIERARCHY_POLL_ENABLED=true.
    // Behaviorless without a registered polling handler: polling activities are then refused and logged, not executed.
    // Shared with the ai-scheduler trigger below: an external wake-up ticks the same poller.
    val hierarchyPoller = net.kigawa.kivra.hierarchy.HierarchyPoller(
        hierarchyActivities,
        hierarchyOperationController,
        net.kigawa.kivra.hierarchy.HierarchyPollSettings.fromEnv(env).interval,
    )
    if (net.kigawa.kivra.hierarchy.HierarchyPollSettings.fromEnv(env).enabled) {
        hierarchyPoller.start(this)
    }
    selfDevParts?.worker?.start(this)
    selfDevParts?.planWorker?.start(this)
    // ADR 0014 S1: the shadow judgement of the automatic merge. Started only with its switch on (the watch is null otherwise).
    selfDevParts?.autoMergeShadow?.start(this)
    // ADR 0014 active: the automatic merge. Started only with KIVRA_SELFDEV_AUTOMERGE_ACTIVE_ENABLED=true (the watch is null otherwise).
    selfDevParts?.autoMergeActive?.start(this)
    // ADR 0014 section 4: the post-merge watch of main's CI. Started only with the automatic merge (null otherwise).
    selfDevParts?.postMergeWatch?.start(this)
    // ADR 0008 addendum: the AI review of the bot's pull requests. Started only with its switch on (the watch is null otherwise).
    selfDevParts?.prReview?.start(this)
    // Issue #225: the incident issue of a self-development failure. Started only with its switch on (the watch is null otherwise).
    selfDevParts?.incidentIssue?.start(this)
    // Issue #226: the incident fix. Started only with its switch on and the autopilot on (the watch is null otherwise).
    selfDevParts?.incidentFix?.start(this)
    // The memory's retention step (ADR 0016 section 9). Started only with the memory switch on.
    memoryRepo?.let { repo -> SelfDevMemoryRetentionWorker({ repo.purgeRetention() }, SelfDevMemoryRetentionWorker.DEFAULT_INTERVAL).start(this) }
    if (unpricedAutoRelease.enabled) {
        net.kigawa.kivra.db.UnpricedAutoReleaseWorker(budgetStore::autoReleaseUnpriced, unpricedAutoRelease.grace).start(this)
    }
    if (orphanAutoRelease?.enabled == true) {
        net.kigawa.kivra.db.SelfDevOrphanAutoReleaseWorker(runs::autoReleaseUnknownRuns, orphanAutoRelease.grace).start(this)
    }
    // Working Memory (V64, design #6 section 5.5): a rebuildable scratch space, purged after its retention window.
    net.kigawa.kivra.db.WorkingMemoryPurgeWorker(workingMemory::purgeExpired).start(this)
    // The FX expiry warning (daily). FX is read only when a USD path is on (the agent API or self-development, which need the rate);
    // otherwise nothing is read and nothing is started.
    val fxSettings = if (agentApiSettings.auth != null || selfDevSettings.enabled) fxSettingsForWarning(env) else null
    // The expiry warning reads the rate in force, so it sees the automatic refresher's updates.
    fxSettings?.let {
        FxExpiryWatcher(it, configProvider = { fxRates?.current() ?: it }).start(this)
        // The automatic refresh (KIVRA_FX_REFRESH_ENABLED). Off by default: it changes where the USD rate comes from. It loads
        // the newest stored rate first, then fetches at startup and once per interval. A failure leaves the env value in force.
        val refresh = net.kigawa.kivra.fx.FxRefreshSettings.fromEnv(env)
        if (refresh.enabled && fxRates != null) {
            val refresher = net.kigawa.kivra.fx.FxRateRefresher(
                envConfig = it,
                store = net.kigawa.kivra.fx.DbFxRateStore(database),
                rates = fxRates,
                source = net.kigawa.kivra.fx.FrankfurterFxQuoteSource(),
                interval = refresh.interval,
            )
            refresher.loadStored()
            refresher.start(this)
        }
    }
    // Built only when the autopilot is enabled (ADR 0011 section 5). Its monthly-budget check reads the same store as the coding ledger.
    autopilotSettings.config?.let { autopilot ->
        val dispatcher = AutopilotDispatcher(
            database = database,
            runs = runs,
            config = autopilot,
            maxActiveSelfDev = selfDevSettings.maxActiveRuns,
            budgetAllows = { share ->
                val usage = budgetStore.usage(budgetConfig.tenantId)
                autopilotBudgetAllows(usage.committed, usage.reserved, budgetConfig.monthlyLimitJpy, share)
            },
        )
        autopilotDispatcherHolder[0] = dispatcher
        dispatcher.start(this)
    }
    // The coding reconcile and the retention of stored change sets (ADR 0010 addendum 6). Only when the agent API is on.
    codingService?.let {
        CodingReconcileWorker(
            it, codingResults, agentApiSettings.reconcileInterval, agentApiSettings.resultRetention,
            monitorPurge = checkNotNull(codingMonitor),
            monitorRetention = agentApiSettings.monitorRetention,
        ).start(this)
    }
    // The auto-recovery worker: periodically recovers RETRY_WAITING runs and reconciles UNKNOWN operations.
    // Always started so that stuck runs can recover even without the agent API.
    run {
        val leaseStore = SqlLeaseStore(database, workers = net.kigawa.kivra.db.WorkerRepository(database))
        val journalRepo = net.kigawa.kivra.db.OperationJournalRepository(
            database,
            net.kigawa.kivra.db.NoOpTrustedEvidenceAuthority,
        )
        net.kigawa.kivra.agent.AutoRecoveryWorker(
            runs = runs,
            journal = journalRepo,
            leases = leaseStore,
            config = net.kigawa.kivra.agent.AutoRecoveryConfig(),
        ).start(this)
    }
    // The code auto-fix worker: periodically scans for code issues (compilation errors, test failures)
    // and attempts to fix them using the DeveloperPort.
    // Started only when self-development is enabled (DeveloperPort is available).
    selfDevParts?.developer?.let { developer ->
        net.kigawa.kivra.agent.CodeAutoFixWorker(
            developer = developer,
            codeScanner = env["KIVRA_CODE_AUTOFIX_REPO_ROOT"]?.trim()?.takeIf { it.isNotEmpty() }?.let { root ->
                // Opt-in: running the compile command is heavy, so it needs an explicit repo root.
                net.kigawa.kivra.agent.ProcessCodeIssueScanner(
                    repoRoot = java.nio.file.Path.of(root),
                    compileCommand = (env["KIVRA_CODE_AUTOFIX_COMPILE_COMMAND"]?.trim()?.takeIf { it.isNotEmpty() }
                        ?: "./gradlew compileKotlin --console=plain --quiet").split(Regex("\\s+")),
                )
            } ?: net.kigawa.kivra.agent.NoOpCodeIssueScanner,
            config = net.kigawa.kivra.agent.CodeAutoFixConfig(),
        ).start(this)
    }
    // The config auto-fix worker: periodically scans for configuration and environment issues
    // and attempts to fix them automatically.
    // Always started so that config issues can be detected and resolved.
    net.kigawa.kivra.agent.ConfigAutoFixWorker(
        configScanner = net.kigawa.kivra.agent.EnvConfigIssueScanner(
            env = env,
            database = config.database,
            requiredEnvVars = env["KIVRA_CONFIG_AUTOFIX_REQUIRED_ENV"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
            endpoints = env["KIVRA_CONFIG_AUTOFIX_ENDPOINTS"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
        ),
        config = net.kigawa.kivra.agent.ConfigAutoFixConfig(),
    ).start(this)
    // Phase C6: Kill Switch (design #3 section 9) — created before Orchestrator so it can be used in routing.
    val killSwitch = KillSwitch(KillSwitch.initialStateFromEnv(env))
    
    // The Orchestrator (design #3 section 5.1). Started only when explicitly enabled and fusha-task is configured.
    // It polls fusha-task for tasks, admits them through RunAdmission, and dispatches to AgentManager.
    // AgentManager is nullable: without a TrustedEvidenceAuthority, it cannot run agents, but the Orchestrator
    // still polls and admits tasks (they will stay in CREATED state until AgentManager is wired).
    // ai-scheduler callback targets (design #3 section 11, Phase C5 delivery). Assigned when the block below
    // runs; empty when the orchestrator is off (callbacks then 404 for every job).
    // The poll-loop client is captured alongside: the loop re-observes the same jobs through the same handlers.
    var scheduleCallbackTargets: Map<String, net.kigawa.kivra.routes.ScheduleCallbackTarget> = emptyMap()
    var schedulePollClient: ScheduleClient? = null
    if (orchestratorSettings.enabled) {
        val fushaConfig = FushaTaskConfigLoader.from(environment.config)
        val fushaAdapter = FushaTaskAdapter(
            config = fushaConfig,
            client = io.ktor.client.HttpClient(),
            tokens = requireNotNull(fushaConfig.staticToken) {
                "Orchestrator requires KIVRA_FUSHA_TOKEN (static token)"
            }.let(::StaticTokenProvider),
        )
        val pollerConfig = TaskPollerConfigLoader.from(environment.config)
        val leaderLeaseRepo = LeaderLeaseRepository(database)
        val admissionPolicy = AdmissionPolicyConfigLoader.from(env)
        val runAdmission = DbRunAdmission(database, runs, audit, policy = admissionPolicy)
        val defaultProfile = AgentProfile(
            name = "default",
            version = "1",
            templateId = fushaConfig.environment,
        )
        // Outbox publisher is optional; built when fusha-task write is available.
        val outboxPublisher = FushaTaskOutboxPublisher(
            outbox = OutboxRepository(database),
            adapter = fushaAdapter,
            publisherId = "orchestrator",
            config = net.kigawa.kivra.fusha.outbox.FushaTaskOutboxConfig(),
        )
        // Build AgentManager (design #3 section 6, Phase B1).
        // Uses NoOpTrustedEvidenceAuthority for MVP: evidence-gated transitions are not yet needed.
        // ExkesAdapter is optional: if exkes is unavailable, AgentManager still works but cannot create Workspaces.
        val exkesBaseUrl = env["KIVRA_EXKES_BASE_URL"]?.trim()?.takeIf { it.isNotEmpty() }
        val exkesAdapter = exkesBaseUrl?.let { url ->
            net.kigawa.kivra.exkes.ExkesAdapter(
                client = io.ktor.client.HttpClient(),
                config = net.kigawa.kivra.exkes.ExkesConfig(baseUrl = url),
            )
        }
        val agentManager: net.kigawa.kivra.agent.AgentManager? = if (exkesAdapter != null) {
            val leaseStore = SqlLeaseStore(database, workers = net.kigawa.kivra.db.WorkerRepository(database))
            val agentRepo = net.kigawa.kivra.db.AgentRepository(database)
            val journalRepo = net.kigawa.kivra.db.OperationJournalRepository(
                database,
                net.kigawa.kivra.db.NoOpTrustedEvidenceAuthority,
            )
            val amConfig = net.kigawa.kivra.agent.AgentManagerConfig(
                tenantId = budgetConfig.tenantId,
                providerContractVersion = "1",
            )
            net.kigawa.kivra.agent.AgentManager(
                workerId = "orchestrator:1",
                port = exkesAdapter,
                leases = leaseStore,
                runs = runs,
                agents = agentRepo,
                journal = journalRepo,
                config = amConfig,
                authority = net.kigawa.kivra.db.NoOpTrustedEvidenceAuthority,
            )
        } else {
            null
        }
        // local Reaper (design #3 section 11): ai-scheduler の reaper job の wake-up と
        // SchedulePollLoop の再観測から runOnce を回す。exkes 未設定時は port が無いため null
        // (ハンドラは skip する)。既定 config は dryRun=true・autoDeleteEnabled=false (削除しない)。
        val reaper: net.kigawa.kivra.reaper.Reaper? = exkesAdapter?.let { port ->
            net.kigawa.kivra.reaper.Reaper(
                port = port,
                database = database,
                config = net.kigawa.kivra.reaper.ReaperConfig(),
            )
        }

        // Build ReviewerPipeline (design #3 section 4.3, Phase C2).
        val reviewerPipeline = net.kigawa.kivra.reviewer.ReviewerPipeline(
            runRepo = runs,
            config = net.kigawa.kivra.reviewer.ReviewerPipelineConfig(),
        )

        // Build Orchestrator (implements TaskEventSink for the poller).
        // TaskPoller and Orchestrator have a circular dependency: the poller needs the sink (Orchestrator),
        // and the Orchestrator needs the poller. Resolve it with a lateinit pattern.
        lateinit var orchestrator: Orchestrator
        val poller = TaskPoller(fushaAdapter, object : net.kigawa.kivra.fusha.poller.TaskEventSink {
            override suspend fun publish(events: List<net.kigawa.kivra.fusha.poller.TaskPollEvent>) {
                orchestrator.publish(events)
            }
        }, pollerConfig)
        val reclMemory = ReclWiring.fromEnvironment(reclSettings)
        monitor.subscribe(ApplicationStopped) { reclMemory?.close() }
    // A graceful stop hands this Pod's Run leases to the next Pod at once: without it a rollout leaves the running Runs skipped
    // (LEASE_NOT_ACQUIRED) until the lease expires. Only this owner's non-terminal Runs are touched.
    monitor.subscribe(ApplicationStopped) {
        val store = net.kigawa.kivra.db.SqlLeaseStore(database)
        runCatching { store.releaseAll("orchestrator:1") }
        runCatching { selfDevSettings.config?.workerId?.let { owner -> store.releaseAll(owner) } }
    }
        // The recall scope exists only when recl is wired: OFF must not validate the tenant id and must not search.
        val memoryScope = reclMemory?.let { ScopeRef.tenant(budgetConfig.tenantId) }
        val reclSummaryWriter = ReclSummaryWriter(memoryService = reclMemory)
        val orchestratorMetrics = OrchestratorMetrics(null) // MetricsRegistry not available here; wired after routing

        orchestrator = Orchestrator(
            poller = poller,
            admission = runAdmission,
            profile = defaultProfile,
            leaderLeaseRepo = leaderLeaseRepo,
            runRepo = runs,
            config = requireNotNull(orchestratorSettings.config),
            policy = admissionPolicy,
            outboxPublisher = outboxPublisher,
            agentManager = agentManager,
            reviewerPipeline = reviewerPipeline,
            plannerPipeline = PlannerPipeline(
                runRepo = runs,
                fushaAdapter = fushaAdapter,
                reviewerPipeline = reviewerPipeline,
                config = PlannerPipelineConfig(),
            ),
            reclContextSearch = ReclContextSearch(memoryService = reclMemory),
            memoryScope = memoryScope,
            reclSummaryWriter = reclSummaryWriter,
            workingMemory = workingMemory,
            runCompletion = net.kigawa.kivra.recl.RunCompletionRecorder(workingMemory, reclSummaryWriter, memoryScope),
            orchestratorMetrics = orchestratorMetrics,
            killSwitch = killSwitch,
        )
        orchestrator.start(this)

        // Wire ai-scheduler to trigger Orchestrator tick and Reaper (design #3 section 11, Phase C5).
        // ai-scheduler is best-effort: if unavailable, the Orchestrator continues with its internal timer.
        if (schedulerSettings.enabled) {
            val schedConfig = AiSchedulerConfig(
                baseUrl = requireNotNull(schedulerSettings.baseUrl),
                allowInsecureHttp = schedulerSettings.baseUrl!!.startsWith("http://localhost")
                    || schedulerSettings.baseUrl!!.startsWith("http://127.0.0.1"),
                devAllowInMemoryDedup = true,
            )
            val schedClient = AiSchedulerAdapter(
                client = io.ktor.client.HttpClient(),
                config = schedConfig,
                dedup = InMemoryTriggerDedupStore(),
            )
            schedulePollClient = schedClient
            val envName = schedulerSettings.env ?: "dev"

            // Register jobs in a coroutine scope (upsertJob is suspend)
            kotlinx.coroutines.runBlocking {
                try {
                    // Register Orchestrator tick job
                    val tickJobName = JobNaming.build(envName, "orchestrator-tick")
                    val tickSpec = net.kigawa.kivra.core.JobSpec(
                        name = tickJobName,
                        cron = schedulerSettings.tickCron,
                        runAt = null,
                    )
                    schedClient.upsertJob(
                        spec = tickSpec,
                        key = net.kigawa.kivra.core.IdempotencyKey("scheduler:tick-job"),
                        writer = net.kigawa.kivra.core.ScheduleWriterLease("orchestrator", 1),
                    )
                    logger.info("scheduler: registered tick job {}, cron={}", tickJobName, schedulerSettings.tickCron)

                    // Register Reaper job
                    val reaperJobName = JobNaming.build(envName, "reaper")
                    val reaperSpec = net.kigawa.kivra.core.JobSpec(
                        name = reaperJobName,
                        cron = schedulerSettings.reaperCron,
                        runAt = null,
                    )
                    schedClient.upsertJob(
                        spec = reaperSpec,
                        key = net.kigawa.kivra.core.IdempotencyKey("scheduler:reaper-job"),
                        writer = net.kigawa.kivra.core.ScheduleWriterLease("orchestrator", 1),
                    )
                    logger.info("scheduler: registered reaper job {}, cron={}", reaperJobName, schedulerSettings.reaperCron)

                    // Register the hierarchy-poll job. Delivery is two-channel (at-least-once):
                    // POST /api/scheduler/callback plus the SchedulePollLoop below, sharing one
                    // dedup handler per job. Until either channel fires, the internal
                    // HierarchyPoller above remains the driver, and HierarchyScheduleTrigger
                    // is the sink a delivery calls.
                    val hierarchyPollJobName = JobNaming.build(envName, "hierarchy-poll")
                    val hierarchyPollSpec = net.kigawa.kivra.core.JobSpec(
                        name = hierarchyPollJobName,
                        cron = schedulerSettings.tickCron,
                        runAt = null,
                    )
                    schedClient.upsertJob(
                        spec = hierarchyPollSpec,
                        key = net.kigawa.kivra.core.IdempotencyKey("scheduler:hierarchy-poll-job"),
                        writer = net.kigawa.kivra.core.ScheduleWriterLease("orchestrator", 1),
                    )
                    logger.info("scheduler: registered hierarchy-poll job {}, cron={}", hierarchyPollJobName, schedulerSettings.tickCron)

                } catch (e: Exception) {
                    logger.warn("scheduler: failed to register jobs, ai-scheduler may be unavailable, exception={}",
                        e.javaClass.simpleName)
                }
            }
        }

    // ai-scheduler callback targets (design #3 section 11, Phase C5 delivery).
    // Only jobs with a wired local sink are exposed (orchestrator tick / hierarchy-poll / reaper).
    if (schedulerSettings.enabled) {
        val callbackEnv = schedulerSettings.env ?: "dev"
        val callbackTickJob = JobNaming.build(callbackEnv, "orchestrator-tick")
        val callbackHierarchyJob = JobNaming.build(callbackEnv, "hierarchy-poll")
        val callbackReaperJob = JobNaming.build(callbackEnv, "reaper")
        scheduleCallbackTargets = mapOf(
            callbackTickJob to net.kigawa.kivra.routes.ScheduleCallbackTarget(
                ref = net.kigawa.kivra.core.JobRef(callbackTickJob),
                handler = ScheduleTriggerHandler(
                    InMemoryTriggerDedupStore(),
                    allowInMemoryForDev = true,
                    sink = orchestrator,
                ),
            ),
            callbackHierarchyJob to net.kigawa.kivra.routes.ScheduleCallbackTarget(
                ref = net.kigawa.kivra.core.JobRef(callbackHierarchyJob),
                handler = ScheduleTriggerHandler(
                    InMemoryTriggerDedupStore(),
                    allowInMemoryForDev = true,
                    sink = net.kigawa.kivra.hierarchy.HierarchyScheduleTrigger(hierarchyPoller),
                ),
            ),
            callbackReaperJob to net.kigawa.kivra.routes.ScheduleCallbackTarget(
                ref = net.kigawa.kivra.core.JobRef(callbackReaperJob),
                handler = ScheduleTriggerHandler(
                    InMemoryTriggerDedupStore(),
                    allowInMemoryForDev = true,
                    sink = ReaperScheduleTrigger(reaper),
                ),
            ),
        )
    }

    // Polling fallback for ai-scheduler callback delivery (design #1 section 4.4).
    // Re-observes each wired job through the SAME handler the callback entrance uses,
    // so a missed callback still wakes the sink (re-observation dedupes to DUPLICATE).
    // Failures (including ai-scheduler down) are logged per job and never break the loop.
    if (schedulerSettings.enabled && schedulerSettings.pollEnabled) {
        val pollClient = schedulePollClient
        val pollEntries = scheduleCallbackTargets.values.map { target ->
            net.kigawa.kivra.hierarchy.SchedulePollLoop.Entry(target.ref, target.handler, target.defaultKind)
        }
        if (pollClient != null && pollEntries.isNotEmpty()) {
            net.kigawa.kivra.hierarchy.SchedulePollLoop(pollClient, pollEntries, schedulerSettings.pollInterval).start(this)
            logger.info("scheduler: poll loop started, interval={}s, jobs={}",
                schedulerSettings.pollInterval.seconds, pollEntries.size)
        } else {
            logger.warn("scheduler: poll loop skipped (no client or no wired jobs)")
        }
    }
    }

    // OIDC session persistence: set up before routing so the session-aware identity is available to all API routes.
    val oidcSessionSettings = OidcSessionSettings.fromEnv(env)
    val sessionStore: DbSessionStore? = oidcSessionSettings?.let { DbSessionStore(database) }

    // Wrap taskApiIdentity with session cookie support: a request authenticated by a valid session cookie
    // uses the session's principal; otherwise falls back to the Bearer token (or other configured mode).
    val taskApiIdentityWithSession: TaskApiIdentity? = taskApiIdentity?.let { identity ->
        if (sessionStore != null) {
            identity.withSessionCookie(oidcSessionSettings!!.sessionCookieName, sessionStore)
        } else {
            identity
        }
    }

    // V87 追補: 対応付け UI の認証ユーザー候補検索 (Keycloak Admin API)。資格情報が未設定なら無効。
    val keycloakUserDirectory = net.kigawa.kivra.auth.KeycloakUserDirectory.fromEnv(env)

    val agentParts = agentApiSettings.auth?.let { auth ->
        AgentApiDeps(
            checkNotNull(codingService),
            AgentIdentity(auth, RefreshingJwkProvider(auth.jwksUrl)),
            checkNotNull(codingMonitor),
            claudeAccounts = { claudeAccountRepo.list().map { acct ->
                net.kigawa.kivra.routes.AgentClaudeAccountEntry(
                    acct.accountId, acct.federationRuleId, acct.organizationId, acct.serviceAccountId, acct.workspaceId,
                )
            } },
            // The agent's allowlist: registered plus seed ids, so a newly registered account reaches the agent without a restart.
            claudeAccountIds = { claudeAccountCatalog.ids() },
        )
    }

    // The run execution read API (ADR 0012 PR 3): read only. Its operator check reuses the Task API's verifier, with the agent role refused.
    val executionDeps = taskApiIdentityWithSession?.let {
        val agentRole = agentApiSettings.auth?.let { auth -> RequiredRole(auth.requiredClient, auth.requiredRole) }
        runExecutionDeps(runs, database, it, resolveOperatorVerifier(env, agentRole), agentApiSettings.attemptReserveUsd)
    }

    install(ContentNegotiation) { json() }
    install(OperationAuditPlugin)
    install(SSE)
    install(Authentication)

    val metrics = MetricsRegistry()
    routing {
        // The public landing page at `/` (no auth, no API). The app and its API live under `/ui/compose` and `/api/`.
        configureLandingRoutes()
        configureHealthRoutes()
        configureReadyRoutes(ReadinessChecker(dataSource))
        configureScheduleCallbackRoutes(
            net.kigawa.kivra.routes.ScheduleCallbackDeps(
                scheduleCallbackTargets,
                schedulerSettings.callbackSecret,
            ),
        )
        // Phase C6: Kill Switch API (design #3 section 9)
        configureKillSwitchRoutes(killSwitch)
        if (devPreviewEnabled) {
            configureDevPreviewRoutes()
            configureDevTaskSubmitRoutes()
        }
        if (taskApiIdentityWithSession != null) {
            configureTaskApiRoutes(runs, taskApiIdentityWithSession, selfDevSettings.config?.repo, permissionGuard, projectRepo, operationContextService, prReviews = prReviewStore)
            configureTaskRequestRoutes(TaskRequestRepository(database), runs, taskApiIdentityWithSession, permissionGuard, projectRepo, operationContextService)
            configureOperationApiRoutes(runs, readOnlyOperationJournal(database), taskApiIdentityWithSession, permissionGuard, operationContextService)
            configureHierarchyRoutes(
                hierarchyActivityManager,
                hierarchyOrderManager,
                hierarchyTaskManager,
                hierarchyDependencies,
                taskApiIdentityWithSession,
                permissionGuard,
                projectExists = { projectRepo.get(it) != null },
                permissions = hierarchyPermissions,
                revocations = hierarchyRevocations,
                grants = hierarchyGrants,
                taskRuns = hierarchyRunManager,
                controller = hierarchyOperationController,
                stops = hierarchyRunStops,
                operations = operationContextService,
            )
            configureHierarchyEventRoutes(
                taskApiIdentityWithSession,
                permissionGuard,
            )
            configureHierarchyRunRoutes(
                hierarchyTasks,
                hierarchyRunManager,
                taskApiIdentityWithSession,
                permissionGuard,
                hierarchyRunStops,
                operations = operationContextService,
            )
            configurePlanRoutes(
                planManager,
                planProjects,
                hierarchyActivities,
                taskApiIdentityWithSession,
                permissionGuard,
                operations = operationContextService,
            )
            configureHierarchyBudgetRoutes(
                hierarchyBudgets,
                taskApiIdentityWithSession,
                permissionGuard,
                orders = hierarchyOrders,
                tasks = hierarchyTasks,
                operations = operationContextService,
            )
            configureHierarchyCommsRoutes(
                hierarchyActivities,
                hierarchyOrders,
                hierarchyTasks,
                hierarchyMessages,
                hierarchyModifications,
                hierarchyModificationApplier,
                taskApiIdentityWithSession,
                permissionGuard,
                controller = hierarchyOperationController,
                operations = operationContextService,
            )
            configureOperationContextRoutes(
                operationContextService,
                taskApiIdentityWithSession,
                permissionGuard,
                // sub のみの対応付け入力を owner key に組み立てる (担当者の紐付けと同じ規約)。
                oidcIssuer = env["KIVRA_OIDC_ISSUER"]?.trim()?.takeIf { it.isNotEmpty() },
                // 対応付け候補 (担当に紐付く認証ユーザー) の一覧と memberRef からの解決。
                assignees = assigneeRepo,
                // Keycloak Admin API で一覧に無い認証ユーザーを検索する。資格情報未設定なら 503。
                keycloakUsers = keycloakUserDirectory,
            )
            configureProjectRoutes(
                projectRepo, runs, taskApiIdentityWithSession, permissionGuard, selfDevSettings.config?.repo,
                backfill = ProjectBackfillRepository(database),
                members = projectMembers,
                budgets = budgetStore,
                drain = ProjectDrainRepository(database, budgetStore),
                chatRepo = projectChatRepo,
                chatActions = projectChatActions,
                chatReply = projectChatReply,
                chatTools = projectChatTools,
                claudeAccounts = claudeAccountCatalog,
                operations = operationContextService,
            )
            configureClaudeAccountRoutes(claudeAccountRepo, claudeAccountCatalog, taskApiIdentityWithSession, permissionGuard)
            // The UI calls the Task API, so it is served only when the Task API is enabled.
            configureUiRoutes()
            configureBudgetAdminRoutes(budgetStore, taskApiIdentityWithSession, fx = fxSettings, fxProvider = { fxRates?.current() ?: fxSettings }, operatorView = budgetStore, guard = permissionGuard)
            configureSelfDevAdminRoutes(runs, taskApiIdentityWithSession, permissionGuard, operationContextService)
            configureRunViewRoutes(runs, taskApiIdentityWithSession, selfDevSettings, permissionGuard, projectRepo, operationContextService, prReviews = prReviewStore)
            if (autopilotRoutes != null) configureSelfDevAutopilotRoutes(autopilotRoutes, operationContextService)
            if (memoryRoutes != null) configureSelfDevMemoryRoutes(memoryRoutes, operationContextService)
            if (assigneeRoutes != null) configureSelfDevAssigneeRoutes(assigneeRoutes, operationContextService)
            executionDeps?.let { configureRunExecutionRoutes(it.withGuard(permissionGuard, operationContextService)) }
        }
        if (selfDevParts != null) configureSelfDevRoutes(selfDevParts.routes.withGuard(permissionGuard, operationContextService))
        registerMcpRoutes(mcpDeps)
        if (agentParts != null) configureAgentApiRoutes(agentParts)
        configureObservabilityRoutes(metrics, config.metrics)
        // OIDC login session routes (login/logout/callback)
        if (oidcSessionSettings != null && sessionStore != null) {
            configureOidcSessionRoutes(oidcSessionSettings, sessionStore) { principal ->
                operationContextService.revokeAllPrivileged(principal)
            }
        }
    }
}
