package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.ActivityTreeRow
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.TOUCH_TARGET_MIN_DP
import net.kigawa.kivra.ui.activityTreeRows
import net.kigawa.kivra.ui.activityTypeColor
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiOperationContext
import net.kigawa.kivra.ui.api.ApiHierarchyActivity

/**
 * Activities コンテキストの左の Activity Tree (確定 UI 仕様)。
 * Root Operation から再帰的に並べ、種別の色 (USER 青 / AI 紫 / SYSTEM オレンジ) と状態を出す。
 * 行を選ぶと中央の Activity 画面 (詳細) を開く。
 */
@Composable
internal fun ActivityTreeSidebar(selectedId: String?, onNavigate: (Route) -> Unit) {
    // 操作コンテキスト (通常の User Activity / 特権) が変わったら前の木を残さず読み直す。
    val contextKey = if (ApiOperationContext.isPrivileged) "privileged"
    else "normal:${ApiOperationContext.selectedActivityId.orEmpty()}"
    val activities = rememberLoad<List<ApiHierarchyActivity>>("tree:$contextKey") {
        ApiClient.getHierarchyActivities()
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        Text(
            text = "Activity Tree",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
        LoadedList(activities, emptyText = "Activity がありません。") { rows ->
            activityTreeRows(rows).forEach { row -> ActivityTreeItem(row, selectedId == row.activity.id, onNavigate) }
        }
    }
}

@Composable
private fun ActivityTreeItem(row: ActivityTreeRow, selected: Boolean, onNavigate: (Route) -> Unit) {
    val level = row.level.coerceAtMost(6)
    Row(
        modifier = Modifier.fillMaxWidth()
            .padding(start = (level * 10).dp)
            .defaultMinSize(minHeight = TOUCH_TARGET_MIN_DP.dp)
            .clickable { onNavigate(Route.ActivityDetail(row.activity.id)) }
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("●", color = activityTypeColor(row.activity.type), style = MaterialTheme.typography.bodySmall)
        Column(modifier = Modifier.padding(start = 6.dp)) {
            SelectableText(
                row.activity.name.take(20),
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
            )
            SelectableText(
                "${row.activity.type} · ${row.activity.status}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
