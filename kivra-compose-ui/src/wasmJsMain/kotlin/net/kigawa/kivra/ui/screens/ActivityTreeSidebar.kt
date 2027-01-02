package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.ActivityTreeRow
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.TOUCH_TARGET_MIN_DP
import net.kigawa.kivra.ui.activityStatusLabel
import net.kigawa.kivra.ui.activityTreeRows
import net.kigawa.kivra.ui.activityTypeColor
import net.kigawa.kivra.ui.activityTypeDisplayLabel
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiOperationContext
import net.kigawa.kivra.ui.api.ApiHierarchyActivity

/**
 * Activities コンテキストの左の Activity Tree (確定 UI 仕様)。
 * Root Operation から再帰的に並べ、種別の色 (USER 青 / AI 紫 / SYSTEM オレンジ) と状態を出す。
 * 行を選ぶと中央の Activity 画面 (詳細) を開く。
 *
 * 選択中の行は背景色で示し、通常モードの操作主体 (選択中の User Activity) には「操作中」を付ける。
 * 名前は 20 文字で切らず、1 行に収まらない分は省略記号で示す (選択すると詳細で全文を読める)。
 */
@Composable
internal fun ActivityTreeSidebar(selectedId: String?, onNavigate: (Route) -> Unit) {
    // 操作コンテキスト (通常の User Activity / 特権) が変わったら前の木を残さず読み直す。
    val contextKey = if (ApiOperationContext.isPrivileged) "privileged"
    else "normal:${ApiOperationContext.selectedActivityId.orEmpty()}"
    val actingId = if (ApiOperationContext.isPrivileged) null else ApiOperationContext.selectedActivityId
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
            activityTreeRows(rows).forEach { row ->
                ActivityTreeItem(
                    row = row,
                    selected = selectedId == row.activity.id,
                    acting = actingId == row.activity.id,
                    onNavigate = onNavigate,
                )
            }
        }
    }
}

@Composable
private fun ActivityTreeItem(row: ActivityTreeRow, selected: Boolean, acting: Boolean, onNavigate: (Route) -> Unit) {
    val level = row.level.coerceAtMost(6)
    val background = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
    Row(
        modifier = Modifier.fillMaxWidth()
            .padding(start = (level * 10).dp, bottom = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(background)
            .defaultMinSize(minHeight = TOUCH_TARGET_MIN_DP.dp)
            .clickable { onNavigate(Route.ActivityDetail(row.activity.id)) }
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("●", color = activityTypeColor(row.activity.type), style = MaterialTheme.typography.bodySmall)
        Column(modifier = Modifier.padding(start = 6.dp).weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SelectableText(
                    row.activity.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (acting) {
                    Box(
                        modifier = Modifier.padding(start = 4.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.primary)
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    ) {
                        Text(
                            "操作中",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                }
            }
            SelectableText(
                "${activityTypeDisplayLabel(row.activity.type)} · ${activityStatusLabel(row.activity.status)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
