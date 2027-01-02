package net.kigawa.kivra.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiOperationContext
import net.kigawa.kivra.ui.api.ApiOperationUserActivity
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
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
 * 操作主体 (Identity Selector、docs/design/21 §2.1 / docs/design/23)。既定は Operator。
 * Plan の本人操作は、選択中の主体と対象の Activity が一致するときだけ出せる ([actingMatches])。
 */
val LocalActingIdentity = compositionLocalOf { ActingIdentity(ActingKind.OPERATOR, "operator", "Operator") }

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
    var meLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val read = try {
            ApiClient.getMe()
        } catch (e: Exception) {
            null
        }
        me = read
        permissions = read?.let { CallerPermissions.of(it) } ?: CallerPermissions.UNKNOWN
        meLoaded = true
    }

    // 読み直しの合図。手動の「更新」と定期更新で増える。表示中の画面は [LocalRefreshCount] をキーにして読み直す。
    var refreshCount by remember { mutableStateOf(0) }
    // 手動の「更新」の時刻(ヘッダーの「最終更新」。旧 UI の refresh-all-at と同じく、手動の更新だけで変える)。
    var lastManualRefreshAt by remember { mutableStateOf<Long?>(null) }
    // 最後に読み直しを始めた時刻。定期更新の間隔の基準(手動も含む)。
    var lastAttemptAt by remember { mutableStateOf(0L) }
    var selfDev by remember { mutableStateOf(SelfDevAvailability.LOADING) }
    var autopilot by remember { mutableStateOf(AutopilotAvailability.LOADING) }
    // Hierarchy 変更通知 (SSE)。受けたら画面を読み直す。接続状態は Bottom Panel に出す。
    var realtimeStatus by remember { mutableStateOf("unsupported") }
    var health by remember { mutableStateOf(HealthState()) }
    // ナビの出し分け(旧 UI の予算の節・承認の節の表示条件)。予算は読めたときだけ、承認は件数が読めたときだけ。
    var budgetVisible by remember { mutableStateOf(false) }
    var pendingApprovals by remember { mutableStateOf<Int?>(null) }

    val refresh: () -> Unit = {
        refreshCount += 1
        lastAttemptAt = nowMillis().toLong()
    }
    LaunchedEffect(Unit) {
        connectHierarchyEvents(
            onRefresh = {
                // 非表示・送信中・セッション切れのときは読み直さない (既存の shouldAutoRefresh と同じ条件)。
                if (!isDocumentHidden() && !ApiSession.expired && ApiSession.holds == 0) refresh()
            },
            onStatus = { realtimeStatus = it },
        )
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

    // 操作コンテキスト (V87)。既定は通常モードで、サーバーが対応付けた User Activity だけを候補にする。
    // 選択はメモリのみ。特権モードはサーバー発行の短期トークンを持つ間だけ有効で、終了・期限切れ・ログアウトで戻す。
    var subjectActivities by remember { mutableStateOf<List<ApiOperationUserActivity>>(emptyList()) }
    var subjectLoaded by remember { mutableStateOf(false) }
    var subjectError by remember { mutableStateOf<String?>(null) }
    var operationMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(me, meLoaded, ApiSession.expired, refreshCount, ApiOperationContext.isPrivileged) {
        if (!meLoaded) return@LaunchedEffect
        if (me == null || ApiSession.expired) {
            subjectActivities = emptyList()
            subjectLoaded = true
            subjectError = null
            if (ApiSession.expired) ApiOperationContext.resetOnSessionLost()
            return@LaunchedEffect
        }
        val loaded = try {
            ApiClient.getOperationUserActivities()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            subjectError = loadErrorMessage(e)
            subjectActivities = emptyList()
            subjectLoaded = true
            return@LaunchedEffect
        }
        subjectActivities = loaded
        subjectError = null
        val current = ApiOperationContext.selectedActivityId
        val chosen = loaded.firstOrNull { it.id == current } ?: loaded.firstOrNull()
        if (chosen?.id != current || chosen?.name != ApiOperationContext.selectedActivityName) {
            ApiOperationContext.selectActivity(chosen?.id, chosen?.name)
            refreshCount += 1
        }
        if (chosen == null) ApiOperationContext.selectActivity(null, null)
        subjectLoaded = true
    }
    val actingOptions = remember(subjectActivities) { selectableSubjectOptions(subjectActivities) }
    val privileged = ApiOperationContext.isPrivileged
    val acting = subjectOfOperationContext(
        privileged = privileged,
        selectedId = ApiOperationContext.selectedActivityId,
        selectedName = ApiOperationContext.selectedActivityName,
    )

    // 読み直しの度に、自己開発の有無・自律運転の有無と接続を読む(旧 UI の refreshStatus・refreshAutopilot と checkHealth)。
    // 自動化の項目を出すかだけに使う。自律運転の画面は自分で読む。
    // 操作コンテキスト (User Activity / 特権) が決まる前に scope 対象の API を呼ばない (通常モードで 403 acting_required になる)。
    LaunchedEffect(refreshCount, meLoaded, subjectLoaded, privileged, ApiOperationContext.selectedActivityId) {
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
        if (!meLoaded || !subjectLoaded) return@LaunchedEffect
        val operationReady = ApiOperationContext.isPrivileged || ApiOperationContext.selectedActivityId != null
        if (operationReady) {
            selfDev = try {
                selfDevAvailabilityOf(ApiClient.getSelfDevStatus().enabled)
            } catch (e: Exception) {
                SelfDevAvailability.UNKNOWN
            }
            val autopilotNow = if (ApiOperationContext.isPrivileged) {
                try {
                    autopilotAvailabilityOf(ApiClient.getAutopilot().enabled)
                } catch (e: Exception) {
                    AutopilotAvailability.HIDDEN
                }
            } else {
                // 自律運転の全体状態・操作は通常モードの範囲外 (サーバも拒否する)。通常モードでは呼ばない。
                AutopilotAvailability.HIDDEN
            }
            autopilot = autopilotNow
            // 承認待ちの件数。改変の承認キュー (Activities 画面と同じ源) から数える。読めないときは null で出さない。
            pendingApprovals = try {
                ApiClient.getHierarchyModifications().count { it.status == "REQUESTED" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            budgetVisible = try {
                loadBudgetOrHidden() != null
            } catch (e: Exception) {
                false
            }
        } else {
            selfDev = SelfDevAvailability.UNKNOWN
            autopilot = AutopilotAvailability.HIDDEN
            pendingApprovals = null
            budgetVisible = false
        }
        val ok = ApiClient.checkHealth()
        health = health.after(ok, nowMillis().toLong())
    }

    // 特権モードの期限。サーバーも検査するが、画面も期限で通常モードへ戻して読み直す。
    LaunchedEffect(privileged, ApiOperationContext.privilegedDeadlineMillis) {
        if (!privileged) return@LaunchedEffect
        val deadline = ApiOperationContext.privilegedDeadlineMillis ?: return@LaunchedEffect
        while (ApiOperationContext.isPrivileged) {
            val remaining = deadline - nowMillis().toLong()
            if (remaining <= 0) {
                runCatching { ApiClient.stopPrivilegedMode() }
                ApiOperationContext.leavePrivileged()
                operationMessage = "特権モードの期限が切れました。通常モードに戻りました。"
                // 画面の読み直しはモード切替を監視する contextEpoch 側で行う。ここで refreshCount を
                // 進めると、作り直し前の旧画面が通常モードで範囲外の詳細を読み直して 403 になる。
                break
            }
            delay(remaining.coerceAtMost(1_000L))
        }
    }

    val startPrivileged: () -> Unit = {
        if (!ApiOperationContext.isPrivileged) {
            scope.launch {
                operationMessage = null
                try {
                    ApiClient.startPrivilegedMode()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    operationMessage = "特権モードを開始できませんでした: ${loadErrorMessage(e)}"
                }
            }
        }
    }
    val stopPrivileged: () -> Unit = {
        scope.launch {
            operationMessage = null
            try {
                ApiClient.stopPrivilegedMode()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ApiOperationContext.leavePrivileged()
                operationMessage = "特権モードを終了しました（サーバー応答: ${loadErrorMessage(e)}）。"
            } finally {
                ApiOperationContext.leavePrivileged()
            }
        }
    }

    CompositionLocalProvider(
        LocalCallerPermissions provides permissions,
        LocalRefreshCount provides refreshCount,
        LocalRequestRefresh provides refresh,
        LocalSelfDevAvailability provides selfDev,
        LocalAutopilotAvailability provides autopilot,
        LocalActingIdentity provides acting,
    ) {
        KivraAppContent(
            acting = acting,
            actingOptions = actingOptions,
            onActingChange = { next ->
                if (next.kind == ActingKind.ACTIVITY) {
                    ApiOperationContext.selectActivity(next.id, next.label)
                    operationMessage = null
                    refreshCount += 1
                }
            },
            canStartPrivileged = canStartPrivilegedMode(me),
            onStartPrivileged = startPrivileged,
            onStopPrivileged = stopPrivileged,
            contextLoaded = meLoaded && subjectLoaded,
            subjectLoaded = subjectLoaded,
            subjectEmpty = subjectLoaded && subjectActivities.isEmpty() && subjectError == null,
            subjectError = subjectError,
            operationMessage = operationMessage,
            connection = connectionLabel(health, clockText),
            lastRefreshText = lastManualRefreshAt?.let { "最終更新: ${clockText(it)}" } ?: "最終更新: 未更新",
            onRefresh = onManualRefresh,
            autopilot = autopilot,
            roleHeader = roleHeaderOf(me),
            pendingApprovals = pendingApprovals,
            budgetVisible = budgetVisible,
            realtimeStatus = realtimeStatusLabel(realtimeStatus),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KivraAppContent(
    connection: String,
    lastRefreshText: String,
    onRefresh: () -> Unit,
    autopilot: AutopilotAvailability,
    roleHeader: RoleHeader?,
    pendingApprovals: Int?,
    budgetVisible: Boolean,
    realtimeStatus: String,
    acting: ActingIdentity,
    actingOptions: List<ActingIdentity>,
    onActingChange: (ActingIdentity) -> Unit,
    canStartPrivileged: Boolean,
    onStartPrivileged: () -> Unit,
    onStopPrivileged: () -> Unit,
    contextLoaded: Boolean,
    subjectLoaded: Boolean,
    subjectEmpty: Boolean,
    subjectError: String?,
    operationMessage: String?,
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
    // 操作コンテキストが決まる前は呼ばない (通常モードで 403 acting_required になる)。主体が空の通常モードでは一覧も空。
    var projects by remember { mutableStateOf<List<ApiProject>>(emptyList()) }
    var projectsError by remember { mutableStateOf<String?>(null) }
    var projectsReady by remember { mutableStateOf(false) }
    var projectsReload by remember { mutableStateOf(0) }
    LaunchedEffect(projectsReload, contextLoaded, acting) {
        if (!contextLoaded) return@LaunchedEffect
        if (!ApiOperationContext.isPrivileged && ApiOperationContext.selectedActivityId == null) {
            projects = emptyList()
            projectsError = null
            projectsReady = true
            return@LaunchedEffect
        }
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
    // 旧い一覧の URL(`#/orders` など)は、プロジェクトが決まったらプロジェクトの配下へ置き換える(履歴には残さない)。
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
        projectLinksFor(id).filter {
            perms.navVisible(it.dest) &&
                navVisibleForAutopilot(it.dest, autopilot) &&
                navVisibleForSections(it.dest, autopilot, budgetVisible, pendingApprovals)
        }
    }
    var dropdownExpanded by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var commandPaletteOpen by remember { mutableStateOf(false) }
    // スマートフォン/タブレットの全画面ナビと Inspector シート (docs/design/19 §9)。
    var mobileNavOpen by remember { mutableStateOf(false) }
    var mobileInspectorOpen by remember { mutableStateOf(false) }
    // 操作コンテキスト (User Activity / 特権) の切替世代。画面のローカル状態を捨てて読み直すために使う。
    var contextEpoch by remember { mutableStateOf(0) }
    // パンくず・タブに出す Activity / Order / Task / Plan の名前。ID をそのまま画面に出さないため、
    // 表示中のルートが指す実体の名前だけを読み足す。操作コンテキストが変わったら捨てる。
    val entityNames = remember(contextEpoch) { mutableStateMapOf<String, String>() }
    val refreshKey = LocalRefreshCount.current
    LaunchedEffect(route, contextEpoch, refreshKey, contextLoaded) {
        if (!contextLoaded) return@LaunchedEffect
        suspend fun loadName(id: String, block: suspend () -> String) {
            if (id in entityNames) return
            try {
                entityNames[id] = block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 名前が読めなくても画面は種別名で表示を続ける。
            }
        }
        when (val r = route) {
            is Route.ActivityDetail -> loadName(r.activityId) { ApiClient.getHierarchyActivity(r.activityId).name }
            is Route.HierarchyOrderDetail -> {
                loadName(r.activityId) { ApiClient.getHierarchyActivity(r.activityId).name }
                loadName(r.orderId) { ApiClient.getHierarchyOrder(r.orderId).title }
            }
            is Route.HierarchyTaskDetail -> {
                loadName(r.activityId) { ApiClient.getHierarchyActivity(r.activityId).name }
                loadName(r.orderId) { ApiClient.getHierarchyOrder(r.orderId).title }
                loadName(r.taskId) { ApiClient.getHierarchyTask(r.taskId).title }
            }
            is Route.HierarchyRunDetail -> {
                loadName(r.activityId) { ApiClient.getHierarchyActivity(r.activityId).name }
                loadName(r.orderId) { ApiClient.getHierarchyOrder(r.orderId).title }
                loadName(r.taskId) { ApiClient.getHierarchyTask(r.taskId).title }
            }
            is Route.PlanDetail -> loadName(r.planId) { ApiClient.getPlan(r.planId).name }
            is Route.PlanRevision -> loadName(r.planId) { ApiClient.getPlan(r.planId).name }
            else -> Unit
        }
    }
    // 特権の開始・終了はコルーチンでサーバーとやり取りする。終了 API がトークンを失効させた後に
    // 旧トークン付きの読み直しが飛ばないよう、モードが実際に切り替わってから画面を作り直す。
    val privilegedNow = ApiOperationContext.isPrivileged
    var previousPrivileged by remember { mutableStateOf(privilegedNow) }
    val latestRouteForContext by rememberUpdatedState(route)
    LaunchedEffect(privilegedNow) {
        if (previousPrivileged != privilegedNow) {
            previousPrivileged = privilegedNow
            contextEpoch += 1
            val safe = safeRouteOnContextChange(latestRouteForContext)
            if (safe != latestRouteForContext) navigate(safe)
        }
    }
    LaunchedEffect(route) {
        mobileNavOpen = false
        mobileInspectorOpen = false
    }
    // Workspace Shell の開閉状態とタブ (docs/design/19 §4.1 / §7 Phase 7)。端末に保存する。
    var shellLayout by remember { mutableStateOf(decodeShellLayout(loadShellLayout())) }
    val updateShellLayout: (ShellLayout) -> Unit = { next ->
        shellLayout = next
        saveShellLayout(encodeShellLayout(next))
    }
    val toggleInspector: () -> Unit = { updateShellLayout(shellLayout.toggleInspector()) }
    val toggleExplorer: () -> Unit = { updateShellLayout(shellLayout.toggleExplorer()) }
    val toggleBottom: () -> Unit = { updateShellLayout(shellLayout.toggleBottom()) }
    val latestShellLayout by rememberUpdatedState(shellLayout)
    var workspaceTabs by remember { mutableStateOf(decodeWorkspaceTabs(loadWorkspaceTabs())) }
    LaunchedEffect(route) {
        val next = workspaceTabs.openTab(route.toHash())
        if (next != workspaceTabs) {
            workspaceTabs = next
            saveWorkspaceTabs(encodeWorkspaceTabs(next))
        }
    }
    LaunchedEffect(Unit) {
        addModifiedKeyListener { key ->
            when (shellShortcutOf(key)) {
                ShellShortcut.SEARCH -> searchOpen = true
                ShellShortcut.COMMAND -> commandPaletteOpen = true
                ShellShortcut.TOGGLE_EXPLORER -> updateShellLayout(latestShellLayout.toggleExplorer())
                ShellShortcut.TOGGLE_BOTTOM -> updateShellLayout(latestShellLayout.toggleBottom())
                else -> Unit
            }
        }
    }
    val onCommand: (PaletteCommand) -> Unit = { command ->
        when (command) {
            PaletteCommand.OPEN_ACTIVITIES -> navigate(Route.Page(NavDestination.Activities))
            PaletteCommand.OPEN_PLANS -> navigate(Route.Page(NavDestination.Plans))
            PaletteCommand.NEW_PLAN -> navigate(Route.PlanNew)
            PaletteCommand.OPEN_MESSAGES -> navigate(Route.Page(NavDestination.Messages))
            PaletteCommand.OPEN_SEARCH -> searchOpen = true
            PaletteCommand.TOGGLE_EXPLORER -> toggleExplorer()
            PaletteCommand.TOGGLE_INSPECTOR -> toggleInspector()
            PaletteCommand.TOGGLE_BOTTOM -> toggleBottom()
            PaletteCommand.REFRESH -> onRefresh()
        }
    }

    // サイドナビの節。権限と自律運転・API の結果で隠す項目を外し、残りが無い節は出さない。
    val navSections = sidebarSections(route).map { section ->
        section.copy(items = section.items.filter {
            perms.navVisible(it.dest) &&
                navVisibleForAutopilot(it.dest, autopilot) &&
                navVisibleForSections(it.dest, autopilot, budgetVisible, pendingApprovals)
        })
    }.filter { it.items.isNotEmpty() }

    CompositionLocalProvider(LocalProjects provides projects) {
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
                CommandPaletteDialog(
                    onCommand = onCommand,
                    onDismiss = { commandPaletteOpen = false },
                )
            }
            Surface(modifier = Modifier.fillMaxSize()) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val widthDp = maxWidth.value
                val pane = paneLayoutFor(widthDp)
                val phone = pane == PaneLayout.SINGLE
                val inspector = inspectorOf(route, nameOf)
                val showInspector = showsInspectorPane(shellLayout, widthDp) && inspector != null
                val showPermanentExplorer = showsPermanentExplorer(shellLayout, widthDp)
                // 1 ペイン (スマホ) は全画面の選択画面、2/3 ペインは常設サイドバー (docs/design/19 §9)。
                Box(modifier = Modifier.fillMaxSize()) {
                Row(modifier = Modifier.fillMaxSize()) {
                    if (showPermanentExplorer) {
                    PermanentDrawerSheet(modifier = Modifier.width(200.dp)) {
                        SidebarNavContent(
                            navSections = navSections,
                            route = route,
                            showActivityTree = route.nav == NavDestination.Activities &&
                                contextLoaded && (ApiOperationContext.isPrivileged || !subjectEmpty),
                            selectedActivityId = activityContextIdOf(route),
                            onNavigate = navigate,
                        )
                    }
                    // Row の中の縦の区切り。HorizontalDivider は幅を残り全部取るので、後ろの weight の本文が幅 0 になっていた。
                    VerticalDivider()
                    }

                    // Main content area。ソフトキーボード表示時は IME の分だけ余白を確保する (docs/design/19 §9)。
                    Column(modifier = Modifier.weight(1f).imePadding()) {
                        // セッションが切れた時の案内。入力中の内容は残る(再読み込みするまで送信しない)。
                        if (ApiSession.expired) SessionBanner()
                        // 特権モード中は常に目立つ警告と終了ボタンを出す (スマホ・PC 共通)。
                        if (ApiOperationContext.isPrivileged) PrivilegedBanner(
                            onStop = { onStopPrivileged() },
                        )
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
                                crumbs = r.breadcrumbsWithNames(labelOf, entityNames::get),
                                onNavigate = navigate,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        // ヘッダーの 2 段目: 主要操作だけを並べる。役割・接続・最終更新・ペインの開閉は
                        // PC は「表示」メニュー、スマホはメニュー/詳細へ寄せ、ヘッダーを短く保つ。
                        FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.End,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            if (phone) {
                                OutlinedButton(
                                    onClick = { mobileNavOpen = true },
                                    modifier = Modifier.heightIn(min = TOUCH_TARGET_MIN_DP.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                ) { Text("メニュー") }
                                parentRouteOf(route)?.let { parent ->
                                    TextButton(
                                        onClick = { navigate(parent) },
                                        modifier = Modifier.heightIn(min = TOUCH_TARGET_MIN_DP.dp),
                                    ) { Text("← 戻る") }
                                }
                            }
                            // 今いるプロジェクトの切替(絞り込みではない)。全体の画面では「プロジェクトを選ぶ」。
                            // スマートフォンではヘッダーを短く保つため出さない (Project へは Activity の Project 節から開く)。
                            if (!phone) {
                                ProjectSelectorDropdown(
                                    currentName = projectId?.let { labelOf(it) },
                                    projects = projects,
                                    onProjectSelected = { id -> navigate(route.inProjectContext(id)) },
                                    onOverview = { navigate(Route.Page(NavDestination.Projects)) },
                                    dropdownExpanded = dropdownExpanded,
                                    onDropdownExpandedChange = { dropdownExpanded = it }
                                )
                            }
                            projectsError?.let { message ->
                                Text(
                                    text = "プロジェクト一覧: $message",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 8.dp)
                                )
                                TextButton(onClick = { projectsReload += 1 }) { Text("再試行") }
                            }

                            TextButton(
                                onClick = { searchOpen = true },
                                modifier = if (phone) Modifier.heightIn(min = TOUCH_TARGET_MIN_DP.dp) else Modifier,
                            ) { Text("検索") }

                            // 改変の承認待ちの件数(1 件以上のとき)。承認キューは Activities 画面にある。
                            headerApprovalsText(pendingApprovals)?.let { text ->
                                TextButton(onClick = { navigate(Route.Page(NavDestination.Activities)) }) { Text(text) }
                            }
                            // 操作主体 (通常モード) の切替。特権モードの開始もこのメニューにまとめ、
                            // 通常モードのヘッダーに管理操作のボタンを並べない (特権中は上のバナーで明示する)。
                            if (!ApiOperationContext.isPrivileged) {
                                var actingMenu by remember { mutableStateOf(false) }
                                Box {
                                    OutlinedButton(
                                        onClick = { actingMenu = true },
                                        enabled = actingOptions.isNotEmpty(),
                                        modifier = if (phone) Modifier.heightIn(min = TOUCH_TARGET_MIN_DP.dp) else Modifier,
                                        contentPadding = if (phone) PaddingValues(horizontal = 12.dp, vertical = 8.dp) else ButtonDefaults.ContentPadding,
                                    ) {
                                        Text("操作: " + acting.label.take(18))
                                    }
                                    DropdownMenu(expanded = actingMenu, onDismissRequest = { actingMenu = false }) {
                                        DropdownMenuItem(
                                            text = { Text("通常モードの操作主体") },
                                            enabled = false,
                                            onClick = {},
                                        )
                                        actingOptions.forEach { option ->
                                            DropdownMenuItem(
                                                text = { Text(option.label) },
                                                onClick = {
                                                    actingMenu = false
                                                    onActingChange(option)
                                                    contextEpoch += 1
                                                    val safe = safeRouteOnContextChange(route)
                                                    if (safe != route) navigate(safe)
                                                },
                                            )
                                        }
                                        if (canStartPrivileged) {
                                            HorizontalDivider()
                                            DropdownMenuItem(
                                                text = { Text("特権モードを開始（全操作）") },
                                                onClick = {
                                                    actingMenu = false
                                                    onStartPrivileged()
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                            OutlinedButton(
                                onClick = onRefresh,
                                modifier = if (phone) Modifier.heightIn(min = TOUCH_TARGET_MIN_DP.dp) else Modifier,
                                contentPadding = if (phone) PaddingValues(horizontal = 12.dp, vertical = 8.dp) else ButtonDefaults.ContentPadding,
                            ) { Text("更新") }
                            if (phone) {
                                if (inspector != null) {
                                    TextButton(
                                        onClick = { mobileInspectorOpen = true },
                                        modifier = Modifier.heightIn(min = TOUCH_TARGET_MIN_DP.dp),
                                    ) { Text("詳細") }
                                }
                            } else {
                                var viewMenu by remember { mutableStateOf(false) }
                                Box {
                                    OutlinedButton(onClick = { viewMenu = true }) { Text("表示") }
                                    DropdownMenu(expanded = viewMenu, onDismissRequest = { viewMenu = false }) {
                                        DropdownMenuItem(
                                            text = { Text(if (shellLayout.explorerVisible) "サイドバーを隠す" else "サイドバーを表示") },
                                            onClick = { viewMenu = false; toggleExplorer() },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(if (shellLayout.inspectorVisible) "詳細情報を隠す" else "詳細情報を表示") },
                                            onClick = { viewMenu = false; toggleInspector() },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(if (shellLayout.bottomVisible) "状態パネルを隠す" else "状態パネルを表示") },
                                            onClick = { viewMenu = false; toggleBottom() },
                                        )
                                        HorizontalDivider()
                                        roleHeader?.let { role ->
                                            DropdownMenuItem(
                                                text = { Text(role.roleText + (role.note?.let { " — $it" } ?: "")) },
                                                enabled = false,
                                                onClick = {},
                                            )
                                        }
                                        DropdownMenuItem(text = { Text(connection) }, enabled = false, onClick = {})
                                        DropdownMenuItem(text = { Text(lastRefreshText) }, enabled = false, onClick = {})
                                    }
                                }
                            }
                            if (subjectEmpty) {
                                Text(
                                    text = "操作できる User Activity がありません。管理者に対応付けを依頼してください。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                )
                            }
                            subjectError?.let { message ->
                                Text(
                                    text = "操作主体: $message",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                )
                            }
                            operationMessage?.let { message ->
                                Text(
                                    text = message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                )
                            }
                        }
                        // タブ列は PC/タブレットだけ。スマホは 1 画面ずつ遷移し、パンくずと「戻る」で移動する。
                        if (!phone) {
                            WorkspaceTabBar(
                                tabs = workspaceTabs,
                                entityName = { id -> entityNames[id] },
                                onSelect = { hash -> navigate(parseRoute(hash)) },
                                onClose = { hash ->
                                    val next = workspaceTabs.closeTab(hash)
                                    workspaceTabs = next
                                    saveWorkspaceTabs(encodeWorkspaceTabs(next))
                                    if (hash == route.toHash()) {
                                        navigate(next.selected?.let { parseRoute(it) } ?: Route.Page(NavDestination.Home))
                                    }
                                },
                            )
                        }
                        HorizontalDivider()

                        // プロジェクト配下の画面へのリンク列。退役した画面 (order / 承認) は出さない。
                        if (projectId != null) {
                            ProjectLinks(visibleLinks(projectId), approvalsBadgeText(pendingApprovals), route, navigate)
                        }

                        // Main content。操作コンテキスト (選択する User Activity) を読み終えるまでデータ画面を出さない
                        // (主体なしの状態で /api を叩いて 403 にしない)。主体が無ければ権限エラーの空状態を出し、
                        // 特権モード中は User Activity の対応付けが無くても管理操作の画面を出す。
                        val privilegedActiveMain = ApiOperationContext.isPrivileged
                        when {
                            !contextLoaded && !privilegedActiveMain -> Column(modifier = Modifier.padding(16.dp)) {
                                SelectableText(
                                    "操作主体を読み込んでいます…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            !privilegedActiveMain && (subjectEmpty || subjectError != null) -> Column(modifier = Modifier.padding(16.dp)) {
                                SelectableText(
                                    "操作できません",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                SelectableText(
                                    if (subjectEmpty) {
                                        "操作できる User Activity がありません。管理者に認証ユーザーとの対応付けを依頼してください。"
                                    } else {
                                        "操作主体を読み込めませんでした: ${subjectError ?: "unknown"}"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(onClick = onRefresh) { Text("再試行") }
                            }
                            else -> key(contextEpoch) { when (val r = route) {
                            is Route.Page -> when (r.dest) {
                                NavDestination.Home -> HomeScreen(projects, projectsError) { navigate(it) }
                                NavDestination.Projects -> ProjectsScreen(
                                    notice = null,
                                    onNavigate = navigate,
                                    onProjectsChanged = { projectsReload += 1 },
                                )
                                NavDestination.Budget -> BudgetScreen()
                                NavDestination.Operations -> OperationsScreen(navigate)
                                NavDestination.Activities -> ActivitiesScreen(navigate)
                                NavDestination.Plans -> PlansScreen(navigate)
                                NavDestination.Messages -> MessagesScreen()
                                NavDestination.Autopilot -> AutopilotScreen()
                                NavDestination.Assignees -> AssigneesScreen(null)
                                else -> Unit
                            }
                            is Route.ProjectPage -> when (r.dest) {
                                NavDestination.Dashboard -> ProjectDashboardScreen(r.projectId, navigate)
                                NavDestination.Operations -> OperationsScreen(navigate, NodeRef(r.projectId, NodeKind.PROJECT))
                                NavDestination.Tasks -> TasksScreen(r.projectId, navigate)
                                NavDestination.Memory -> MemoryScreen(r.projectId)
                                NavDestination.Revisions -> ProjectRevisionsScreen(r.projectId, navigate)
                                NavDestination.Assignees -> AssigneesScreen(r.projectId)
                                NavDestination.ProjectBudget -> ProjectBudgetScreen(r.projectId)
                                NavDestination.ProjectSettings -> ProjectSettingsScreen(r.projectId)
                                // 退役した画面 (P4c)。URL は解釈できるが、Order は Activity から開く。
                                NavDestination.Orders, NavDestination.Approvals -> Column(modifier = Modifier.padding(16.dp)) {
                                    SelectableText(
                                        "この画面は退役しました。Order と改変の承認は Activity から開きます。",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    TextButton(onClick = { navigate(Route.Page(NavDestination.Activities)) }) {
                                        Text("Activity を開く")
                                    }
                                }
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
                            // 退役した旧 order の詳細 URL。案内を出す (ProjectPage の退役画面と同じ趣旨)。
                            is Route.OrderDetail, is Route.OrderCycles -> Column(modifier = Modifier.padding(16.dp)) {
                                SelectableText(
                                    "この画面は退役しました。Order と改変の承認は Activity から開きます。",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                TextButton(onClick = { navigate(Route.Page(NavDestination.Activities)) }) {
                                    Text("Activity を開く")
                                }
                            }
                            is Route.ActivityDetail -> ActivityDetailScreen(r.activityId, navigate)
                            is Route.HierarchyOrderDetail -> HierarchyOrderDetailScreen(r.activityId, r.orderId, navigate)
                            is Route.HierarchyTaskDetail -> HierarchyTaskDetailScreen(r.activityId, r.orderId, r.taskId, navigate)
                            is Route.HierarchyRunDetail -> HierarchyRunDetailScreen(r.activityId, r.orderId, r.taskId, r.runId, navigate)
                            is Route.HierarchyModificationDetail -> HierarchyModificationScreen(r.requestId)
                            is Route.PlanNew -> PlanNewScreen(navigate)
                            is Route.PlanReplan -> PlanNewScreen(navigate, initialType = "REPLAN", initialProjectId = r.projectId)
                            is Route.PlanDetail -> PlanDetailScreen(r.planId, navigate)
                            is Route.PlanRevision -> PlanRevisionScreen(r.planId, r.revisionId, navigate)
                            is Route.PlanInvitation -> PlanInvitationScreen(r.invitationId, navigate)
                            is Route.ProjectRevision -> ProjectRevisionDetailScreen(r.projectId, r.revisionId, navigate)
                            is Route.Invalid -> Text(
                                text = "このリンクは開けません。一覧から選び直してください。",
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(16.dp)
                            )
                            } }
                        }
                        if (shellLayout.bottomVisible) {
                            HorizontalDivider()
                            BottomPanel(
                                route = route,
                                connection = connection,
                                lastRefreshText = lastRefreshText,
                                realtimeStatus = realtimeStatus,
                                roleText = roleHeader?.roleText,
                                tabs = workspaceTabs,
                                onClose = toggleBottom,
                            )
                        }
                    }
                    if (showInspector && inspector != null) {
                        VerticalDivider()
                        InspectorPane(
                            content = inspector,
                            onNavigate = navigate,
                            modifier = Modifier.width(INSPECTOR_WIDTH_DP.dp),
                        )
                    }
                }
                // 1/2 ペイン: 全画面ナビ (Activity Tree は Activity コンテキストのときだけ)。
                if (mobileNavOpen) {
                    MobileNavigationOverlay(
                        navSections = navSections,
                        route = route,
                        showActivityTree = route.nav == NavDestination.Activities &&
                            contextLoaded && (ApiOperationContext.isPrivileged || !subjectEmpty),
                        selectedActivityId = activityContextIdOf(route),
                        onNavigate = { target ->
                            mobileNavOpen = false
                            navigate(target)
                        },
                        onClose = { mobileNavOpen = false },
                    )
                }
                // 1/2 ペイン: Inspector はシート (詳細画面) として開く。
                if (mobileInspectorOpen && inspector != null) {
                    MobileInspectorOverlay(
                        content = inspector,
                        onNavigate = { target ->
                            mobileInspectorOpen = false
                            navigate(target)
                        },
                        onClose = { mobileInspectorOpen = false },
                    )
                }
                }
                }
            }
        }
    }
}

/** 特権モード中の常設の警告。認証ユーザー自身の操作であり、User Activity のなりすましではないことを明示する。 */
@Composable
private fun PrivilegedBanner(onStop: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "特権モードが有効です。認証ユーザーとして全対象・全管理操作を行えます（User Activity のなりすましではありません）。操作は監査に記録されます。",
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
        OutlinedButton(onClick = onStop) { Text("特権モードを終了") }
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

/** 共通のサイドバー中身 (常設ドロワーとスマホの全画面ナビで共有する)。 */
@Composable
private fun SidebarNavContent(
    navSections: List<NavSection>,
    route: Route,
    showActivityTree: Boolean,
    selectedActivityId: String?,
    onNavigate: (Route) -> Unit,
    modifier: Modifier = Modifier,
) {
    val acting = LocalActingIdentity.current
    Column(modifier = modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
        Text("Kivra", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(8.dp))
        // 今の操作主体を常に見えるようにする (通常は対応付けられた User Activity、特権中はその旨)。
        Text(
            text = if (ApiOperationContext.isPrivileged) "特権モード（全操作）"
            else "操作主体: ${acting.label}",
            style = MaterialTheme.typography.labelMedium,
            color = if (ApiOperationContext.isPrivileged) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
        HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
        navSections.forEach { section ->
            section.title?.let { title ->
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)
                )
            }
            section.items.forEach { item ->
                NavigationDrawerItem(
                    selected = route.nav == item.dest && route.projectIdOrNull == item.target.projectIdOrNull &&
                        route.operationParent == item.target.operationParent,
                    onClick = { onNavigate(item.target) },
                    label = { Text(item.label ?: item.dest.label) },
                    modifier = Modifier.heightIn(min = TOUCH_TARGET_MIN_DP.dp),
                )
            }
        }
        if (showActivityTree) {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            ActivityTreeSidebar(
                selectedId = selectedActivityId,
                onNavigate = onNavigate,
            )
        }
    }
}

/** スマートフォン (1 ペイン) の全画面ナビ。トップレベルは Activities / Plans の 2 つだけ (docs/design/19 §9)。 */
@Composable
private fun MobileNavigationOverlay(
    navSections: List<NavSection>,
    route: Route,
    showActivityTree: Boolean,
    selectedActivityId: String?,
    onNavigate: (Route) -> Unit,
    onClose: () -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("メニュー", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 8.dp))
                TextButton(
                    onClick = onClose,
                    modifier = Modifier.heightIn(min = TOUCH_TARGET_MIN_DP.dp),
                ) { Text("閉じる") }
            }
            HorizontalDivider()
            SidebarNavContent(
                navSections = navSections,
                route = route,
                showActivityTree = showActivityTree,
                selectedActivityId = selectedActivityId,
                onNavigate = onNavigate,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}

/** スマートフォン/タブレットの Inspector シート (詳細画面)。 */
@Composable
private fun MobileInspectorOverlay(
    content: InspectorContent,
    onNavigate: (Route) -> Unit,
    onClose: () -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SelectableText("詳細情報", style = MaterialTheme.typography.titleMedium)
                TextButton(
                    onClick = onClose,
                    modifier = Modifier.heightIn(min = TOUCH_TARGET_MIN_DP.dp),
                ) { SelectableText("閉じる") }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            InspectorPane(
                content = content,
                onNavigate = onNavigate,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}
