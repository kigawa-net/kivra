package net.kigawa.kivra.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PermanentDrawerSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiMe
import net.kigawa.kivra.ui.api.ApiProject
import net.kigawa.kivra.ui.api.ApiSession
import net.kigawa.kivra.ui.screens.*

/**
 * 呼び出し者の権限。[KivraApp] が `/api/selfdev/me` を 1 回読んで入れる。読めていないときは [CallerPermissions.UNKNOWN]
 * (何も隠さない。旧 UI と同じ)。各画面は [LocalCallerPermissions].current で操作の出し分けに使う。
 */
val LocalCallerPermissions = compositionLocalOf { CallerPermissions.UNKNOWN }

/** 自己開発の有無(ホームに出す)。読み直しの度に [KivraApp] が読む。 */
val LocalSelfDevAvailability = compositionLocalOf { SelfDevAvailability.LOADING }

/** 自律運転の有無(節と、その画面の一覧を出すかに使う)。読み直しの度に [KivraApp] が読む。 */
val LocalAutopilotAvailability = compositionLocalOf { AutopilotAvailability.LOADING }

/** プロジェクトの一覧(id から名前を引く。作成フォームの表示などに使う)。[KivraAppContent] が入れる。 */
val LocalProjects = compositionLocalOf { emptyList<ApiProject>() }

/**
 * 現在の操作主体(提案書 §5 Identity Selector)。表示専用で、権限の判定は [LocalCallerPermissions] のまま。
 * バックエンドに acting-as は無いため、サーバーへの要求は変わらない。
 */
val LocalActingAs = compositionLocalOf<ActingIdentity?> { null }

/** 時刻の表示(端末の地域の `HH:MM:SS`)。 */
private val clockText: (Long) -> String = { formatClock(it.toDouble()) }

/**
 * Root composable for the Kivra Compose UI.
 * This is the entry point for all platforms (Web, Desktop, Android, iOS).
 */
@Composable
fun KivraApp() {
    // 権限は読み込みのたびではなく起動時に 1 回だけ読む(旧 UI の loadMe と同じ)。失敗は UNKNOWN。
    // 表示の出し分けは UX のためで、サーバーが各リクエストで判定する。
    var permissions by remember { mutableStateOf(CallerPermissions.UNKNOWN) }
    // ヘッダーに出す役割(旧 UI の me-role / me-note)。同じ応答を 1 回だけ使う。
    var me by remember { mutableStateOf<ApiMe?>(null) }
    LaunchedEffect(Unit) {
        val read = try {
            ApiClient.getMe()
        } catch (e: Exception) {
            null
        }
        me = read
        permissions = read?.let { CallerPermissions.of(it) } ?: CallerPermissions.UNKNOWN
    }

    // 読み直しの合図。手動の「更新」と定期更新で増える。表示中の画面は [LocalRefreshCount] をキーにして読み直す。
    var refreshCount by remember { mutableStateOf(0) }
    // 手動の「更新」の時刻(ヘッダーの「最終更新」。旧 UI の refresh-all-at と同じく、手動の更新だけで変える)。
    var lastManualRefreshAt by remember { mutableStateOf<Long?>(null) }
    // 最後に読み直しを始めた時刻。定期更新の間隔の基準(手動も含む)。
    var lastAttemptAt by remember { mutableStateOf(0L) }
    var selfDev by remember { mutableStateOf(SelfDevAvailability.LOADING) }
    var autopilot by remember { mutableStateOf(AutopilotAvailability.LOADING) }
    var health by remember { mutableStateOf(HealthState()) }
    // ナビの出し分け(旧 UI の予算の節・承認の節の表示条件)。予算は読めたときだけ、承認は件数が読めたときだけ。
    var budgetVisible by remember { mutableStateOf(false) }
    var pendingApprovals by remember { mutableStateOf<Int?>(null) }

    val refresh: () -> Unit = {
        refreshCount += 1
        lastAttemptAt = nowMillis().toLong()
    }

    // 読み直しの度に、自己開発の有無・自律運転の有無と接続を読む(旧 UI の refreshStatus・refreshAutopilot と checkHealth)。
    // 自動化の項目を出すかだけに使う。自律運転の画面は自分で読む。
    LaunchedEffect(refreshCount) {
        // 起動時の getMe が通信の失敗で読めていないときだけ読み直す(起動直後の abort が再現するため。成功後は送らない)。
        // 401(セッション切れ)の後は送らず、バナーの案内に従う。表示の出し分けは UX のためで、判定はサーバーが行う。
        // 初回(refreshCount == 0)は上の起動時読み込みに任せ、二重に送らない。
        if (refreshCount > 0 && me == null && !ApiSession.expired) {
            val reread = try {
                ApiClient.getMe()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            me = reread
            permissions = reread?.let { CallerPermissions.of(it) } ?: CallerPermissions.UNKNOWN
        }
        selfDev = try {
            selfDevAvailabilityOf(ApiClient.getSelfDevStatus().enabled)
        } catch (e: Exception) {
            SelfDevAvailability.UNKNOWN
        }
        val autopilotNow = try {
            autopilotAvailabilityOf(ApiClient.getAutopilot().enabled)
        } catch (e: Exception) {
            AutopilotAvailability.HIDDEN
        }
        autopilot = autopilotNow
        // 承認の件数。自律運転が有効なときだけ読む(旧 UI の ORD と同じ。読めない・403・503 は null で出さない)。
        pendingApprovals = if (autopilotNow != AutopilotAvailability.ENABLED) {
            null
        } else {
            try {
                ApiClient.getApprovals().size
            } catch (e: Exception) {
                null
            }
        }
        budgetVisible = try {
            loadBudgetOrHidden() != null
        } catch (e: Exception) {
            false
        }
        val ok = ApiClient.checkHealth()
        health = health.after(ok, nowMillis().toLong())
    }

    // 定期更新。1 秒ごとに見て、間隔を過ぎていて、隠れていなくて、送信中・ダイアログ表示中でなければ読み直す(旧 UI の tick)。
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            if (shouldAutoRefresh(
                    now = nowMillis().toLong(),
                    lastAttemptAt = lastAttemptAt,
                    hidden = isDocumentHidden(),
                    holds = ApiSession.holds,
                    sessionExpired = ApiSession.expired,
                )
            ) {
                refresh()
            }
        }
    }

    val onManualRefresh: () -> Unit = {
        lastManualRefreshAt = nowMillis().toLong()
        refresh()
    }

    CompositionLocalProvider(
        LocalCallerPermissions provides permissions,
        LocalRefreshCount provides refreshCount,
        LocalSelfDevAvailability provides selfDev,
        LocalAutopilotAvailability provides autopilot,
    ) {
        KivraAppContent(
            connection = connectionLabel(health, clockText),
            lastRefreshText = lastManualRefreshAt?.let { "最終更新: ${clockText(it)}" } ?: "最終更新: 未更新",
            onRefresh = onManualRefresh,
            autopilot = autopilot,
            roleHeader = roleHeaderOf(me),
            pendingApprovals = pendingApprovals,
            budgetVisible = budgetVisible,
            me = me,
        )
    }
}

@Composable
private fun KivraAppContent(
    connection: String,
    lastRefreshText: String,
    onRefresh: () -> Unit,
    autopilot: AutopilotAvailability,
    roleHeader: RoleHeader?,
    pendingApprovals: Int?,
    budgetVisible: Boolean,
    me: ApiMe?,
) {
    val perms = LocalCallerPermissions.current
    // 画面のルート。ブラウザのハッシュと双方向に同期する: 読み込み時に解釈し、遷移時に書き、戻る/進むで読み直す。
    var route by remember { mutableStateOf(parseRoute(currentLocationHash())) }
    val navigate: (Route) -> Unit = { target ->
        // プロジェクトの中の詳細は、今のプロジェクトを引き継ぐ(一覧から開いた詳細は、その一覧のプロジェクトの中に残る)。
        val next = target.withProjectOf(route)
        route = next
        setLocationHash(next.toHash())
    }
    LaunchedEffect(Unit) {
        // 戻る・進む・直接入力。今の画面と同じハッシュ(遷移の直後の通知や、置き換えた旧 URL)は無視する。
        addHashChangeListener {
            val hash = currentLocationHash()
            if (hash != route.toHash()) route = parseRoute(hash)
        }
    }
    // ページタイトル(旧 UI の renderNav の document.title)。画面が変わるたびに入れる。
    LaunchedEffect(route) {
        setDocumentTitle(documentTitleOf(route))
    }

    // プロジェクトの一覧。作成の後と再試行のときに読み直す(旧 UI の loadProjects)。
    var projects by remember { mutableStateOf<List<ApiProject>>(emptyList()) }
    var projectsError by remember { mutableStateOf<String?>(null) }
    var projectsReady by remember { mutableStateOf(false) }
    var projectsReload by remember { mutableStateOf(0) }
    LaunchedEffect(projectsReload) {
        try {
            projects = ApiClient.getProjects()
            projectsError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            projectsError = loadErrorMessage(e)
        }
        projectsReady = true
    }

    // 最後に選んだプロジェクト(この端末の記憶)。プロジェクトの中の画面を開くたびに覚える。旧い URL の行き先に使う。
    // 端末の記憶は検証してから使う(壊れた値は無視。未分類は有効な値)。
    var lastProjectId by remember { mutableStateOf(validLastProjectId(loadLastProjectId())) }
    LaunchedEffect(route) {
        route.projectIdOrNull?.let { id ->
            lastProjectId = id
            saveLastProjectId(id)
        }
    }
    // 旧い一覧の URL(`#/goals` など)は、プロジェクトが決まったらプロジェクトの配下へ置き換える(履歴には残さない)。
    LaunchedEffect(route, projectsReady) {
        val current = route
        if (current is Route.Legacy && projectsReady) {
            val known = if (projectsError == null) projects.map { it.projectId } else null
            val target = resolveLegacy(current.dest, known, lastProjectId)
            route = target
            replaceLocationHash(target.toHash())
        }
    }

    val projectId = route.projectIdOrNull
    val nameOf: (String) -> String? = { id -> projects.find { it.projectId == id }?.name }
    val labelOf: (String) -> String = { id -> projectLabel(id, nameOf(id)) }
    // プロジェクトの画面に並べるリンク。権限と自律運転・API の結果で隠す項目を外す(以前のサイドナビと同じ判定)。
    val visibleLinks: (String) -> List<NavItem> = { id ->
        projectLinkTargets(id).filter {
            perms.navVisible(it.dest) &&
                navVisibleForAutopilot(it.dest, autopilot) &&
                navVisibleForSections(it.dest, autopilot, budgetVisible, pendingApprovals)
        }
    }
    var dropdownExpanded by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var commandPaletteOpen by remember { mutableStateOf(false) }
    // Phase 1 Workspace Shell: ペインの開閉・Activity Bar・タブ・操作主体は UI 側の状態(サーバーには持たない)。
    // Phase 7: レイアウトとタブはこの端末に保存し、次回に復元する。
    var shell by remember { mutableStateOf(decodeShellLayout(loadShellLayout())) }
    var tabs by remember { mutableStateOf(decodeWorkspaceTabs(loadWorkspaceTabs())) }
    var actingAs by remember { mutableStateOf<ActingIdentity?>(null) }
    LaunchedEffect(route) { tabs = tabs.openTab(route.toHash()) }
    LaunchedEffect(shell) { saveShellLayout(encodeShellLayout(shell)) }
    LaunchedEffect(tabs) { saveWorkspaceTabs(encodeWorkspaceTabs(tabs)) }
    // キーボードショートカット(Ctrl/Cmd + B/J/P/K)。ブラウザと競合する組み合わせは preventDefault 済み。
    val currentShell = rememberUpdatedState(shell)
    LaunchedEffect(Unit) {
        addModifiedKeyListener { key ->
            when (shellShortcutOf(key)) {
                ShellShortcut.TOGGLE_EXPLORER -> shell = currentShell.value.toggleExplorer()
                ShellShortcut.TOGGLE_BOTTOM -> shell = currentShell.value.toggleBottom()
                ShellShortcut.SEARCH -> searchOpen = true
                ShellShortcut.COMMAND -> commandPaletteOpen = true
                null -> Unit
            }
        }
    }

    CompositionLocalProvider(LocalProjects provides projects, LocalActingAs provides actingAs) {
        // フォント(日本語)の読み込みを待ってから描く。テーマは KivraTheme が MaterialTheme に渡す。
        KivraTheme {
            if (searchOpen) {
                SearchDialog(
                    projectId = projectId,
                    onDismiss = { searchOpen = false },
                    onNavigate = navigate
                )
            }
            if (commandPaletteOpen) {
                val dismissPalette = { commandPaletteOpen = false }
                ShellCommandPalette(
                    onDismiss = dismissPalette,
                    commands = listOf(
                        ShellCommandAction("検索を開く", "Ctrl+P") { searchOpen = true; dismissPalette() },
                        ShellCommandAction("ホームへ移動", "全体") { navigate(Route.Page(NavDestination.Home)); dismissPalette() },
                        ShellCommandAction("プロジェクト一覧へ移動", "全体") { navigate(Route.Page(NavDestination.Projects)); dismissPalette() },
                        ShellCommandAction("Activity へ移動", "全体") { navigate(Route.Page(NavDestination.Activities)); dismissPalette() },
                        ShellCommandAction("メッセージへ移動", "全体") { navigate(Route.Page(NavDestination.Messages)); dismissPalette() },
                        ShellCommandAction("Explorer の表示切替", "Ctrl+B") { shell = shell.toggleExplorer(); dismissPalette() },
                        ShellCommandAction("Inspector の表示切替", "") { shell = shell.toggleInspector(); dismissPalette() },
                        ShellCommandAction("Bottom Panel の表示切替", "Ctrl+J") { shell = shell.toggleBottom(); dismissPalette() },
                        ShellCommandAction("更新", "") { onRefresh(); dismissPalette() },
                    ),
                )
            }
            Surface(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Title Bar (高さ44px): 検索・コマンド・操作主体の切替。
                    ShellTitleBar(
                        me = me,
                        actingAs = actingAs,
                        onActingAsChange = { actingAs = it },
                        onSearch = { searchOpen = true },
                        onCommand = { commandPaletteOpen = true },
                        onToggleExplorer = { shell = shell.toggleExplorer() },
                        onToggleInspector = { shell = shell.toggleInspector() },
                        onToggleBottom = { shell = shell.toggleBottom() },
                    )
                    // Workspace のタブ(開いた Route の履歴。選択で戻る)。
                    ShellTabsRow(
                        tabs = tabs,
                        onSelect = { hash -> navigate(parseRoute(hash)) },
                        onClose = { hash -> tabs = tabs.closeTab(hash) },
                    )
                    Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        // Activity Bar (幅48px): 機能切替。Graph は Activity 画面へも案内する。
                        ShellActivityBar(
                            activity = shell.activity,
                            onSelect = { next ->
                                shell = shell.selectActivity(next)
                                if (next == ShellActivity.GRAPH) navigate(Route.Page(NavDestination.Activities))
                            },
                        )
                    // サイドナビ: ホーム・プロジェクト一覧、プロジェクト名のリンク、全体の節。プロジェクト配下の項目はダッシュボードのリンクから開く。
                    // Explorer ペイン (幅260px。折りたたみ可能)。
                    if (shell.explorerVisible) {
                    PermanentDrawerSheet(modifier = Modifier.width(EXPLORER_WIDTH_DP.dp)) {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                            Text("Kivra", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(8.dp))
                            // プロジェクトの切替。ヘッダーと同じく、今の画面の種類を引き継ぐ。
                            HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
                            Text(
                                text = "プロジェクト",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)
                            )
                            projects.forEach { project ->
                                NavigationDrawerItem(
                                    selected = route.projectIdOrNull == project.projectId && route !is Route.Page,
                                    onClick = { navigate(route.inProjectContext(project.projectId)) },
                                    label = { Text(project.name) },
                                )
                            }
                            // 未分類は、プロジェクトがあるときだけ出す(ホームと同じ)。
                            if (projects.isNotEmpty()) {
                                NavigationDrawerItem(
                                    selected = isUnassigned(route.projectIdOrNull),
                                    onClick = { navigate(route.inProjectContext(UNASSIGNED_PROJECT_ID)) },
                                    label = { Text(UNASSIGNED_LABEL) },
                                )
                            }
                            sidebarSections(route).forEach { section ->
                                // 権限と自律運転・API の結果で隠す項目を外し、残りが無い節は見出しごと出さない。
                                val items = section.items.filter {
                                    perms.navVisible(it.dest) &&
                                        navVisibleForAutopilot(it.dest, autopilot) &&
                                        navVisibleForSections(it.dest, autopilot, budgetVisible, pendingApprovals)
                                }
                                if (items.isEmpty()) return@forEach
                                section.title?.let { title ->
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)
                                    )
                                }
                                items.forEach { item ->
                                    NavigationDrawerItem(
                                        selected = route.nav == item.dest && route.projectIdOrNull == item.target.projectIdOrNull &&
                                            route.operationParent == item.target.operationParent,
                                        onClick = { navigate(item.target) },
                                        label = { Text(item.dest.label) },
                                    )
                                }
                            }
                        }
                    }
                    // Row の中の縦の区切り。HorizontalDivider は幅を残り全部取るので、後ろの weight の本文が幅 0 になっていた。
                    VerticalDivider()

                    // Main content area
                    Column(modifier = Modifier.weight(1f)) {
                        // セッションが切れた時の案内。入力中の内容は残る(再読み込みするまで送信しない)。
                        if (ApiSession.expired) SessionBanner()
                        // ヘッダーの 1 段目: パンくず(プロジェクト › ページ › 詳細)。全幅にして、長い id は折り返す(右の操作と並べると切れていた)。
                        when (val r = route) {
                            is Route.Invalid -> Text(
                                text = "リンクが正しくありません",
                                style = MaterialTheme.typography.headlineSmall,
                                modifier = Modifier.padding(16.dp)
                            )
                            is Route.Legacy -> Text(
                                text = "読み込み中…",
                                style = MaterialTheme.typography.headlineSmall,
                                modifier = Modifier.padding(16.dp)
                            )
                            else -> Breadcrumb(
                                crumbs = r.breadcrumbs(labelOf),
                                onNavigate = navigate,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        // ヘッダーの 2 段目: 今いるプロジェクトの切替、検索、承認待ち、役割、更新。
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // 今いるプロジェクトの切替(絞り込みではない)。全体の画面では「プロジェクトを選ぶ」。
                            ProjectSelectorDropdown(
                                currentName = projectId?.let { labelOf(it) },
                                projects = projects,
                                onProjectSelected = { id -> navigate(route.inProjectContext(id)) },
                                onOverview = { navigate(Route.Page(NavDestination.Projects)) },
                                dropdownExpanded = dropdownExpanded,
                                onDropdownExpandedChange = { dropdownExpanded = it }
                            )
                            projectsError?.let { message ->
                                Text(
                                    text = "プロジェクト一覧: $message",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 8.dp)
                                )
                                TextButton(onClick = { projectsReload += 1 }) { Text("再試行") }
                            }

                            TextButton(onClick = { searchOpen = true }) { Text("検索") }

                            Text(
                                text = connection,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            )
                            // 承認待ちの件数(1 件以上のとき)。プロジェクトの中なら、そのプロジェクトの承認へ。全体ならホームの要対応へ。
                            headerApprovalsText(pendingApprovals)?.let { text ->
                                TextButton(onClick = {
                                    navigate(if (projectId != null) Route.ProjectPage(projectId, NavDestination.Approvals) else Route.Page(NavDestination.Home))
                                }) { Text(text) }
                            }
                            // 役割と、判定の状態の補足(読めた時だけ)。
                            roleHeader?.let { role ->
                                Column(modifier = Modifier.padding(horizontal = 8.dp)) {
                                    Text(role.roleText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    role.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                }
                            }
                            OutlinedButton(onClick = onRefresh) { Text("更新") }
                            Text(
                                text = lastRefreshText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 8.dp, end = 16.dp)
                            )
                        }
                        HorizontalDivider()

                        // 未分類にはダッシュボードが無いので、一覧への入口はここに出す。
                        if (isUnassigned(projectId)) {
                            ProjectLinks(visibleLinks(UNASSIGNED_PROJECT_ID), approvalsBadgeText(pendingApprovals), route, navigate)
                        }

                        // Main content
                        when (val r = route) {
                            is Route.Page -> when (r.dest) {
                                NavDestination.Home -> HomeScreen(projects, projectsError) { navigate(it) }
                                NavDestination.Projects -> ProjectsScreen(
                                    notice = null,
                                    onNavigate = navigate,
                                    onProjectsChanged = { projectsReload += 1 },
                                )
                                NavDestination.Activities -> ActivitiesScreen(navigate)
                                NavDestination.Messages -> MessagesScreen()
                                NavDestination.Budget -> BudgetScreen()
                                NavDestination.Operations -> OperationsScreen(navigate)
                                NavDestination.Autopilot -> AutopilotScreen()
                                NavDestination.Assignees -> AssigneesScreen(null)
                                else -> Unit
                            }
                            is Route.ProjectPage -> when (r.dest) {
                                NavDestination.Dashboard -> ProjectDashboardScreen(r.projectId, navigate)
                                NavDestination.Activities -> ProjectActivitiesScreen(r.projectId, navigate)
                                NavDestination.Operations -> OperationsScreen(navigate, NodeRef(r.projectId, NodeKind.PROJECT))
                                NavDestination.Tasks -> TasksScreen(r.projectId, navigate)
                                NavDestination.Goals -> GoalsScreen(r.projectId, navigate)
                                NavDestination.Orders -> OrdersScreen(r.projectId, navigate)
                                NavDestination.Approvals -> ApprovalsScreen(r.projectId)
                                NavDestination.Memory -> MemoryScreen(r.projectId)
                                NavDestination.Assignees -> AssigneesScreen(r.projectId)
                                NavDestination.ProjectBudget -> ProjectBudgetScreen(r.projectId)
                                NavDestination.ProjectSettings -> ProjectSettingsScreen(r.projectId)
                                else -> Unit
                            }
                            is Route.ProjectChooser -> ProjectsScreen(
                                notice = "「${r.dest.label}」はプロジェクトごとのページです。プロジェクトを選んでください。",
                                onNavigate = navigate,
                                onProjectsChanged = { projectsReload += 1 },
                            )
                            is Route.Legacy -> Unit
                            is Route.RunDetail -> RunDetailScreen(r.runId, navigate)
                            is Route.OperationChildren -> OperationsScreen(navigate, NodeRef(r.operationId, NodeKind.OPERATION))
                            is Route.OperationDetail -> OperationDashboardScreen(r.operationId, r.operationParent, navigate)
                            is Route.GoalDetail -> GoalDetailScreen(r.taskId, navigate)
                            is Route.OrderDetail -> OrderDetailScreen(r.orderId, navigate)
                            is Route.OrderCycles -> OrderCyclesScreen(r.orderId, navigate)
                            is Route.ActivityDetail -> ActivityDetailScreen(r.activityId, navigate)
                            is Route.HierarchyOrderDetail -> HierarchyOrderDetailScreen(r.activityId, r.orderId, navigate)
                            is Route.HierarchyTaskDetail -> HierarchyTaskDetailScreen(r.orderId, r.taskId)
                            is Route.HierarchyModificationDetail -> HierarchyModificationScreen(r.requestId)
                            is Route.Invalid -> Text(
                                text = "このリンクは開けません。一覧から選び直してください。",
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                    } // Explorer ペインの if
                    // Inspector (幅320px。折りたたみ可能。選択対象の概要。詳細の編集は Phase 2 以降)。
                    if (shell.inspectorVisible) {
                        ShellInspectorPanel(
                            route = route,
                            actingAsLabel = actingAs?.label ?: "Operator",
                            connection = connection,
                            pendingApprovals = pendingApprovals,
                        )
                    }
                }
                // Bottom Panel (高さ可変。ログ・Message・Terminal は Phase 3/5 で接続)。
                if (shell.bottomVisible) {
                    ShellBottomPanel(connection = connection, lastRefreshText = lastRefreshText)
                }
                // Status Bar (高さ24px): 稼働状態・予算・通知。
                ShellStatusBar(
                    connection = connection,
                    pendingApprovals = pendingApprovals,
                    budgetVisible = budgetVisible,
                    lastRefreshText = lastRefreshText,
                    actingAsLabel = actingAs?.label ?: "Operator",
                )
            }
        }
    }
}
}

/** セッション切れの案内(旧 UI の session-banner と同じ趣旨)。再読み込みでサインインし直す。 */
@Composable
private fun SessionBanner() {
    Row(
        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "セッションが切れました（ログインが必要です）。入力中の内容は残っています。",
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.weight(1f),
        )
        Button(onClick = { reloadPage() }) { Text("再読み込みしてログインし直す") }
    }
}

/**
 * ヘッダーのプロジェクト切替。表示は今いるプロジェクトの名前(全体の画面では「プロジェクトを選ぶ」)。
 * 中身は「プロジェクト一覧へ」と、プロジェクトの一覧(選ぶと、今の画面と同じ種類の画面をそのプロジェクトで開く)。
 */
@Composable
fun ProjectSelectorDropdown(
    currentName: String?,
    projects: List<ApiProject>,
    onProjectSelected: (String) -> Unit,
    onOverview: () -> Unit,
    dropdownExpanded: Boolean,
    onDropdownExpandedChange: (Boolean) -> Unit
) {
    Box(modifier = Modifier.padding(16.dp)) {
        TextButton(
            onClick = { onDropdownExpandedChange(!dropdownExpanded) }
        ) {
            Text(
                text = currentName ?: "プロジェクトを選ぶ",
                style = MaterialTheme.typography.bodyMedium
            )
        }
        DropdownMenu(
            expanded = dropdownExpanded,
            onDismissRequest = { onDropdownExpandedChange(false) }
        ) {
            DropdownMenuItem(
                text = { Text("プロジェクト一覧へ") },
                onClick = {
                    onOverview()
                    onDropdownExpandedChange(false)
                }
            )
            projects.forEach { project ->
                DropdownMenuItem(
                    text = { Text(project.name) },
                    onClick = {
                        onProjectSelected(project.projectId)
                        onDropdownExpandedChange(false)
                    }
                )
            }
            // 未分類(プロジェクトに属さない既存のデータ)。プロジェクトが無くても選べる。
            DropdownMenuItem(
                text = { Text(UNASSIGNED_LABEL) },
                onClick = {
                    onProjectSelected(UNASSIGNED_PROJECT_ID)
                    onDropdownExpandedChange(false)
                }
            )
        }
    }
}

/** プロジェクトの項目へのリンクの並び。[current] と同じ項目は選択中にする。承認には件数のバッジを添える。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProjectLinks(items: List<NavItem>, approvalsBadge: String?, current: Route, onNavigate: (Route) -> Unit) {
    if (items.isEmpty()) return
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items.forEach { item ->
            val badge = approvalsBadge.takeIf { item.dest == NavDestination.Approvals }
            FilterChip(
                selected = current.nav == item.dest && current.projectIdOrNull == item.target.projectIdOrNull,
                onClick = { onNavigate(item.target) },
                label = { Text(if (badge != null) "${item.dest.label} $badge" else item.dest.label) },
            )
        }
    }
}

/*
 * Phase 1 Workspace Shell の部品(提案書 §1 §5)。サイズは WorkspaceShellRules の定数に従う。
 * Inspector・Bottom・Status の中身は概要の表示だけで、編集・ログの結線は Phase 2 以降。
 */

/** Title Bar (高さ44px): 検索・コマンド・ペイン切替・操作主体。 */
@Composable
internal fun ShellTitleBar(
    me: ApiMe?,
    actingAs: ActingIdentity?,
    onActingAsChange: (ActingIdentity?) -> Unit,
    onSearch: () -> Unit,
    onCommand: () -> Unit,
    onToggleExplorer: () -> Unit,
    onToggleInspector: () -> Unit,
    onToggleBottom: () -> Unit,
) {
    var identityExpanded by remember { mutableStateOf(false) }
    val options = remember(me) { actingAsOptions(me, emptyList()) }
    Row(
        modifier = Modifier.fillMaxWidth().height(TITLE_BAR_HEIGHT_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onToggleExplorer) { Text("左欄") }
        Text("Kivra", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 4.dp))
        TextButton(onClick = onSearch) { Text("検索") }
        TextButton(onClick = onCommand) { Text("コマンド") }
        TextButton(onClick = onToggleInspector) { Text("右欄") }
        TextButton(onClick = onToggleBottom) { Text("下欄") }
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            TextButton(onClick = { identityExpanded = !identityExpanded }) {
                Text("Acting as ${actingAs?.label ?: "Operator"}")
            }
            DropdownMenu(expanded = identityExpanded, onDismissRequest = { identityExpanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.label) },
                        onClick = {
                            onActingAsChange(if (option.kind == ActingKind.OPERATOR) null else option)
                            identityExpanded = false
                        },
                    )
                }
                // Root の選択は運用者に限定(提案書 §5)。権限の判定は Operator のままで、表示だけが変わる。
                if (!canActAsRoot(me)) {
                    DropdownMenuItem(
                        text = { Text("Root は運用者のみ (表示のみ)") },
                        onClick = { identityExpanded = false },
                    )
                }
            }
        }
    }
    HorizontalDivider()
}

/** Activity Bar (幅48px): 機能切替。 */
@Composable
internal fun ShellActivityBar(activity: ShellActivity, onSelect: (ShellActivity) -> Unit) {
    Column(modifier = Modifier.width(ACTIVITY_BAR_WIDTH_DP.dp).padding(vertical = 8.dp)) {
        ShellActivity.entries.forEach { item ->
            TextButton(onClick = { onSelect(item) }) {
                Text(
                    text = shortActivityLabel(item),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item == activity) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    VerticalDivider()
}

/** Activity Bar の短い表示(幅48px に収める)。 */
internal fun shortActivityLabel(item: ShellActivity): String = when (item) {
    ShellActivity.EXPLORER -> "Ex"
    ShellActivity.GRAPH -> "Gr"
    ShellActivity.APPROVALS -> "Ap"
    ShellActivity.PERMISSIONS -> "Pm"
    ShellActivity.EXECUTIONS -> "Rn"
    ShellActivity.SETTINGS -> "St"
}

/** Workspace のタブ(開いた Route の履歴)。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShellTabsRow(tabs: WorkspaceTabs, onSelect: (String) -> Unit, onClose: (String) -> Unit) {
    if (tabs.open.isEmpty()) return
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        tabs.open.forEach { hash ->
            val title = documentTitleOf(parseRoute(hash)).removePrefix("Kivra — ").take(20)
            FilterChip(
                selected = tabs.selected == hash,
                onClick = { onSelect(hash) },
                label = { Text(title) },
            )
            TextButton(onClick = { onClose(hash) }) { Text("×") }
        }
    }
    HorizontalDivider()
}

/** Inspector (幅320px): 選択対象の概要。編集は Phase 2 以降で、ここでは表示だけ。 */
@Composable
internal fun ShellInspectorPanel(
    route: Route,
    actingAsLabel: String,
    connection: String,
    pendingApprovals: Int?,
) {
    VerticalDivider()
    Column(
        modifier = Modifier.width(INSPECTOR_WIDTH_DP.dp).fillMaxHeight()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Inspector", style = MaterialTheme.typography.titleMedium)
        Text(inspectorTargetText(route), style = MaterialTheme.typography.bodyMedium)
        ShellInspectorEntity(route)
        Text(
            "Acting as $actingAsLabel (表示のみ。権限は Operator のまま)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(connection, style = MaterialTheme.typography.bodySmall)
        pendingApprovals?.let { Text("承認待ち: $it 件", style = MaterialTheme.typography.bodySmall) }
        Text(
            "権限の割当・継承の表示は Phase 4 で接続。失効の影響範囲もここに出す。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Inspector のエンティティ表示(Route の対象を API で読む。読めなければ LoadedView が文言を出す)。 */
@Composable
private fun ShellInspectorEntity(route: Route) {
    when (route) {
        is Route.ActivityDetail -> {
            val state = rememberLoad(route.activityId) { ApiClient.getHierarchyActivity(route.activityId) }
            LoadedView(state) { a ->
                DetailRow("名前", a.name)
                DetailRow("種別", a.type)
                DetailRow("状態", a.status)
                DetailRow("Revision", a.revision.toString())
                DetailRow("親", a.parentId ?: "—")
                DetailRow("Bind", "${a.domainBinds.size + a.scopedBinds.size} 件")
            }
        }
        is Route.HierarchyOrderDetail -> {
            val state = rememberLoad(route.orderId) { ApiClient.getHierarchyOrder(route.orderId) }
            LoadedView(state) { o ->
                DetailRow("要求", o.title)
                DetailRow("状態", o.status)
                DetailRow("Revision", o.revision.toString())
                DetailRow("親 Order", o.parentId ?: "—")
                DetailRow("Bind", "${o.domainBinds.size + o.scopedBinds.size} 件")
            }
        }
        is Route.HierarchyTaskDetail -> {
            val state = rememberLoad(route.taskId) { ApiClient.getHierarchyTask(route.taskId) }
            LoadedView(state) { t ->
                DetailRow("指示", t.title)
                DetailRow("状態", t.status)
                DetailRow("親 Task", t.parentId ?: "—")
                DetailRow("実行権限", "${t.execPerms.size} 件")
            }
        }
        else -> Unit
    }
}

/** Inspector の対象の 1 行(Route から決まる)。 */
internal fun inspectorTargetText(route: Route): String = when (route) {
    is Route.ActivityDetail -> "Activity ${route.activityId}"
    is Route.HierarchyOrderDetail -> "Order ${route.orderId} (Activity ${route.activityId})"
    is Route.HierarchyTaskDetail -> "Task ${route.taskId} (Order ${route.orderId})"
    is Route.HierarchyModificationDetail -> "Modification ${route.requestId}"
    is Route.RunDetail -> "Run ${route.runId}"
    is Route.GoalDetail -> "Goal ${route.taskId}"
    is Route.OrderDetail -> "order ${route.orderId}"
    is Route.OperationDetail -> "Operation ${route.operationId}"
    is Route.ProjectPage -> "${route.projectId} / ${route.dest.label}"
    is Route.Page -> route.dest.label
    else -> "選択なし"
}

/** Bottom Panel: ログ・Message・Terminal は Phase 3/5 で接続。 */
@Composable
internal fun ShellBottomPanel(connection: String, lastRefreshText: String) {
    HorizontalDivider()
    Column(modifier = Modifier.fillMaxWidth().height(120.dp).verticalScroll(rememberScrollState()).padding(12.dp)) {
        Text("Bottom Panel (表示のみ)", style = MaterialTheme.typography.titleSmall)
        Text("$connection · $lastRefreshText", style = MaterialTheme.typography.bodySmall)
        Text(
            "ログ・Message・Terminal の結線は Phase 3/5。直接入力は別途介入権限が必要。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Status Bar (高さ24px): 稼働状態・予算・通知。 */
@Composable
internal fun ShellStatusBar(
    connection: String,
    pendingApprovals: Int?,
    budgetVisible: Boolean,
    lastRefreshText: String,
    actingAsLabel: String,
) {
    HorizontalDivider()
    Row(
        modifier = Modifier.fillMaxWidth().height(STATUS_BAR_HEIGHT_DP.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(connection, style = MaterialTheme.typography.labelSmall)
        pendingApprovals?.let { Text("承認待ち $it 件", style = MaterialTheme.typography.labelSmall) }
        if (budgetVisible) Text("予算: 取得済み", style = MaterialTheme.typography.labelSmall)
        Text(lastRefreshText, style = MaterialTheme.typography.labelSmall)
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            Text("Acting as $actingAsLabel", style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** コマンドパレットの 1 項目。実行後の後始末(閉じる等)は呼び出し側が [run] に入れる。 */
internal data class ShellCommandAction(val label: String, val hint: String, val run: () -> Unit)

/** コマンドパレット (Ctrl+K)。入力で絞り込み、選ぶと実行する。 */
@Composable
private fun ShellCommandPalette(onDismiss: () -> Unit, commands: List<ShellCommandAction>) {
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val shown = if (q.isEmpty()) commands else commands.filter { it.label.contains(q) || it.hint.contains(q, ignoreCase = true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
        title = { Text("コマンド") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("コマンドを絞り込む") },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (shown.isEmpty()) Text("該当なし", style = MaterialTheme.typography.bodySmall)
                shown.forEach { command ->
                    Column(
                        modifier = Modifier.fillMaxWidth().clickable { command.run() }.padding(vertical = 8.dp),
                    ) {
                        Text(command.label, style = MaterialTheme.typography.bodyMedium)
                        if (command.hint.isNotEmpty()) {
                            Text(
                                command.hint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider()
                }
            }
        },
    )
}
