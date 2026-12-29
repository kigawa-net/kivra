package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiHierarchyRun
import net.kigawa.kivra.ui.hierarchyRunStatusLabel

/**
 * Hierarchy Run 詳細 (確定 UI 仕様): 状態 (CANCELLING を含む)・成果物・停止/終了の操作。
 * ログはバックエンド未配線のため、その旨を出す (固定のサンプル値は置かない)。
 */
@Composable
fun HierarchyRunDetailScreen(
    activityId: String,
    orderId: String,
    taskId: String,
    runId: String,
    onNavigate: (Route) -> Unit,
) {
    var reload by remember(runId) { mutableStateOf(0) }
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    val runs = rememberLoad<List<ApiHierarchyRun>>(taskId to reload) { ApiClient.getHierarchyRuns(taskId) }
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(onClick = { onNavigate(Route.HierarchyTaskDetail(activityId, orderId, taskId)) }) {
            SelectableText("Task へ戻る")
        }
        LoadedView(runs) { rows ->
            val run = rows.firstOrNull { it.id == runId }
            if (run == null) {
                SelectableText("Run が見つかりません。")
                return@LoadedView
            }
            SelectableText("Run", style = MaterialTheme.typography.headlineSmall)
            DetailRow("ID", run.id)
            DetailRow("状態", hierarchyRunStatusLabel(run.status))
            DetailRow("Task", taskId)
            RunCard(run = run, canManage = canManage, onChanged = { reload++ })
            SelectableText("ログ", style = MaterialTheme.typography.titleSmall)
            SelectableText(
                "ログの取得はバックエンド未配線のためありません (状態と成果物のみ表示)。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
