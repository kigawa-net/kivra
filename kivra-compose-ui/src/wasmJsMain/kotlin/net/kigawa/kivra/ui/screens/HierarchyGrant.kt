package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.parsePermLines

/** 付与の対象種別 (割当種別から決まる)。 */
private fun grantTargetKind(assignment: String): String = when (assignment) {
    "ACTIVITY_TO_CHILD_DOMAIN", "ACTIVITY_TO_CHILD_SCOPED" -> "ACTIVITY"
    "ACTIVITY_TO_OWN_ORDER_DOMAIN", "ACTIVITY_TO_OWN_ORDER_SCOPED" -> "ORDER"
    "ORDER_TO_CHILD_DOMAIN", "ORDER_TO_CHILD_SCOPED" -> "ORDER"
    "ORDER_TO_OWN_TASK_EXEC" -> "TASK"
    else -> ""
}

/** 付与元の種別で選べる割当種別。Task からの付与はサーバーが拒否するため出さない。 */
internal fun grantAssignments(granterKind: String): List<String> = when (granterKind) {
    "ACTIVITY" -> listOf(
        "ACTIVITY_TO_CHILD_DOMAIN",
        "ACTIVITY_TO_CHILD_SCOPED",
        "ACTIVITY_TO_OWN_ORDER_DOMAIN",
        "ACTIVITY_TO_OWN_ORDER_SCOPED",
    )
    "ORDER" -> listOf("ORDER_TO_CHILD_DOMAIN", "ORDER_TO_CHILD_SCOPED", "ORDER_TO_OWN_TASK_EXEC")
    else -> emptyList()
}

/** 対象の現在の Revision。grant の CAS に使う (取得できなければ null)。 */
internal suspend fun hierarchyRevision(kind: String, id: String): Long? = try {
    when (kind) {
        "ACTIVITY" -> ApiClient.getHierarchyActivity(id).revision
        "ORDER" -> ApiClient.getHierarchyOrder(id).revision
        "TASK" -> ApiClient.getHierarchyTask(id).revision
        else -> null
    }
} catch (e: Exception) {
    null
}

/**
 * 付与フォーム (docs/design/19 §4.4)。割当種別・対象 ID・権限行を入力し、対象の現在 Revision で CAS する。
 * 範囲検証 (親子関係・部分集合) はサーバーが行い、UI は空入力だけを弾く。
 */
@Composable
internal fun GrantForm(granterKind: String, granterId: String, onGranted: () -> Unit) {
    val options = remember(granterKind) { grantAssignments(granterKind) }
    if (options.isEmpty()) return
    val scope = rememberCoroutineScope()
    var assignment by remember(granterId) { mutableStateOf(options.first()) }
    var targetId by remember(granterId) { mutableStateOf("") }
    var permsText by remember(granterId) { mutableStateOf("") }
    var busy by remember(granterId) { mutableStateOf(false) }
    var error by remember(granterId) { mutableStateOf<String?>(null) }
    var result by remember(granterId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectableText(
            "付与: $granterKind/$granterId。対象は割当種別で決まる。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OptionDropdown("割当種別", options, assignment) { assignment = it; error = null }
        OutlinedTextField(
            value = targetId, onValueChange = { targetId = it; error = null },
            label = { SelectableText("対象の ID (${grantTargetKind(assignment)})") },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = permsText, onValueChange = { permsText = it; error = null },
            label = { SelectableText("権限 (1行1件: resource: action1,action2 | constraint)") },
            placeholder = { SelectableText("repo: read,write | branch=main") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
        )
        result?.let { SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy,
            onClick = {
                val (perms, permError) = parsePermLines(permsText)
                val invalid = when {
                    targetId.isBlank() -> "対象の ID を入力してください。"
                    permError != null -> permError
                    perms.isEmpty() -> "権限を1件以上入力してください。"
                    else -> null
                }
                if (invalid != null) {
                    error = invalid
                    return@Button
                }
                busy = true
                error = null
                result = null
                scope.launch {
                    try {
                        val kind = grantTargetKind(assignment)
                        val revision = hierarchyRevision(kind, targetId.trim())
                        if (revision == null) {
                            error = "対象を読めませんでした (ID を確認してください)。"
                            return@launch
                        }
                        ApiClient.grantHierarchyBinding(
                            granterKind = granterKind,
                            granterId = granterId,
                            targetKind = kind,
                            targetId = targetId.trim(),
                            assignment = assignment,
                            execPerms = perms,
                            expectedRevision = revision,
                        )
                        result = "付与しました。"
                        targetId = ""
                        permsText = ""
                        onGranted()
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText("付与する") }
    }
}
