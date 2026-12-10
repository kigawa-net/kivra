package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.activityOverviewRows
import net.kigawa.kivra.ui.ENTITY_STATUS_NOTE
import net.kigawa.kivra.ui.orderOverviewRows
import net.kigawa.kivra.ui.ORDER_ACCEPTANCE_NOTE
import net.kigawa.kivra.ui.taskOverviewRows
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiHierarchyMessage
import net.kigawa.kivra.ui.api.ApiHierarchyOrder
import net.kigawa.kivra.ui.api.ApiHierarchyTask
import net.kigawa.kivra.ui.messageEdges

/**
 * Activity 一覧 (docs/design/19 §3・§4.1)。
 * Control Center の入口。Activity Tree のリスト・グラフ表示。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActivitiesScreen(onNavigate: (Route) -> Unit) {
    var listReload by remember { mutableStateOf(0) }
    var view by remember { mutableStateOf("list") }
    var mode by remember { mutableStateOf("structure") }
    var commTarget by remember { mutableStateOf<String?>(null) }
    val loaded = rememberLoad(Unit, reload = listReload) { ApiClient.getHierarchyActivities() }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("Activity", style = MaterialTheme.typography.headlineSmall)
        SelectableText(
            "自律的に活動する組織の起点。一覧から Activity を選び、子・Order・Task をたどる。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = view == "list", onClick = { view = "list" }, label = { SelectableText("リスト") })
            FilterChip(selected = view == "graph", onClick = { view = "graph" }, label = { SelectableText("グラフ") })
            if (view == "graph") {
                FilterChip(selected = mode == "structure", onClick = { mode = "structure" }, label = { SelectableText("構成") })
                FilterChip(selected = mode == "execution", onClick = { mode = "execution" }, label = { SelectableText("実行中") })
                FilterChip(selected = mode == "messages", onClick = { mode = "messages" }, label = { SelectableText("通信") })
            }
        }
        Spacer(Modifier.height(8.dp))
        if (view == "graph") {
            androidx.compose.foundation.layout.Column(modifier = Modifier.fillMaxWidth().weight(1f)) {
                LoadedList(loaded, emptyText = "Activity がありません。") { activities ->
                    val ids = activities.map { it.id }.toSet()
                    val target = commTarget?.takeIf { it in ids } ?: activities.firstOrNull { it.parentId == null }?.id
                    val edgeMessages: Loaded<List<ApiHierarchyMessage>> = if (mode == "messages" && target != null) {
                        rememberLoad("hmsg:$target") { ApiClient.getHierarchyMessages("ACTIVITY", target) }
                    } else Loaded()
                    val highlight = if (mode == "messages") {
                        edgeMessages.value?.let { messageEdges(it, ids) } ?: emptyList()
                    } else emptyList()
                    if (mode == "messages" && target != null) {
                        SelectableText(
                            "太線は通信経路 (送信→受信)。対象を選ぶとその Activity 宛ての Message から辺を作る。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            activities.take(12).forEach { a ->
                                FilterChip(
                                    selected = target == a.id,
                                    onClick = { commTarget = a.id },
                                    label = { SelectableText(a.name.ifBlank { a.id }.take(12)) },
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                    }
                    ActivityGraphCanvas(
                        activities = activities,
                        dimInactive = mode == "execution",
                        highlightEdges = highlight,
                        onOpenActivity = { onNavigate(Route.ActivityDetail(it)) },
                    )
                }
            }
        } else {
            LoadedList(loaded, emptyText = "Activity がありません。") { activities ->
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(activities, key = { it.id }) { activity ->
                        ActivityCard(activity, onNavigate)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        HierarchyActivityCreateCard(parentId = null) {
            listReload += 1
            onNavigate(Route.ActivityDetail(it))
        }
    }
}

@Composable
internal fun ActivityCard(activity: ApiHierarchyActivity, onNavigate: (Route) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.ActivityDetail(activity.id)) }) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText(activity.name.ifBlank { activity.id }, style = MaterialTheme.typography.titleMedium)
            StatusBadgeInfo(activity.status)
            SelectableText(
                "種別: ${activity.type} / revision: ${activity.revision}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Activity 詳細 (docs/design/19 §4)。
 * 中央タブ: Children / Orders / (Messages・Perms は API 追加後に拡張)。
 */
@Composable
fun ActivityDetailScreen(activityId: String, onNavigate: (Route) -> Unit) {
    var tab by remember(activityId) { mutableStateOf("overview") }
    val activity = rememberLoad(activityId) { ApiClient.getHierarchyActivity(activityId) }
    val children = rememberLoad("children:$activityId") { ApiClient.getHierarchyActivities(activityId) }
    val orders = rememberLoad("orders:$activityId") { ApiClient.getHierarchyOrders(activityId) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        activity.error?.let {
            SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error)
        }
        val current = activity.value
        if (current == null && activity.error == null) {
            SelectableText("読み込み中…")
            return@Column
        }
        if (current == null) return@Column
        SelectableText(current.name.ifBlank { current.id }, style = MaterialTheme.typography.headlineSmall)
        StatusBadgeInfo(current.status)
        DetailRow("種別", current.type)
        DetailRow("revision", current.revision.toString())
        if (current.description.isNotBlank()) DetailRow("説明", current.description)
        Spacer(Modifier.height(8.dp))
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = tab == "overview", onClick = { tab = "overview" }, label = { SelectableText("Overview") })
            FilterChip(selected = tab == "children", onClick = { tab = "children" }, label = { SelectableText("Children") })
            FilterChip(selected = tab == "orders", onClick = { tab = "orders" }, label = { SelectableText("Orders") })
            FilterChip(selected = tab == "messages", onClick = { tab = "messages" }, label = { SelectableText("Messages") })
            FilterChip(selected = tab == "perms", onClick = { tab = "perms" }, label = { SelectableText("Perms") })
            FilterChip(selected = tab == "mods", onClick = { tab = "mods" }, label = { SelectableText("改変") })
        }
        Spacer(Modifier.height(8.dp))
        when (tab) {
            "overview" -> {
                activityOverviewRows(current, children.value?.size, orders.value?.size).forEach { row ->
                    DetailRow(row.label, row.value)
                }
                if (current.description.isNotBlank()) DetailRow("説明", current.description)
                SelectableText(
                    ENTITY_STATUS_NOTE,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            "children" -> {
                HierarchyActivityCreateCard(parentId = current.id) {
                    onNavigate(Route.ActivityDetail(it))
                }
                Spacer(Modifier.height(8.dp))
                LoadedList(children, emptyText = "子 Activity はありません。") { list ->
                    ChildActivityList(list, onNavigate)
                }
            }
            "orders" -> {
                HierarchyOrderCreateCard(activityId = current.id) {
                    onNavigate(Route.HierarchyOrderDetail(current.id, it))
                }
                Spacer(Modifier.height(8.dp))
                LoadedList(orders, emptyText = "Order はありません。") { list ->
                    ChildOrderList(current.id, list, onNavigate)
                }
            }
            "messages" -> HierarchyMessagesSection(
                recipientKind = "ACTIVITY",
                recipientId = current.id,
                senderKind = "ACTIVITY",
                senderId = current.id,
            )
            "perms" -> HierarchyPermsNote(current.operationKind)
            else -> HierarchyModificationSection(
                targetKind = "ACTIVITY",
                targetId = current.id,
                expectedRevision = current.revision,
            )
        }
    }
}

@Composable
private fun ChildActivityList(list: List<ApiHierarchyActivity>, onNavigate: (Route) -> Unit) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(list, key = { it.id }) { child -> ActivityCard(child, onNavigate) }
    }
}

@Composable
private fun ChildOrderList(activityId: String, list: List<ApiHierarchyOrder>, onNavigate: (Route) -> Unit) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(list, key = { it.id }) { order ->
            Card(modifier = Modifier.fillMaxWidth().clickable {
                onNavigate(Route.HierarchyOrderDetail(activityId, order.id))
            }) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SelectableText(order.title.ifBlank { order.id }, style = MaterialTheme.typography.titleMedium)
                    StatusBadgeInfo(order.status)
                }
            }
        }
    }
}

/**
 * Hierarchy Order 詳細。子 Order は一覧に出ない (list API が activityId 単位のため、子は後続)。
 * Task の一覧を出す。
 */
@Composable
fun HierarchyOrderDetailScreen(activityId: String, orderId: String, onNavigate: (Route) -> Unit) {
    var tab by remember(orderId) { mutableStateOf("overview") }
    val order = rememberLoad(orderId) { ApiClient.getHierarchyOrder(orderId) }
    val tasks = rememberLoad("tasks:$orderId") { ApiClient.getHierarchyTasks(orderId) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        order.error?.let {
            SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error)
        }
        val current = order.value
        if (current == null && order.error == null) {
            SelectableText("読み込み中…")
            return@Column
        }
        if (current == null) return@Column
        SelectableText(current.title.ifBlank { current.id }, style = MaterialTheme.typography.headlineSmall)
        StatusBadgeInfo(current.status)
        DetailRow("revision", current.revision.toString())
        if (current.description.isNotBlank()) DetailRow("説明", current.description)
        Spacer(Modifier.height(8.dp))
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = tab == "overview", onClick = { tab = "overview" }, label = { SelectableText("Overview") })
            FilterChip(selected = tab == "tasks", onClick = { tab = "tasks" }, label = { SelectableText("Tasks") })
            FilterChip(selected = tab == "messages", onClick = { tab = "messages" }, label = { SelectableText("Messages") })
            FilterChip(selected = tab == "mods", onClick = { tab = "mods" }, label = { SelectableText("改変") })
        }
        Spacer(Modifier.height(8.dp))
        when (tab) {
            "overview" -> {
                orderOverviewRows(current, tasks.value?.size, null).forEach { row ->
                    DetailRow(row.label, row.value)
                }
                SelectableText(
                    "$ENTITY_STATUS_NOTE $ORDER_ACCEPTANCE_NOTE",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            "tasks" -> {
                HierarchyTaskCreateCard(orderId = current.id) {
                    onNavigate(Route.HierarchyTaskDetail(activityId, orderId, it))
                }
                Spacer(Modifier.height(8.dp))
                LoadedList(tasks, emptyText = "Task はありません。") { list ->
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(list, key = { it.id }) { task -> HierarchyTaskCard(activityId, orderId, task, onNavigate) }
                    }
                }
            }
            "messages" -> HierarchyMessagesSection(
                recipientKind = "ORDER",
                recipientId = current.id,
                senderKind = "ORDER",
                senderId = current.id,
            )
            else -> HierarchyModificationSection(
                targetKind = "ORDER",
                targetId = current.id,
                expectedRevision = current.revision,
            )
        }
    }
}

@Composable
internal fun HierarchyTaskCard(activityId: String, orderId: String, task: ApiHierarchyTask, onNavigate: (Route) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable {
        onNavigate(Route.HierarchyTaskDetail(activityId, orderId, task.id))
    }) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText(task.title.ifBlank { task.id }, style = MaterialTheme.typography.titleMedium)
            StatusBadgeInfo(task.status)
        }
    }
}

/** Hierarchy Task 詳細。実行ログ・成果物 (TaskRun/Artifact) の route は未提供のため、基本情報のみ。 */
@Composable
fun HierarchyTaskDetailScreen(taskId: String) {
    var tab by remember(taskId) { mutableStateOf("overview") }
    var runsReload by remember(taskId) { mutableStateOf(0) }
    val task = rememberLoad(taskId) { ApiClient.getHierarchyTask(taskId) }
    val runs = rememberLoad("hruns:$taskId", reload = runsReload) { ApiClient.getHierarchyRuns(taskId) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        task.error?.let {
            SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error)
        }
        val current = task.value
        if (current == null && task.error == null) {
            SelectableText("読み込み中…")
            return@Column
        }
        if (current == null) return@Column
        SelectableText(current.title.ifBlank { current.id }, style = MaterialTheme.typography.headlineSmall)
        StatusBadgeInfo(current.status)
        if (current.description.isNotBlank()) DetailRow("説明", current.description)
        Spacer(Modifier.height(8.dp))
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = tab == "overview", onClick = { tab = "overview" }, label = { SelectableText("Overview") })
            FilterChip(selected = tab == "runs", onClick = { tab = "runs" }, label = { SelectableText("Runs") })
            FilterChip(selected = tab == "messages", onClick = { tab = "messages" }, label = { SelectableText("Messages") })
        }
        Spacer(Modifier.height(8.dp))
        when (tab) {
            "overview" -> {
                // 子 Task の一覧 API は無いため件数は取得できない (null →「取得できません」)。
                taskOverviewRows(current, null, runs.value?.size).forEach { row ->
                    DetailRow(row.label, row.value)
                }
                SelectableText(
                    ENTITY_STATUS_NOTE,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            "runs" -> HierarchyTaskRunSection(
                taskId = current.id,
                runs = runs,
                onChanged = { runsReload += 1 },
            )
            else -> HierarchyMessagesSection(
                recipientKind = "TASK",
                recipientId = current.id,
                senderKind = "TASK",
                senderId = current.id,
            )
        }
    }
}
