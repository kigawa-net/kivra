package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.LocalProjects
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.NavDestination
import net.kigawa.kivra.ui.activityStatusLabel
import net.kigawa.kivra.ui.activityTypeDisplayLabel
import net.kigawa.kivra.ui.emptyListHint
import net.kigawa.kivra.ui.hierarchyEntityKindText
import net.kigawa.kivra.ui.hierarchyModificationStatusText
import net.kigawa.kivra.ui.hierarchyOrderStatusLabel
import net.kigawa.kivra.ui.hierarchyRunFinishActionLabel
import net.kigawa.kivra.ui.hierarchyTaskStatusLabel
import net.kigawa.kivra.ui.modificationKindLabel
import net.kigawa.kivra.ui.modificationPathLabel
import net.kigawa.kivra.ui.modificationSummaryText
import net.kigawa.kivra.ui.operationKindLabel
import net.kigawa.kivra.ui.shortTimestamp
import net.kigawa.kivra.ui.writePermissionHint
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.activityOverviewRows
import net.kigawa.kivra.ui.activityProjectLinks
import net.kigawa.kivra.ui.rootActivityOf
import net.kigawa.kivra.ui.activityTypeColor
import net.kigawa.kivra.ui.activityTypeLabel
import net.kigawa.kivra.ui.hierarchyOrderTreeRows
import net.kigawa.kivra.ui.hierarchyTaskTreeRows
import net.kigawa.kivra.ui.bindingEdges
import net.kigawa.kivra.ui.ENTITY_STATUS_NOTE
import net.kigawa.kivra.ui.GraphEdge
import net.kigawa.kivra.ui.messageEdges
import net.kigawa.kivra.ui.ORDER_ACCEPTANCE_NOTE
import net.kigawa.kivra.ui.TASK_REVISION_NOTE
import net.kigawa.kivra.ui.bindSummaryText
import net.kigawa.kivra.ui.bindingPermsText
import net.kigawa.kivra.ui.canStopHierarchyRun
import net.kigawa.kivra.ui.hierarchyArtifactNameError
import net.kigawa.kivra.ui.hierarchyRunFinishOptions
import net.kigawa.kivra.ui.hierarchyRunStatusLabel
import net.kigawa.kivra.ui.hierarchyRunStatusSummary
import net.kigawa.kivra.ui.modificationDiffRows
import net.kigawa.kivra.ui.modificationActorsText
import net.kigawa.kivra.ui.modificationOriginLabel
import net.kigawa.kivra.ui.permActionsText
import net.kigawa.kivra.ui.permMatrixRows
import net.kigawa.kivra.ui.revisionConsistencyText
import net.kigawa.kivra.ui.unassignedParentPerms
import net.kigawa.kivra.ui.orderOverviewRows
import net.kigawa.kivra.ui.taskOverviewRows
import net.kigawa.kivra.ui.costEntryText
import net.kigawa.kivra.ui.executorCostTotalRows
import net.kigawa.kivra.ui.EXECUTOR_COST_LIMIT_NOTE
import net.kigawa.kivra.ui.layoutActivityTree
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiOperationContext
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiHierarchyBinding
import net.kigawa.kivra.ui.api.ApiHierarchyBudgetOverview
import net.kigawa.kivra.ui.api.ApiHierarchyArtifact
import net.kigawa.kivra.ui.api.ApiHierarchyExecutorCosts
import net.kigawa.kivra.ui.api.ApiHierarchyMessage
import net.kigawa.kivra.ui.api.ApiHierarchyModification
import net.kigawa.kivra.ui.api.ApiHierarchyModificationRevision
import net.kigawa.kivra.ui.api.ApiHierarchyOrder
import net.kigawa.kivra.ui.api.ApiHierarchyPerm
import net.kigawa.kivra.ui.api.ApiHierarchyRun
import net.kigawa.kivra.ui.api.ApiHierarchyTask

/** プロジェクトの Activity 一覧 (docs/design/19 §3)。そのプロジェクトの木だけを出す。詳細は全体の画面で開く。 */
@Composable
fun ProjectActivitiesScreen(projectId: String, onNavigate: (Route) -> Unit) {
    var reload by remember(projectId) { mutableStateOf(0) }
    val loaded = rememberLoad<List<ApiHierarchyActivity>>(projectId to reload) { ApiClient.getHierarchyActivities(projectId = projectId) }
    // 最上位 (parentId = null) の Activity 作成は通常モードの配下スコープ外なので、特権モードでだけ出す。
    val canCreate = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER) && ApiOperationContext.isPrivileged
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("Activity", style = MaterialTheme.typography.headlineSmall)
        SelectableText(
            "このプロジェクトの Activity。無所属の Activity は全体の画面で見る。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        CreateToggle("Activity を作成", canCreate) {
            ActivityCreateForm(parentId = null, projectId = projectId) { reload++ }
        }
        LoadedList(loaded, emptyText = "このプロジェクトの Activity がありません。") { activities ->
            SelectableText("${activities.size} Activities", style = MaterialTheme.typography.bodyMedium)
            val ids = activities.map { it.id }.toSet()
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(activities.filter { it.parentId == null || it.parentId !in ids }, key = { it.id }) { activity ->
                    ActivityCard(activity, activities, onNavigate, depth = 0)
                }
            }
        }
    }
}
/**
 * Activity Tree の入口 (docs/design/19 §3 `#/activities`)。
 * Root Operation は通常の Activity と同じ画面構成にする (確定 UI 仕様)。既定は Root の
 * Activity 詳細 (Overview / Activities / Orders / Messages / Permissions / Budget / /
 * Modifications / Settings) で、全体グラフはチップで切り替える。Root が無いときは作成から始める。
 * 固定デモ値は置かない。一覧 API から数え、読めない項目は「取得できません」。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActivitiesScreen(onNavigate: (Route) -> Unit) {
    var reload by remember { mutableStateOf(0) }
    val loaded = rememberLoad<List<ApiHierarchyActivity>>(reload) { ApiClient.getHierarchyActivities() }
    var central by remember { mutableStateOf("Root") }
    val root = loaded.value?.let { rootActivityOf(it) }
    Column(modifier = Modifier.fillMaxSize()) {
        if (root != null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(horizontal = 16.dp)) {
                FilterChip(selected = central == "Root", onClick = { central = "Root" }, label = { SelectableText("Root Operation") })
                FilterChip(selected = central == "Graph", onClick = { central = "Graph" }, label = { SelectableText("全体グラフ") })
            }
        }
        if (root != null && central == "Root") {
            // Root も通常の Activity と同じ 8 タブ構成 (確定 UI 仕様)。左の Activity Tree で選び直せる。
            // 通常モードでは選択中 User Activity が表示中ツリーの Root になるため、承認待ちキューもそこで出す。
            ActivityDetailScreen(root.id, onNavigate, showApprovalQueue = true)
        } else {
            ActivitiesGraphScreen(loaded, { reload++ }, onNavigate)
        }
    }
}

/** 全体の Activity Graph と一覧 (docs/design/19 §4.2)。Root が無いときは `#/activities` の既定画面。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActivitiesGraphScreen(
    loaded: Loaded<List<ApiHierarchyActivity>>,
    reload: () -> Unit,
    onNavigate: (Route) -> Unit,
) {
    var mode by remember { mutableStateOf("Hierarchy") }
    var selectedId by remember { mutableStateOf<String?>(null) }
    // 最上位 (parentId = null) の Activity 作成は通常モードの配下スコープ外なので、特権モードでだけ出す。
    // 通常モードで Activity を増やすときは、選択中 User Activity の詳細から子として作成する。
    val canCreate = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER) && ApiOperationContext.isPrivileged
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("Activity 一覧", style = MaterialTheme.typography.headlineSmall)
        SelectableText(
            "Activity の全体像を表示します。グラフや一覧から選ぶと詳細を開けます。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        CreateToggle("Activity を作成", canCreate) { ActivityCreateForm(parentId = null) { reload() } }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "Hierarchy" to "階層",
                "Messages" to "メッセージ",
                "Permissions" to "権限",
                "Execution" to "実行中",
                "Budget" to "予算",
            ).forEach { (name, label) ->
                FilterChip(selected = mode == name, onClick = { mode = name }, label = { SelectableText(label) })
            }
        }
        LoadedList(loaded, emptyText = "Activity がありません。") { rows ->
            SelectableText("${rows.size} Activities", style = MaterialTheme.typography.bodyMedium)
            val ids = rows.map { it.id }.toSet()
            val target = selectedId ?: rootActivityOf(rows)?.id
            val edgeMessages: Loaded<List<ApiHierarchyMessage>> = if (mode == "Messages" && target != null) {
                rememberLoad(target to mode) { ApiClient.getHierarchyMessages("ACTIVITY", target) }
            } else Loaded()
            val targetBindings: Loaded<List<ApiHierarchyBinding>> = if (mode == "Permissions" && target != null) {
                rememberLoad(target to mode) { ApiClient.getHierarchyBindings("activities", target) }
            } else Loaded()
            val budgetOverview: Loaded<ApiHierarchyBudgetOverview> = if (mode == "Budget") {
                rememberLoad(mode) { ApiClient.getHierarchyBudgetOverview() }
            } else Loaded()
            val highlightEdges = when (mode) {
                "Messages" -> edgeMessages.value?.let { messageEdges(it, ids) } ?: emptyList()
                "Permissions" -> if (target != null) {
                    targetBindings.value?.let { bindingEdges(it, target, ids) } ?: emptyList()
                } else emptyList()
                "Budget" -> budgetOverview.value?.let { budgetEdges(it, ids) } ?: emptyList()
                else -> emptyList()
            }
            val budgetUsage = when (mode) {
                "Budget" -> budgetOverview.value?.let { budgetUsage(it) } ?: emptyMap()
                else -> emptyMap()
            }
            val budgetWidths = when (mode) {
                "Budget" -> budgetOverview.value?.let { budgetEdgeWidths(it) } ?: emptyMap()
                else -> emptyMap()
            }
            ActivityGraph(rows, mode, selectedId, highlightEdges, budgetUsage, budgetWidths, onSelect = { selectedId = it })
            if (selectedId != null) {
                TextButton(onClick = { selectedId?.let { onNavigate(Route.ActivityDetail(it)) } }) {
                    SelectableText("詳細を開く")
                }
            }
            if (mode == "Budget") {
                BudgetOverviewList(budgetOverview, rows)
            }
            if (mode == "Messages" && target != null) {
                LoadedList(edgeMessages, emptyText = "選択中の Activity の Message がありません。") { msgs ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        msgs.take(10).forEach { message -> MessageCard(message) }
                    }
                }
            }
            if (mode == "Permissions" && target != null) {
                LoadedView(targetBindings) { binds ->
                    SelectableText(
                        "継承経路 (${binds.size} 件)。付与元→選択中の Activity を強調表示。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            ApprovalQueue(onNavigate)
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val topLevel = rows.filter { it.parentId == null || it.parentId !in ids }
                items(topLevel, key = { it.id }) { activity ->
                    ActivityCard(activity, rows, onNavigate, depth = 0)
                }
            }
        }
    }
}

/**
 * 承認待ちキュー (docs/design/19 §4.5)。REQUESTED の改変要求を新しい順に最大 10 件。
 * 承認可否の最終判定はサーバー (承認者本人のみ)。カードは対象 ID を出さず、種別・操作・状態を日本語で示す。
 */
@Composable
private fun ApprovalQueue(onNavigate: (Route) -> Unit) {
    val queue = rememberLoad<List<ApiHierarchyModification>>(Unit) { ApiClient.getHierarchyModifications() }
    LoadedView(queue) { rows ->
        val pending = rows.filter { it.status == "REQUESTED" }
        if (pending.isNotEmpty()) {
            SelectableText("承認待ち (${pending.size})", style = MaterialTheme.typography.titleMedium)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                pending.take(10).forEach { m ->
                    Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.HierarchyModificationDetail(m.id)) }) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            SelectableText(modificationSummaryText(m), style = MaterialTheme.typography.titleSmall)
                            SelectableText(
                                hierarchyModificationStatusText(m.status).label + " · " + modificationOriginLabel(m),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (m.reason.isNotBlank()) SelectableText(
                                m.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (pending.size > 10) {
                    SelectableText("ほか ${pending.size - 10} 件の承認待ちがあります。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * Activity Graph の v1 (docs/design/19 §4.2)。Compose Canvas の手動配置 (深さ×順序)。
 * ラベル描画は下の一覧で行い、Canvas は構造 (ノードと親子線) のみ。
 * Budget モードは概況 API の使用率でノードを色分けし、割当額で親子線の太さを変える。
 */
@Composable
private fun ActivityGraph(
    activities: List<ApiHierarchyActivity>,
    mode: String,
    selectedId: String?,
    highlightEdges: List<GraphEdge> = emptyList(),
    budgetUsage: Map<String, Float> = emptyMap(),
    budgetWidths: Map<Pair<String, String>, Float> = emptyMap(),
    onSelect: (String) -> Unit,
) {
    val shown = remember(activities, mode) {
        when (mode) {
            "Execution" -> activities.filter { it.status == "ACTIVE" }.let { actives ->
                // 親が非 ACTIVE で抜けたノードは最上段に寄せる (線は ACTIVE 同士のみ)。
                actives
            }
            else -> activities
        }
    }
    if (shown.isEmpty()) {
        SelectableText("表示できる Activity がありません。")
        return
    }
    val byId = shown.associateBy { it.id }
    val ids = shown.map { it.id }.toSet()
    // 配置は純粋関数 layoutActivityTree に任せる (深さ×葉順)。集合外の親は切り離す。
    val points = remember(shown) {
        layoutActivityTree(shown.map { it.id to it.parentId?.takeIf { p -> p in ids } })
    }
    val maxDepth = points.values.maxOfOrNull { it.depth } ?: 0
    val rows = (points.values.maxOfOrNull { it.row } ?: -1) + 1
    val primary = MaterialTheme.colorScheme.primary
    val dim = MaterialTheme.colorScheme.surfaceVariant
    val selected = MaterialTheme.colorScheme.tertiary
    val highlight = MaterialTheme.colorScheme.tertiary
    val budgetWarn = MaterialTheme.colorScheme.error
    val budgetAccent = MaterialTheme.colorScheme.tertiary
    val hasBinds = { a: ApiHierarchyActivity -> a.domainBinds.isNotEmpty() || a.scopedBinds.isNotEmpty() }
    val radius = if (rows > 12) 10f else 14f
    Canvas(
        modifier = Modifier.fillMaxWidth().height((rows * 44).coerceIn(160, 480).dp).padding(vertical = 8.dp),
    ) {
        val w = size.width
        val h = size.height
        fun xOf(depth: Int) = if (maxDepth == 0) w / 2f else 32f + (w - 64f) * depth / maxDepth
        fun yOf(i: Int) = if (rows <= 1) h / 2f else 24f + (h - 48f) * i / (rows - 1)
        shown.forEach { child ->
            val parent = child.parentId?.let { byId[it] }
            val c = points[child.id]
            val p = parent?.let { points[it.id] }
            if (parent != null && c != null && p != null) {
                val weight = budgetWidths[parent.id to child.id]
                drawLine(
                    color = dim,
                    start = androidx.compose.ui.geometry.Offset(xOf(p.depth), yOf(p.row)),
                    end = androidx.compose.ui.geometry.Offset(xOf(c.depth), yOf(c.row)),
                    strokeWidth = if (weight == null) 3f else 3f + 9f * weight,
                )
            }
        }
        highlightEdges.forEach { edge ->
            val from = points[edge.from]
            val to = points[edge.to]
            if (from != null && to != null) {
                drawLine(
                    color = highlight,
                    start = androidx.compose.ui.geometry.Offset(xOf(from.depth), yOf(from.row)),
                    end = androidx.compose.ui.geometry.Offset(xOf(to.depth), yOf(to.row)),
                    strokeWidth = 6f,
                )
            }
        }
        shown.forEach { a ->
            val point = points[a.id] ?: return@forEach
            val pos = androidx.compose.ui.geometry.Offset(xOf(point.depth), yOf(point.row))
            val color = when {
                a.id == selectedId -> selected
                mode == "Budget" -> budgetNodeColor(budgetUsage[a.id], primary, dim, budgetWarn, budgetAccent)
                mode == "Permissions" && !hasBinds(a) -> dim
                a.status == "ACTIVE" -> primary
                else -> dim
            }
            drawCircle(color = color, radius = radius, center = pos)
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.take(12).forEach { a ->
            FilterChip(
                selected = a.id == selectedId,
                onClick = { onSelect(a.id) },
                label = { SelectableText(a.name.take(16)) },
            )
        }
    }
    if (shown.size > 12) SelectableText("…ほか ${shown.size - 12} 件は下の Tree から選択", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ActivityCard(
    activity: ApiHierarchyActivity,
    all: List<ApiHierarchyActivity>,
    onNavigate: (Route) -> Unit,
    depth: Int,
) {
    var expanded by remember(activity.id) { mutableStateOf(depth < 1) }
    val children = all.filter { it.parentId == activity.id }
    Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.ActivityDetail(activity.id)) }) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText(activity.name, style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Text(
                    activityTypeDisplayLabel(activity.type),
                    style = MaterialTheme.typography.titleSmall,
                    color = activityTypeColor(activity.type),
                )
                SelectableText(
                    " · ${activityStatusLabel(activity.status)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (activity.description.isNotBlank()) {
                SelectableText(activity.description, style = MaterialTheme.typography.bodyMedium)
            }
            if (children.isNotEmpty()) {
                FilterChip(
                    selected = expanded,
                    onClick = { expanded = !expanded },
                    label = { SelectableText(if (expanded) "子を隠す (${children.size})" else "子を見る (${children.size})") },
                )
                if (expanded) {
                    children.forEach { child ->
                        ActivityCard(child, all, onNavigate, depth + 1)
                    }
                }
            }
        }
    }
}

/** Activity 詳細: 概要 / 子 Activity / Order / メッセージ / 権限 / 予算 / 改変 / 設定。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActivityDetailScreen(
    activityId: String,
    onNavigate: (Route) -> Unit,
    showApprovalQueue: Boolean = false,
) {
    var reloadChildren by remember(activityId) { mutableStateOf(0) }
    var reloadOrders by remember(activityId) { mutableStateOf(0) }
    var reloadMessages by remember(activityId) { mutableStateOf(0) }
    var reloadHistory by remember(activityId) { mutableStateOf(0) }
    var notice by remember(activityId) { mutableStateOf<String?>(null) }
    var pendingOpenTab by remember(activityId) { mutableStateOf<String?>(null) }
    val activity = rememberLoad<ApiHierarchyActivity>(activityId to reloadHistory) { ApiClient.getHierarchyActivity(activityId) }
    val children = rememberLoad<List<ApiHierarchyActivity>>(activityId to reloadChildren) { ApiClient.getHierarchyActivityChildren(activityId) }
    val orders = rememberLoad<List<ApiHierarchyOrder>>(activityId to reloadOrders) { ApiClient.getHierarchyOrders(activityId) }
    val messages = rememberLoad<List<ApiHierarchyMessage>>(activityId to reloadMessages) { ApiClient.getHierarchyMessages("ACTIVITY", activityId) }
    val history = rememberLoad<List<ApiHierarchyModification>>(activityId to reloadHistory) { ApiClient.getHierarchyModifications("ACTIVITY", activityId) }
    val budgetOverview = rememberLoad<ApiHierarchyBudgetOverview>(activityId) { ApiClient.getHierarchyBudgetOverview() }
    val parentId = activity.value?.parentId
    val parent = rememberLoad<ApiHierarchyActivity?>(parentId to activity.value?.revision) {
        parentId?.let { ApiClient.getHierarchyActivity(it) }
    }
    var tab by remember(activityId) { mutableStateOf("概要") }
    val canCreate = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    val projects = LocalProjects.current
    val tabs = listOf("概要", "子Activity", "Order", "メッセージ", "権限", "予算", "改変", "設定")
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        LoadedView(activity) { a ->
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SelectableText(a.name, style = MaterialTheme.typography.headlineSmall)
                androidx.compose.material3.Text(
                    activityTypeDisplayLabel(a.type),
                    style = MaterialTheme.typography.labelLarge,
                    color = activityTypeColor(a.type),
                )
                SelectableText(
                    activityStatusLabel(a.status),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (a.parentId != null) {
                TextButton(onClick = { onNavigate(Route.ActivityDetail(a.parentId)) }) {
                    SelectableText("親: " + (parent.value?.name ?: "Activity"))
                }
            } else {
                SelectableText(
                    "最上位の Activity (Root Operation)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (a.description.isNotBlank()) {
                SelectableText(a.description, style = MaterialTheme.typography.bodyMedium)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tabs.forEach { name ->
                FilterChip(
                    selected = tab == name,
                    onClick = { tab = name; notice = null },
                    label = { SelectableText(name) },
                )
            }
        }
        notice?.let {
            SelectableText(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }
        when (tab) {
            "概要" -> LoadedView(activity) { a ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectableText("次の操作", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (canCreate) {
                            Button(onClick = { tab = "子Activity"; pendingOpenTab = "子Activity" }) {
                                SelectableText("子 Activity を作成")
                            }
                            OutlinedButton(onClick = { tab = "Order"; pendingOpenTab = "Order" }) {
                                SelectableText("Order を作成")
                            }
                        }
                        if (a.projectId != null) {
                            OutlinedButton(onClick = { onNavigate(Route.ProjectPage(a.projectId, NavDestination.Dashboard)) }) {
                                SelectableText("Project を開く")
                            }
                        }
                        OutlinedButton(onClick = { tab = "予算" }) { SelectableText("予算を確認") }
                        OutlinedButton(onClick = { tab = "改変" }) { SelectableText("改変を申請・確認") }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }

                    SelectableText("子 Activity", style = MaterialTheme.typography.titleSmall)
                    val childRows = children.value
                    when {
                        children.error != null -> SelectableText("取得できません: ${children.error}", style = MaterialTheme.typography.bodySmall)
                        childRows == null -> SelectableText("読み込み中…", style = MaterialTheme.typography.bodySmall)
                        childRows.isEmpty() -> SelectableText(
                            "子 Activity はありません。" + (emptyListHint(canCreate, "子 Activity を作成") ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> {
                            childRows.take(5).forEach { child ->
                                Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.ActivityDetail(child.id)) }) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        SelectableText(child.name, style = MaterialTheme.typography.titleSmall)
                                        SelectableText(
                                            "${activityTypeDisplayLabel(child.type)} · ${activityStatusLabel(child.status)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            if (childRows.size > 5) {
                                TextButton(onClick = { tab = "子Activity" }) {
                                    SelectableText("ほか ${childRows.size - 5} 件を見る")
                                }
                            }
                        }
                    }

                    SelectableText("Order", style = MaterialTheme.typography.titleSmall)
                    val orderRows = orders.value
                    when {
                        orders.error != null -> SelectableText("取得できません: ${orders.error}", style = MaterialTheme.typography.bodySmall)
                        orderRows == null -> SelectableText("読み込み中…", style = MaterialTheme.typography.bodySmall)
                        orderRows.isEmpty() -> SelectableText(
                            "Order はありません。" + (emptyListHint(canCreate, "Order を作成") ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> {
                            val counts = orderRows.groupingBy { hierarchyOrderStatusLabel(it.status) }.eachCount()
                            SelectableText(
                                "${orderRows.size} 件 (" + counts.entries.joinToString(" · ") { "${it.key} ${it.value}" } + ")",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            orderRows.take(5).forEach { order ->
                                Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.HierarchyOrderDetail(activityId, order.id)) }) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        SelectableText(order.title, style = MaterialTheme.typography.titleSmall)
                                        SelectableText(
                                            hierarchyOrderStatusLabel(order.status),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            if (orderRows.size > 5) {
                                TextButton(onClick = { tab = "Order" }) {
                                    SelectableText("ほか ${orderRows.size - 5} 件を見る")
                                }
                            }
                        }
                    }

                    if (a.parentId == null || showApprovalQueue) ApprovalQueue(onNavigate)

                    SelectableText("予算", style = MaterialTheme.typography.titleSmall)
                    val overview = budgetOverview.value
                    val summaries = overview?.summaries?.filter { it.activityId == activityId }.orEmpty()
                    when {
                        budgetOverview.error != null -> SelectableText("取得できません: ${budgetOverview.error}", style = MaterialTheme.typography.bodySmall)
                        overview == null -> SelectableText("読み込み中…", style = MaterialTheme.typography.bodySmall)
                        summaries.isEmpty() -> SelectableText("予算上限は設定されていません。", style = MaterialTheme.typography.bodySmall)
                        else -> summaries.forEach { s ->
                            DetailRow(s.period, "使用 ${s.consumedMinor} / 上限 ${s.limitMinor} ${s.currency} (残り ${s.availableMinor})")
                        }
                    }

                    SelectableText("最近のイベント", style = MaterialTheme.typography.titleSmall)
                    val events = history.value
                    when {
                        events == null -> SelectableText("取得できません", style = MaterialTheme.typography.bodySmall)
                        events.isEmpty() -> SelectableText(
                            "改変の履歴はありません。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> events.takeLast(5).reversed().forEach { m ->
                            SelectableText(
                                "${modificationSummaryText(m)} → ${hierarchyModificationStatusText(m.status).label}",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.clickable { onNavigate(Route.HierarchyModificationDetail(m.id)) },
                            )
                        }
                    }

                    a.projectId?.let { pid ->
                        val projectName = projects.firstOrNull { it.projectId == pid }?.name ?: "Project"
                        SelectableText("Project", style = MaterialTheme.typography.titleSmall)
                        SelectableText(projectName, style = MaterialTheme.typography.bodyMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            activityProjectLinks(pid).forEach { item ->
                                TextButton(onClick = { onNavigate(item.target) }) {
                                    SelectableText(item.label ?: item.dest.label)
                                }
                            }
                            if (canCreate) {
                                TextButton(onClick = { onNavigate(Route.PlanReplan(pid)) }) {
                                    SelectableText("この Project を再計画")
                                }
                            }
                        }
                    }
                }
            }
            "子Activity" -> LoadedList(
                children,
                emptyText = "子 Activity がありません。" + (emptyListHint(canCreate, "子 Activity を作成") ?: ""),
                header = {
                    CreateToggle(
                        label = "子 Activity を作成",
                        canCreate = canCreate,
                        openSignal = if (pendingOpenTab == "子Activity") 1 else 0,
                        onOpened = { pendingOpenTab = null },
                    ) {
                        ActivityCreateForm(parentId = activityId) {
                            reloadChildren++
                            notice = "子 Activity を作成しました。"
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rows, key = { it.id }) { child ->
                        Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.ActivityDetail(child.id)) }) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                SelectableText(child.name, style = MaterialTheme.typography.titleSmall)
                                SelectableText(
                                    "${activityTypeDisplayLabel(child.type)} · ${activityStatusLabel(child.status)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (child.description.isNotBlank()) {
                                    SelectableText(child.description, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
            "Order" -> LoadedList(
                orders,
                emptyText = "Order がありません。" + (emptyListHint(canCreate, "Order を作成") ?: ""),
                header = {
                    CreateToggle(
                        label = "Order を作成",
                        canCreate = canCreate,
                        openSignal = if (pendingOpenTab == "Order") 1 else 0,
                        onOpened = { pendingOpenTab = null },
                    ) {
                        OrderCreateForm(activityId = activityId, parentOrderId = null) {
                            reloadOrders++
                            notice = "Order を作成しました。"
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                SelectableText("${rows.size} 件の Order", style = MaterialTheme.typography.bodyMedium)
                val byId = rows.associateBy { it.id }
                val tree = hierarchyOrderTreeRows(rows)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(tree, key = { it.id }) { node ->
                        Column(modifier = Modifier.padding(start = (node.level.coerceAtMost(6) * 12).dp)) {
                            byId[node.id]?.let { order -> HierarchyOrderCard(order, activityId, onNavigate) }
                        }
                    }
                }
            }
            "メッセージ" -> LoadedList(
                messages,
                emptyText = "メッセージはありません。",
                header = {
                    CreateToggle("メッセージを送信", canCreate) {
                        MessageSendForm(senderKind = "ACTIVITY", senderId = activityId) {
                            reloadMessages++
                            notice = "メッセージを送信しました。"
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rows, key = { it.id }) { message -> MessageCard(message) }
                }
            }
            "改変" -> LoadedList(
                history,
                emptyText = "改変の履歴はありません。",
                header = {
                    activity.value?.let { a ->
                        CreateToggle("改変を要求", canCreate) {
                            ModificationRequestForm(
                                targetKind = "ACTIVITY",
                                targetId = activityId,
                                expectedRevision = a.revision,
                                paths = listOf("name", "description", "status"),
                            ) {
                                reloadHistory++
                                notice = "改変を要求しました。"
                            }
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rows, key = { it.id }) { m ->
                        Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.HierarchyModificationDetail(m.id)) }) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                SelectableText(modificationSummaryText(m), style = MaterialTheme.typography.titleSmall)
                                SelectableText(
                                    hierarchyModificationStatusText(m.status).label + " · " + modificationOriginLabel(m),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                                SelectableText(
                                    modificationActorsText(m),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (m.reason.isNotBlank()) SelectableText(m.reason, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            "設定" -> LoadedView(activity) { a ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SelectableText("操作方式", style = MaterialTheme.typography.titleSmall)
                    SelectableText("現在: ${operationKindLabel(a.operationKind)}", style = MaterialTheme.typography.bodyMedium)
                    if (canCreate) {
                        OperationUpdateForm(
                            activityId = activityId,
                            currentKind = a.operationKind,
                            currentConfig = a.operationConfig,
                            expectedRevision = a.revision,
                        ) { reloadHistory++ }
                    } else {
                        SelectableText(
                            "設定の変更には ORDER_MANAGE 権限が必要です。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    SelectableText("詳細情報", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                    DetailRow("Activity ID", a.id)
                    DetailRow("Revision", a.revision.toString())
                    DetailRow("種別", activityTypeDisplayLabel(a.type))
                    SelectableText(ENTITY_STATUS_NOTE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            "予算" -> BudgetTab(activityId)
            "権限" -> Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                LoadedView(activity) { a ->
                    // Activity の閲覧は通常モードでも全 Activity に許されるため、親の詳細も取得して表示する。
                    val parentForPerms = rememberLoad<ApiHierarchyActivity?>(a.parentId to a.revision) {
                        a.parentId?.let { ApiClient.getHierarchyActivity(it) }
                    }
                    PermsView(
                        domainBinds = a.domainBinds,
                        scopedBinds = a.scopedBinds,
                        execPerms = emptyList(),
                        note = "親から割り当てられた範囲のみ表示。Domain と Scoped は独立。最終判定はサーバー。",
                        bindingsKind = "activities",
                        targetKind = "ACTIVITY",
                        targetId = activityId,
                        parentUnassigned = if (a.parentId != null) {
                            unassignedParentPerms(parentForPerms.value?.scopedBinds.orEmpty(), a.domainBinds + a.scopedBinds)
                        } else {
                            emptyList()
                        },
                        parentGranter = a.parentId?.let { "ACTIVITY/$it" },
                        parentError = if (a.parentId != null) parentForPerms.error else null,
                        parentScopeLimited = false,
                    )
                    if (a.type == "USER") {
                        ActivityMembersSection(activityId)
                    }
                }
            }
            else -> SelectableText("不明なタブです。")
        }
    }
}

@Composable
internal fun HierarchyOrderCard(order: ApiHierarchyOrder, activityId: String, onNavigate: (Route) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.HierarchyOrderDetail(activityId, order.id)) }) {
        Column(modifier = Modifier.padding(12.dp)) {
            SelectableText(order.title, style = MaterialTheme.typography.titleSmall)
            SelectableText(
                hierarchyOrderStatusLabel(order.status),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun MessageCard(message: ApiHierarchyMessage) {
    val scope = rememberCoroutineScope()
    val canAck = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    var busy by remember(message.id) { mutableStateOf(false) }
    var error by remember(message.id) { mutableStateOf<String?>(null) }
    var delivery by remember(message.id) { mutableStateOf<String?>(null) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            SelectableText(
                hierarchyEntityKindText(message.sender.kind) + " " + message.sender.id.take(8) + " → " +
                    hierarchyEntityKindText(message.recipient.kind) + " " + message.recipient.id.take(8),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectableText(message.content, style = MaterialTheme.typography.bodyMedium)
            SelectableText(shortTimestamp(message.createdAt), style = MaterialTheme.typography.bodySmall)
            delivery?.let {
                SelectableText(
                    "配送: $it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
            if (canAck) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                delivery = ApiClient.acknowledgeHierarchyMessage(message.id)
                            } catch (e: Exception) {
                                error = loadErrorMessage(e)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { SelectableText(if (delivery == null) "受領する" else "受領を再送") }
            }
        }
    }
}

/** 権限の表示 (docs/design/19 §4.4)。covers 判定ではなく割当済みの範囲の表示のみ。割当記録と失効もここで扱う。 */
@Composable
internal fun PermsView(
    domainBinds: List<ApiHierarchyPerm>,
    scopedBinds: List<ApiHierarchyPerm>,
    execPerms: List<ApiHierarchyPerm>,
    note: String,
    bindingsKind: String? = null,
    targetKind: String? = null,
    targetId: String? = null,
    /** 親が保持しているが、この対象からは未割当の権限 (docs/design/19 §4.4)。 */
    parentUnassigned: List<ApiHierarchyPerm> = emptyList(),
    parentGranter: String? = null,
    parentError: String? = null,
    /** 通常モードの境界 Activity で親が範囲外。親の内容は取得せず、範囲外であることだけを表示する。 */
    parentScopeLimited: Boolean = false,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectableText(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectableText(
            bindSummaryText(domainBinds.size, scopedBinds.size, execPerms.size),
            style = MaterialTheme.typography.titleSmall,
        )
        permMatrixRows(domainBinds, scopedBinds).forEach { row ->
            DetailRow(
                row.resource,
                "Domain: ${permActionsText(row.domainActions)} / Scoped: ${permActionsText(row.scopedActions)}",
            )
        }
        if (parentGranter != null) {
            SelectableText("親から未割当の権限", style = MaterialTheme.typography.titleSmall)
            when {
                parentScopeLimited -> SelectableText(
                    "親 Activity は通常モードの操作範囲外のため、親からの未割当権限は表示できません。この Activity に割り当て済みの権限と割当記録は下に表示しています。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                parentError != null -> SelectableText(
                    "親の権限を取得できません: $parentError",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                parentUnassigned.isEmpty() -> SelectableText(
                    "親から未割当の権限はありません。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> parentUnassigned.forEach { perm ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = false, onCheckedChange = null, enabled = false)
                        Column(modifier = Modifier.padding(start = 8.dp)) {
                            SelectableText(bindingPermsText(listOf(perm)), style = MaterialTheme.typography.bodySmall)
                            SelectableText(
                                "付与元: $parentGranter · 制約: " +
                                    if (perm.constraints.isEmpty()) "なし" else perm.constraints.joinToString(", "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        SelectableText(
            "親からの割当は表示のみ。付与は子への Domain/Scoped と Order 直下の Exec、失効は記録から行える。最終判定はサーバー。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (domainBinds.isNotEmpty()) {
            SelectableText("Domain Bind (${domainBinds.size})", style = MaterialTheme.typography.titleSmall)
            domainBinds.forEach { PermRow(it) }
        }
        if (scopedBinds.isNotEmpty()) {
            SelectableText("Scoped Bind (${scopedBinds.size})", style = MaterialTheme.typography.titleSmall)
            scopedBinds.forEach { PermRow(it) }
        }
        if (execPerms.isNotEmpty()) {
            SelectableText("Exec Perm (${execPerms.size})", style = MaterialTheme.typography.titleSmall)
            execPerms.forEach { PermRow(it) }
        }
        if (domainBinds.isEmpty() && scopedBinds.isEmpty() && execPerms.isEmpty()) {
            SelectableText("権限の割当がありません。")
        }
        if (bindingsKind != null && targetKind != null && targetId != null) {
            BindingsSection(bindingsKind = bindingsKind, targetKind = targetKind, targetId = targetId)
        }
    }
}

/** 割当記録の一覧と失効 (docs/design/19 §4.4)。失効は ORDER_MANAGE のみ。結果に失効件数と影響範囲を出す。 */
@Composable
private fun BindingsSection(bindingsKind: String, targetKind: String, targetId: String) {
    val scope = rememberCoroutineScope()
    val canRevoke = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    var reload by remember(targetId) { mutableStateOf(0) }
    var busyId by remember(targetId) { mutableStateOf<String?>(null) }
    var error by remember(targetId) { mutableStateOf<String?>(null) }
    var result by remember(targetId) { mutableStateOf<String?>(null) }
    val bindings = rememberLoad<List<ApiHierarchyBinding>>(targetId to reload) {
        ApiClient.getHierarchyBindings(bindingsKind, targetId)
    }
    val delegated = rememberLoad<List<ApiHierarchyBinding>>(targetId to reload) {
        ApiClient.getHierarchyBindings(bindingsKind, targetId, role = "granter")
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectableText("割当記録", style = MaterialTheme.typography.titleSmall)
        result?.let {
            SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        if (canRevoke) {
            CreateToggle("権限を付与", canRevoke) {
                GrantForm(granterKind = targetKind, granterId = targetId) {
                    reload++
                    result = "一覧を更新しました。"
                }
            }
        }
        LoadedList(bindings, emptyText = "割当記録がありません。") { rows ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rows.forEach { b ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SelectableText(
                                "付与元: ${b.granter.kind}/${b.granter.id}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            b.target?.let {
                                SelectableText("対象: ${it.kind}/${it.id}", style = MaterialTheme.typography.bodySmall)
                            }
                            SelectableText("種別: ${b.assignment}", style = MaterialTheme.typography.bodySmall)
                            if (b.execPerms.isNotEmpty()) {
                                SelectableText(
                                    "対象リソース・制約: " + bindingPermsText(b.execPerms),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            BindingRevokeImpact(
                                granterKind = b.granter.kind,
                                granterId = b.granter.id,
                                targetKind = targetKind,
                                targetId = targetId,
                                reload = reload,
                            )
                            if (canRevoke) {
                                TextButton(
                                    enabled = busyId == null,
                                    onClick = {
                                        busyId = b.granter.id
                                        error = null
                                        result = null
                                        scope.launch {
                                            try {
                                                val r = ApiClient.revokeHierarchyBinding(
                                                    b.granter.kind, b.granter.id, targetKind, targetId,
                                                )
                                                val stripped = if (r.stripped.isEmpty()) "影響なし"
                                                else r.stripped.joinToString(", ") { it.kind + "/" + it.id }
                                                result = "失効: ${r.revoked} 件、影響: $stripped"
                                                reload++
                                            } catch (e: Exception) {
                                                error = loadErrorMessage(e)
                                            } finally {
                                                busyId = null
                                            }
                                        }
                                    },
                                ) { SelectableText(if (busyId == b.granter.id) "失効中…" else "失効する") }
                            }
                        }
                    }
                }
            }
        }
        SelectableText("委譲先 (この対象から付与した割当)", style = MaterialTheme.typography.titleSmall)
        LoadedList(delegated, emptyText = "この対象から付与した割当はありません。") { rows ->
            rows.forEach { b ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        b.target?.let { SelectableText("委譲先: ${it.kind}/${it.id}", style = MaterialTheme.typography.bodySmall) }
                        SelectableText("種別: ${b.assignment}", style = MaterialTheme.typography.bodySmall)
                        if (b.execPerms.isNotEmpty()) {
                            SelectableText(
                                "対象リソース・制約: " + bindingPermsText(b.execPerms),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 失効影響のプレビュー (docs/design/19 §4.4)。変更せずに件数・巻き戻し・停止対象 Run を表示する。 */
@Composable
private fun BindingRevokeImpact(
    granterKind: String,
    granterId: String,
    targetKind: String,
    targetId: String,
    reload: Int,
) {
    val impact = rememberLoad(granterKind to granterId to targetKind to targetId, reload = reload) {
        ApiClient.previewHierarchyRevoke(granterKind, granterId, targetKind, targetId)
    }
    val v = impact.value
    val text = when {
        impact.error != null -> "失効影響: 取得できません"
        v == null -> "失効影響: 読み込み中…"
        v.revoked == 0 -> "失効影響: なし"
        else -> {
            val stripped = if (v.stripped.isEmpty()) "なし" else v.stripped.joinToString(", ") { it.kind + "/" + it.id }
            val stopped = if (v.stoppedRuns.isEmpty()) "" else " · 停止対象 Run ${v.stoppedRuns.size} 件"
            "失効影響: ${v.revoked} 件 (巻き戻し: $stripped$stopped)"
        }
    }
    SelectableText(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun PermRow(perm: ApiHierarchyPerm) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            SelectableText(perm.resource, style = MaterialTheme.typography.titleSmall)
            SelectableText(perm.actions.joinToString(", "), style = MaterialTheme.typography.bodyMedium)
            if (perm.constraints.isNotEmpty()) {
                SelectableText(
                    "制約: ${perm.constraints.joinToString(", ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Hierarchy Order 詳細: 概要 / 子 Order / Task / メッセージ / 権限 / 改変 / 依存 / 費用。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HierarchyOrderDetailScreen(activityId: String, orderId: String, onNavigate: (Route) -> Unit) {
    var reloadTasks by remember(orderId) { mutableStateOf(0) }
    var reloadMessages by remember(orderId) { mutableStateOf(0) }
    var reloadHistory by remember(orderId) { mutableStateOf(0) }
    var reloadChildren by remember(orderId) { mutableStateOf(0) }
    var notice by remember(orderId) { mutableStateOf<String?>(null) }
    var pendingOpenTab by remember(orderId) { mutableStateOf<String?>(null) }
    val order = rememberLoad<ApiHierarchyOrder>(orderId to reloadHistory) { ApiClient.getHierarchyOrder(orderId) }
    val tasks = rememberLoad<List<ApiHierarchyTask>>(orderId to reloadTasks) { ApiClient.getHierarchyTasks(orderId) }
    val messages = rememberLoad<List<ApiHierarchyMessage>>(orderId to reloadMessages) { ApiClient.getHierarchyMessages("ORDER", orderId) }
    val history = rememberLoad<List<ApiHierarchyModification>>(orderId to reloadHistory) { ApiClient.getHierarchyModifications("ORDER", orderId) }
    // 子 Order は Activity 配下の Order 全体から、この Order を根とする部分木を切り出して深さ付きで出す。
    val activityOrders = rememberLoad<List<ApiHierarchyOrder>>(activityId to reloadChildren) { ApiClient.getHierarchyOrders(activityId) }
    val childOrderTree = activityOrders.value?.let { hierarchyOrderTreeRows(it, underId = orderId) }
        ?.filter { it.id != orderId }.orEmpty()
    val costs = rememberLoad<ApiHierarchyExecutorCosts>(orderId) { ApiClient.getHierarchyOrderCosts(orderId) }
    val activity = rememberLoad<ApiHierarchyActivity?>(activityId to order.value?.revision) { ApiClient.getHierarchyActivity(activityId) }
    val parentOrderId = order.value?.parentId
    val parentOrder = rememberLoad<ApiHierarchyOrder?>(parentOrderId to order.value?.revision) {
        parentOrderId?.let { ApiClient.getHierarchyOrder(it) }
    }
    var tab by remember(orderId) { mutableStateOf("概要") }
    val canCreate = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    val tabs = listOf("概要", "子Order", "Task", "メッセージ", "権限", "改変", "依存", "費用")
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        LoadedView(order) { o ->
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SelectableText(o.title, style = MaterialTheme.typography.headlineSmall)
                SelectableText(
                    hierarchyOrderStatusLabel(o.status),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onNavigate(Route.ActivityDetail(activityId)) }) {
                    SelectableText("Activity: " + (activity.value?.name ?: "Activity"))
                }
                o.parentId?.let { pid ->
                    TextButton(onClick = { onNavigate(Route.HierarchyOrderDetail(activityId, pid)) }) {
                        SelectableText("親 Order: " + (parentOrder.value?.title ?: "Order"))
                    }
                }
            }
            if (o.description.isNotBlank()) SelectableText(o.description)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tabs.forEach { name ->
                FilterChip(
                    selected = tab == name,
                    onClick = { tab = name; notice = null },
                    label = { SelectableText(name) },
                )
            }
        }
        notice?.let {
            SelectableText(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }
        when (tab) {
            "概要" -> LoadedView(order) { o ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectableText("次の操作", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (canCreate) {
                            Button(onClick = { tab = "Task"; pendingOpenTab = "Task" }) {
                                SelectableText("Task を作成")
                            }
                            OutlinedButton(onClick = { tab = "子Order"; pendingOpenTab = "子Order" }) {
                                SelectableText("子 Order を作成")
                            }
                        }
                        OutlinedButton(onClick = { tab = "改変" }) { SelectableText("改変を申請・確認") }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }

                    SelectableText("Task (実行の単位)", style = MaterialTheme.typography.titleSmall)
                    val taskRows = tasks.value
                    when {
                        tasks.error != null -> SelectableText("取得できません: ${tasks.error}", style = MaterialTheme.typography.bodySmall)
                        taskRows == null -> SelectableText("読み込み中…", style = MaterialTheme.typography.bodySmall)
                        taskRows.isEmpty() -> SelectableText(
                            "Task はありません。" + (emptyListHint(canCreate, "Task を作成") ?: "") +
                                " Task の詳細で Run を開始します。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> {
                            SelectableText(
                                "${taskRows.size} 件。Task を開くと Run を開始・確認できます。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            val byId = taskRows.associateBy { it.id }
                            val tree = hierarchyTaskTreeRows(taskRows)
                            tree.take(5).forEach { node ->
                                val task = byId[node.id] ?: return@forEach
                                Card(
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(start = (node.level.coerceAtMost(6) * 12).dp)
                                        .clickable { onNavigate(Route.HierarchyTaskDetail(activityId, orderId, task.id)) },
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        SelectableText(task.title, style = MaterialTheme.typography.titleSmall)
                                        SelectableText(
                                            hierarchyTaskStatusLabel(task.status),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            if (tree.size > 5) {
                                TextButton(onClick = { tab = "Task" }) {
                                    SelectableText("ほか ${tree.size - 5} 件を見る")
                                }
                            }
                        }
                    }

                    SelectableText("子 Order", style = MaterialTheme.typography.titleSmall)
                    val childRows = activityOrders.value
                    when {
                        activityOrders.error != null -> SelectableText("取得できません: ${activityOrders.error}", style = MaterialTheme.typography.bodySmall)
                        childRows == null -> SelectableText("読み込み中…", style = MaterialTheme.typography.bodySmall)
                        childOrderTree.isEmpty() -> SelectableText(
                            "子 Order はありません。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> {
                            val byId = childRows.associateBy { it.id }
                            childOrderTree.take(5).forEach { node ->
                                byId[node.id]?.let { child ->
                                    Card(
                                        modifier = Modifier.fillMaxWidth()
                                            .padding(start = ((node.level - 1).coerceAtLeast(0) * 12).dp)
                                            .clickable { onNavigate(Route.HierarchyOrderDetail(activityId, child.id)) },
                                    ) {
                                        Column(modifier = Modifier.padding(10.dp)) {
                                            SelectableText(child.title, style = MaterialTheme.typography.titleSmall)
                                            SelectableText(
                                                hierarchyOrderStatusLabel(child.status),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            "子Order" -> LoadedList(
                activityOrders,
                emptyText = "子 Order がありません。" + (emptyListHint(canCreate, "子 Order を作成") ?: ""),
                header = {
                    CreateToggle(
                        label = "子 Order を作成",
                        canCreate = canCreate,
                        openSignal = if (pendingOpenTab == "子Order") 1 else 0,
                        onOpened = { pendingOpenTab = null },
                    ) {
                        OrderCreateForm(activityId = activityId, parentOrderId = orderId) {
                            reloadChildren++
                            notice = "子 Order を作成しました。"
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                if (childOrderTree.isEmpty()) {
                    SelectableText("子 Order がありません。")
                } else {
                    val byId = rows.associateBy { it.id }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(childOrderTree, key = { it.id }) { node ->
                            Column(modifier = Modifier.padding(start = ((node.level - 1).coerceAtLeast(0) * 12).dp)) {
                                byId[node.id]?.let { child -> HierarchyOrderCard(child, activityId, onNavigate) }
                            }
                        }
                    }
                }
            }
            "Task" -> LoadedList(
                tasks,
                emptyText = "Task がありません。" + (emptyListHint(canCreate, "Task を作成") ?: ""),
                header = {
                    CreateToggle(
                        label = "Task を作成",
                        canCreate = canCreate,
                        openSignal = if (pendingOpenTab == "Task") 1 else 0,
                        onOpened = { pendingOpenTab = null },
                    ) {
                        TaskCreateForm(orderId = orderId, parentTaskId = null) {
                            reloadTasks++
                            notice = "Task を作成しました。"
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                val byId = rows.associateBy { it.id }
                val tree = hierarchyTaskTreeRows(rows)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(tree, key = { it.id }) { node ->
                        val task = byId[node.id] ?: return@items
                        Card(
                            modifier = Modifier.fillMaxWidth()
                                .padding(start = (node.level.coerceAtMost(6) * 12).dp)
                                .clickable {
                                    onNavigate(Route.HierarchyTaskDetail(activityId, orderId, task.id))
                                },
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                SelectableText(task.title, style = MaterialTheme.typography.titleSmall)
                                SelectableText(
                                    hierarchyTaskStatusLabel(task.status),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            "メッセージ" -> LoadedList(
                messages,
                emptyText = "メッセージはありません。",
                header = {
                    CreateToggle("メッセージを送信", canCreate) {
                        MessageSendForm(senderKind = "ORDER", senderId = orderId) {
                            reloadMessages++
                            notice = "メッセージを送信しました。"
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rows, key = { it.id }) { message -> MessageCard(message) }
                }
            }
            "改変" -> LoadedList(
                history,
                emptyText = "改変の履歴はありません。",
                header = {
                    order.value?.let { o ->
                        CreateToggle("改変を要求", canCreate) {
                            ModificationRequestForm(
                                targetKind = "ORDER",
                                targetId = orderId,
                                expectedRevision = o.revision,
                                paths = listOf("title", "description", "status"),
                            ) {
                                reloadHistory++
                                notice = "改変を要求しました。"
                            }
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rows, key = { it.id }) { m ->
                        Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.HierarchyModificationDetail(m.id)) }) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                SelectableText(modificationSummaryText(m), style = MaterialTheme.typography.titleSmall)
                                SelectableText(
                                    hierarchyModificationStatusText(m.status).label + " · " + modificationOriginLabel(m),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                                SelectableText(
                                    modificationActorsText(m),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (m.reason.isNotBlank()) SelectableText(m.reason, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            "依存" -> DepsSection(
                depsKey = orderId,
                load = { ApiClient.getHierarchyOrderDependencies(orderId) },
                onAdd = { ApiClient.addHierarchyOrderDependency(orderId, it) },
                onRemove = { ApiClient.removeHierarchyOrderDependency(orderId, it) },
                canEdit = canCreate,
            )
            "費用" -> LoadedView(costs) { c ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    executorCostTotalRows(c).forEach { row -> DetailRow(row.label, row.value) }
                    if (c.totals.isEmpty()) SelectableText("コスト記録がありません。")
                    SelectableText(
                        EXECUTOR_COST_LIMIT_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (c.costs.isNotEmpty()) {
                        SelectableText("明細 (${c.costs.size} 件)", style = MaterialTheme.typography.titleSmall)
                        c.costs.forEach { entry ->
                            SelectableText(costEntryText(entry), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            "権限" -> Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                LoadedView(order) { o ->
                    val parentOrderForPerms = rememberLoad<ApiHierarchyOrder?>(o.parentId to o.revision) {
                        o.parentId?.let { ApiClient.getHierarchyOrder(it) }
                    }
                    val ownerActivity = rememberLoad<ApiHierarchyActivity?>(if (o.parentId == null) o.activityId else null) {
                        if (o.parentId == null) ApiClient.getHierarchyActivity(o.activityId) else null
                    }
                    val source = if (o.parentId != null) {
                        parentOrderForPerms.value?.scopedBinds.orEmpty()
                    } else {
                        ownerActivity.value?.let { it.domainBinds + it.scopedBinds }.orEmpty()
                    }
                    PermsView(
                        domainBinds = o.domainBinds,
                        scopedBinds = o.scopedBinds,
                        execPerms = emptyList(),
                        note = "親から割り当てられた範囲のみ表示。Domain と Scoped は独立。最終判定はサーバー。",
                        bindingsKind = "orders",
                        targetKind = "ORDER",
                        targetId = orderId,
                        parentUnassigned = unassignedParentPerms(source, o.domainBinds + o.scopedBinds),
                        parentGranter = if (o.parentId != null) "ORDER/${o.parentId}" else "ACTIVITY/${o.activityId}",
                        parentError = if (o.parentId != null) parentOrderForPerms.error else ownerActivity.error,
                    )
                }
            }
            else -> SelectableText("不明なタブです。")
        }
    }
}

/** Hierarchy Task 詳細: 概要 / 子 Task / Run / メッセージ / 権限 / 改変 / 依存 / 費用。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HierarchyTaskDetailScreen(activityId: String, orderId: String, taskId: String, onNavigate: (Route) -> Unit) {
    var reloadRuns by remember(taskId) { mutableStateOf(0) }
    var reloadChildren by remember(taskId) { mutableStateOf(0) }
    var reloadMessages by remember(taskId) { mutableStateOf(0) }
    var reloadHistory by remember(taskId) { mutableStateOf(0) }
    var notice by remember(taskId) { mutableStateOf<String?>(null) }
    var pendingOpenTab by remember(taskId) { mutableStateOf<String?>(null) }
    val task = rememberLoad<ApiHierarchyTask>(taskId to reloadHistory) { ApiClient.getHierarchyTask(taskId) }
    val runs = rememberLoad<List<ApiHierarchyRun>>(taskId to reloadRuns) { ApiClient.getHierarchyRuns(taskId) }
    // 子 Task は Order 配下の Task 全体から、この Task を根とする部分木を切り出して深さ付きで出す。
    val orderTasks = rememberLoad<List<ApiHierarchyTask>>(orderId to reloadChildren) { ApiClient.getHierarchyTasks(orderId) }
    val childTaskTree = orderTasks.value?.let { hierarchyTaskTreeRows(it, underId = taskId) }
        ?.filter { it.id != taskId }.orEmpty()
    val messages = rememberLoad<List<ApiHierarchyMessage>>(taskId to reloadMessages) { ApiClient.getHierarchyMessages("TASK", taskId) }
    val history = rememberLoad<List<ApiHierarchyModification>>(taskId to reloadHistory) { ApiClient.getHierarchyModifications("TASK", taskId) }
    val costs = rememberLoad<ApiHierarchyExecutorCosts>(taskId) { ApiClient.getHierarchyTaskCosts(taskId) }
    val order = rememberLoad<ApiHierarchyOrder?>(orderId to task.value?.revision) { ApiClient.getHierarchyOrder(orderId) }
    val parentTaskId = task.value?.parentId
    val parentTask = rememberLoad<ApiHierarchyTask?>(parentTaskId to task.value?.revision) {
        parentTaskId?.let { ApiClient.getHierarchyTask(it) }
    }
    var tab by remember(taskId) { mutableStateOf("概要") }
    val canCreate = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    val scope = rememberCoroutineScope()
    var runBusy by remember(taskId) { mutableStateOf(false) }
    var runError by remember(taskId) { mutableStateOf<String?>(null) }
    val tabs = listOf("概要", "子Task", "Run", "メッセージ", "権限", "改変", "依存", "費用")
    val startRun: () -> Unit = {
        runBusy = true
        runError = null
        scope.launch {
            try {
                ApiClient.startHierarchyRun(taskId)
                reloadRuns++
                notice = "Run を開始しました。"
            } catch (e: Exception) {
                runError = loadErrorMessage(e)
            } finally {
                runBusy = false
            }
        }
    }
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        LoadedView(task) { t ->
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SelectableText(t.title, style = MaterialTheme.typography.headlineSmall)
                SelectableText(
                    hierarchyTaskStatusLabel(t.status),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onNavigate(Route.HierarchyOrderDetail(activityId, orderId)) }) {
                    SelectableText("Order: " + (order.value?.title ?: "Order"))
                }
                t.parentId?.let { pid ->
                    TextButton(onClick = { onNavigate(Route.HierarchyTaskDetail(activityId, orderId, pid)) }) {
                        SelectableText("親 Task: " + (parentTask.value?.title ?: "Task"))
                    }
                }
            }
            if (t.description.isNotBlank()) SelectableText(t.description)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tabs.forEach { name ->
                FilterChip(
                    selected = tab == name,
                    onClick = { tab = name; notice = null },
                    label = { SelectableText(name) },
                )
            }
        }
        notice?.let {
            SelectableText(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }
        when (tab) {
            "概要" -> LoadedView(task) { t ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectableText("次の操作", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (canCreate) {
                            Button(enabled = !runBusy, onClick = startRun) {
                                SelectableText(if (runBusy) "開始中…" else "Run を開始")
                            }
                            OutlinedButton(onClick = { tab = "子Task"; pendingOpenTab = "子Task" }) {
                                SelectableText("子 Task を作成")
                            }
                        }
                        OutlinedButton(onClick = { tab = "改変" }) { SelectableText("改変を申請・確認") }
                    }
                    runError?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }

                    SelectableText("Run の状況", style = MaterialTheme.typography.titleSmall)
                    val runRows = runs.value
                    when {
                        runs.error != null -> SelectableText("取得できません: ${runs.error}", style = MaterialTheme.typography.bodySmall)
                        runRows == null -> SelectableText("読み込み中…", style = MaterialTheme.typography.bodySmall)
                        runRows.isEmpty() -> SelectableText(
                            "Run はまだありません。" + (if (canCreate) "「Run を開始」から実行できます。" else ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> {
                            SelectableText(
                                hierarchyRunStatusSummary(runRows),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            runRows.take(5).forEach { run ->
                                Card(
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable { onNavigate(Route.HierarchyRunDetail(activityId, orderId, taskId, run.id)) },
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        SelectableText(
                                            "Run ${run.id.take(8)}",
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        SelectableText(
                                            hierarchyRunStatusLabel(run.status) + " · " + shortTimestamp(run.createdAt),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            if (runRows.size > 5) {
                                TextButton(onClick = { tab = "Run" }) {
                                    SelectableText("ほか ${runRows.size - 5} 件の Run を見る")
                                }
                            }
                        }
                    }

                    SelectableText("子 Task", style = MaterialTheme.typography.titleSmall)
                    val childRows = orderTasks.value
                    when {
                        orderTasks.error != null -> SelectableText("取得できません: ${orderTasks.error}", style = MaterialTheme.typography.bodySmall)
                        childRows == null -> SelectableText("読み込み中…", style = MaterialTheme.typography.bodySmall)
                        childTaskTree.isEmpty() -> SelectableText(
                            "子 Task はありません。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> {
                            val byId = childRows.associateBy { it.id }
                            childTaskTree.take(5).forEach { node ->
                                val child = byId[node.id] ?: return@forEach
                                Card(
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(start = ((node.level - 1).coerceAtLeast(0) * 12).dp)
                                        .clickable { onNavigate(Route.HierarchyTaskDetail(activityId, orderId, child.id)) },
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        SelectableText(child.title, style = MaterialTheme.typography.titleSmall)
                                        SelectableText(
                                            hierarchyTaskStatusLabel(child.status),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            "子Task" -> LoadedList(
                orderTasks,
                emptyText = "子 Task がありません。" + (emptyListHint(canCreate, "子 Task を作成") ?: ""),
                header = {
                    CreateToggle(
                        label = "子 Task を作成",
                        canCreate = canCreate,
                        openSignal = if (pendingOpenTab == "子Task") 1 else 0,
                        onOpened = { pendingOpenTab = null },
                    ) {
                        TaskCreateForm(orderId = orderId, parentTaskId = taskId) {
                            reloadChildren++
                            notice = "子 Task を作成しました。"
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                if (childTaskTree.isEmpty()) {
                    SelectableText("子 Task がありません。")
                } else {
                    val byId = rows.associateBy { it.id }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(childTaskTree, key = { it.id }) { node ->
                            val child = byId[node.id] ?: return@items
                            Card(
                                modifier = Modifier.fillMaxWidth()
                                    .padding(start = ((node.level - 1).coerceAtLeast(0) * 12).dp)
                                    .clickable { onNavigate(Route.HierarchyTaskDetail(activityId, orderId, child.id)) },
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    SelectableText(child.title, style = MaterialTheme.typography.titleSmall)
                                    SelectableText(
                                        hierarchyTaskStatusLabel(child.status),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            "Run" -> LoadedList(
                runs,
                emptyText = "Run がありません。" + (if (canCreate) "「Run を開始」から実行できます。" else ""),
                header = {
                    runs.value?.let { rows ->
                        SelectableText(hierarchyRunStatusSummary(rows), style = MaterialTheme.typography.bodyMedium)
                    }
                    SelectableText(
                        "ログ・Terminal・Diff の表示はバックエンド未配線のためありません。成果物は名前のみです。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (canCreate) {
                        Button(enabled = !runBusy, onClick = startRun) {
                            SelectableText(if (runBusy) "開始中…" else "Run を開始")
                        }
                        runError?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rows, key = { it.id }) { run ->
                        RunCard(
                            run = run,
                            canManage = canCreate,
                            onChanged = { reloadRuns++ },
                            onOpen = { onNavigate(Route.HierarchyRunDetail(activityId, orderId, taskId, run.id)) },
                        )
                    }
                }
            }
            "メッセージ" -> LoadedList(
                messages,
                emptyText = "メッセージはありません。",
                header = {
                    CreateToggle("メッセージを送信", canCreate) {
                        MessageSendForm(senderKind = "TASK", senderId = taskId) {
                            reloadMessages++
                            notice = "メッセージを送信しました。"
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rows, key = { it.id }) { message -> MessageCard(message) }
                }
            }
            "改変" -> LoadedList(
                history,
                emptyText = "改変の履歴はありません。",
                header = {
                    task.value?.let { t ->
                        CreateToggle("改変を要求", canCreate) {
                            ModificationRequestForm(
                                targetKind = "TASK",
                                targetId = taskId,
                                expectedRevision = t.revision,
                                paths = listOf("title", "description", "status"),
                            ) {
                                reloadHistory++
                                notice = "改変を要求しました。"
                            }
                        }
                    }
                    writePermissionHint(canCreate)?.let {
                        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            ) { rows ->
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rows, key = { it.id }) { m ->
                        Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.HierarchyModificationDetail(m.id)) }) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                SelectableText(modificationSummaryText(m), style = MaterialTheme.typography.titleSmall)
                                SelectableText(
                                    hierarchyModificationStatusText(m.status).label + " · " + modificationOriginLabel(m),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                                SelectableText(
                                    modificationActorsText(m),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (m.reason.isNotBlank()) SelectableText(m.reason, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            "依存" -> DepsSection(
                depsKey = taskId,
                load = { ApiClient.getHierarchyTaskDependencies(taskId) },
                onAdd = { ApiClient.addHierarchyTaskDependency(taskId, it) },
                onRemove = { ApiClient.removeHierarchyTaskDependency(taskId, it) },
                canEdit = canCreate,
            )
            "費用" -> LoadedView(costs) { c ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    executorCostTotalRows(c).forEach { row -> DetailRow(row.label, row.value) }
                    if (c.totals.isEmpty()) SelectableText("コスト記録がありません。")
                    SelectableText(
                        EXECUTOR_COST_LIMIT_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (c.costs.isNotEmpty()) {
                        SelectableText("明細 (${c.costs.size} 件)", style = MaterialTheme.typography.titleSmall)
                        c.costs.forEach { entry ->
                            SelectableText(costEntryText(entry), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            "権限" -> Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                LoadedView(task) { t ->
                    val ownerOrder = rememberLoad<ApiHierarchyOrder?>(t.orderId to t.revision) {
                        ApiClient.getHierarchyOrder(t.orderId)
                    }
                    PermsView(
                        domainBinds = emptyList(),
                        scopedBinds = emptyList(),
                        execPerms = t.execPerms,
                        note = "Order の Domain 範囲で検証された実行権限のみ表示。最終判定はサーバー。",
                        bindingsKind = "tasks",
                        targetKind = "TASK",
                        targetId = taskId,
                        parentUnassigned = unassignedParentPerms(ownerOrder.value?.domainBinds.orEmpty(), t.execPerms),
                        parentGranter = "ORDER/${t.orderId}",
                        parentError = ownerOrder.error,
                    )
                }
            }
            else -> SelectableText("不明なタブです。")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RunCard(
    run: ApiHierarchyRun,
    canManage: Boolean,
    onChanged: () -> Unit,
    onOpen: (() -> Unit)? = null,
    showSummary: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    var reloadArtifacts by remember(run.id) { mutableStateOf(0) }
    var busy by remember(run.id) { mutableStateOf(false) }
    var error by remember(run.id) { mutableStateOf<String?>(null) }
    var artifactName by remember(run.id) { mutableStateOf("") }
    // 危険・終端の操作 (停止要求・終了) は確認ダイアログを挟む。
    var confirmAction by remember(run.id) { mutableStateOf<String?>(null) }
    val artifacts = rememberLoad<List<ApiHierarchyArtifact>>(run.id to reloadArtifacts, reloadArtifacts) {
        ApiClient.getHierarchyArtifacts(run.id)
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showSummary) {
                SelectableText(
                    if (onOpen != null) "Run ${run.id.take(8)} を開く" else "Run ${run.id.take(8)}",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier,
                )
                DetailRow("状態", hierarchyRunStatusLabel(run.status))
                DetailRow("開始", shortTimestamp(run.createdAt))
            }
            if (canManage && canStopHierarchyRun(run.status)) {
                // 停止要求 (RUNNING → CANCELLING)。停止完了は exkes の停止確認後 (サーバーの状態機械)。
                OutlinedButton(
                    enabled = !busy,
                    onClick = { confirmAction = "STOP" },
                ) { SelectableText("停止を要求") }
            }
            val finishOptions = hierarchyRunFinishOptions(run.status)
            if (canManage && finishOptions.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    finishOptions.forEach { status ->
                        Button(
                            enabled = !busy,
                            onClick = { confirmAction = status },
                        ) { SelectableText(hierarchyRunFinishActionLabel(status)) }
                    }
                }
            }
            error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
            LoadedList(artifacts, emptyText = "成果物がありません。") { rows ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SelectableText("成果物 (${rows.size} 件・名前のみ)", style = MaterialTheme.typography.titleSmall)
                    rows.forEach { artifact ->
                        SelectableText("成果物: ${artifact.name}", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (canManage) {
                OutlinedTextField(
                    value = artifactName, onValueChange = { artifactName = it; error = null },
                    label = { SelectableText("成果物名") }, modifier = Modifier.fillMaxWidth(),
                    supportingText = { hierarchyArtifactNameError(artifactName.trim())?.let { SelectableText(it) } },
                )
                Button(
                    enabled = !busy && hierarchyArtifactNameError(artifactName.trim()) == null,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                ApiClient.attachHierarchyArtifact(run.id, artifactName.trim())
                                artifactName = ""
                                reloadArtifacts++
                            } catch (e: Exception) {
                                error = loadErrorMessage(e)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { SelectableText(if (busy) "添付中…" else "成果物を添付") }
            }
        }
    }
    val pending = confirmAction
    if (pending != null) {
        val stop = pending == "STOP"
        ReasonDialog(
            title = if (stop) "Run の停止を要求" else "Run を終了",
            message = if (stop) {
                "この Run に停止を要求します (実行中 → 停止要求中)。停止の完了は状態を確認してください。"
            } else {
                "この Run を「${hierarchyRunFinishActionLabel(pending)}」で終了します。終了後は元に戻せません。"
            },
            submitLabel = if (stop) "停止を要求" else hierarchyRunFinishActionLabel(pending),
            reasonLabel = null,
            busy = busy,
            errorText = error,
            onSubmit = {
                busy = true
                error = null
                scope.launch {
                    try {
                        if (stop) ApiClient.stopHierarchyRun(run.id)
                        else ApiClient.finishHierarchyRun(run.id, pending)
                        confirmAction = null
                        onChanged()
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = { if (!busy) confirmAction = null },
        )
    }
}

/** 改変要求の差分表示。対象の現在値と新値を並べ、Revision の一致も見る。閉じたパス集合だけを扱う。 */
@Composable
private fun ModificationTargetDiff(
    targetKind: String,
    targetId: String,
    targetPath: String,
    newValue: String,
    expectedRevision: Long,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SelectableText("差分", style = MaterialTheme.typography.titleMedium)
        when (targetKind) {
            "ACTIVITY" -> {
                val state = rememberLoad(targetId) { ApiClient.getHierarchyActivity(targetId) }
                LoadedView(state) { a ->
                    val current = when (targetPath) {
                        "name" -> a.name
                        "description" -> a.description
                        "status" -> a.status
                        else -> null
                    }
                    ModificationDiffBlock(targetPath, current, newValue, expectedRevision, a.revision)
                }
            }
            "ORDER" -> {
                val state = rememberLoad(targetId) { ApiClient.getHierarchyOrder(targetId) }
                LoadedView(state) { o ->
                    val current = when (targetPath) {
                        "title" -> o.title
                        "description" -> o.description
                        "status" -> o.status
                        else -> null
                    }
                    ModificationDiffBlock(targetPath, current, newValue, expectedRevision, o.revision)
                }
            }
            "TASK" -> {
                val state = rememberLoad(targetId) { ApiClient.getHierarchyTask(targetId) }
                LoadedView(state) { t ->
                    val current = when (targetPath) {
                        "title" -> t.title
                        "description" -> t.description
                        "status" -> t.status
                        else -> null
                    }
                    ModificationDiffBlock(targetPath, current, newValue, expectedRevision, t.revision)
                }
            }
            else -> SelectableText("対象の種別 $targetKind の差分表示は未対応です。")
        }
    }
}

@Composable
private fun ModificationDiffBlock(
    targetPath: String,
    current: String?,
    newValue: String,
    expectedRevision: Long,
    currentRevision: Long,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        modificationDiffRows(targetPath, current, newValue).forEach { row ->
            DetailRow(row.label, row.value)
        }
        DetailRow("Revision の一致", revisionConsistencyText(expectedRevision, currentRevision))
    }
}

/** 改変要求の詳細: diff 表示と承認・適用 (docs/design/19 §4.5)。最終判定はサーバー。 */
@Composable
fun HierarchyModificationScreen(requestId: String) {
    val perms = LocalCallerPermissions.current
    val scope = rememberCoroutineScope()
    val detail = rememberLoad<ApiHierarchyModification>(requestId) { ApiClient.getHierarchyModification(requestId) }
    val revisions = rememberLoad<List<ApiHierarchyModificationRevision>>(requestId) { ApiClient.getHierarchyModificationRevisions(requestId) }
    var busy by remember(requestId) { mutableStateOf(false) }
    var actionError by remember(requestId) { mutableStateOf<String?>(null) }
    var actionDone by remember(requestId) { mutableStateOf<String?>(null) }
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        LoadedView(detail) { m ->
            SelectableText("改変要求", style = MaterialTheme.typography.headlineSmall)
            SelectableText(
                hierarchyModificationStatusText(m.status).label,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectableText(modificationSummaryText(m), style = MaterialTheme.typography.bodyMedium)
            SelectableText(modificationOriginLabel(m), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            DetailRow("対象", hierarchyEntityKindText(m.target.kind))
            DetailRow("要求者", hierarchyEntityKindText(m.requester.kind))
            DetailRow("承認者", hierarchyEntityKindText(m.approver.kind))
            DetailRow("期待 Revision", m.expectedRevision.toString())
            DetailRow("種別", modificationKindLabel(m.modificationKind))
            if (m.targetPath.isNotBlank()) DetailRow("パス", modificationPathLabel(m.targetPath))
            if (m.newValue.isNotBlank()) DetailRow("新値", m.newValue)
            if (m.reason.isNotBlank()) SelectableText(m.reason, style = MaterialTheme.typography.bodyMedium)
            ModificationTargetDiff(
                targetKind = m.target.kind,
                targetId = m.target.id,
                targetPath = m.targetPath,
                newValue = m.newValue,
                expectedRevision = m.expectedRevision,
            )
            // 承認者はサーバが要求作成時に解決した値 (m.approver) をそのまま使う。
            // 状態遷移に合う操作だけを出し、最終判定はサーバー (通常モードの範囲検査・特権の上書き)。
            if (perms.can(GatedOperation.MANAGE_ORDER)) {
                when (m.status) {
                    "REQUESTED" -> {
                        SelectableText(
                            "承認者: " + hierarchyEntityKindText(m.approver.kind) + "（要求時にサーバが解決）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !busy,
                                onClick = {
                                    busy = true
                                    actionError = null
                                    actionDone = null
                                    scope.launch {
                                        try {
                                            ApiClient.decideHierarchyModification(requestId, m.approver.kind, m.approver.id, true)
                                            actionDone = "承認を送信しました。"
                                        } catch (e: Exception) {
                                            actionError = loadErrorMessage(e)
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                            ) { SelectableText("承認を送信") }
                            Button(
                                enabled = !busy,
                                onClick = {
                                    busy = true
                                    actionError = null
                                    actionDone = null
                                    scope.launch {
                                        try {
                                            ApiClient.decideHierarchyModification(requestId, m.approver.kind, m.approver.id, false)
                                            actionDone = "却下を送信しました。"
                                        } catch (e: Exception) {
                                            actionError = loadErrorMessage(e)
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                            ) { SelectableText("却下を送信") }
                        }
                    }
                    "APPROVED" -> Button(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            actionError = null
                            actionDone = null
                            scope.launch {
                                try {
                                    ApiClient.applyHierarchyModification(requestId)
                                    actionDone = "適用を実行しました。"
                                } catch (e: Exception) {
                                    actionError = loadErrorMessage(e)
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) { SelectableText("適用を実行") }
                    else -> SelectableText(
                        "この改変要求は「${hierarchyModificationStatusText(m.status).label}」のため、承認・却下・適用の操作はありません。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            actionError?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
            actionDone?.let { SelectableText(it) }
        }
        SelectableText("決定履歴", style = MaterialTheme.typography.titleMedium)
        LoadedList(revisions, emptyText = "履歴がありません。") { rows ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                rows.forEach { rev ->
                    SelectableText("${rev.seq}: ${rev.fromStatus} → ${rev.toStatus} (${rev.at})")
                }
            }
        }
    }
}
