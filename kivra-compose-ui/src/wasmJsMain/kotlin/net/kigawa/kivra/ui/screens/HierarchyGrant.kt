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
import net.kigawa.kivra.ui.api.ApiHierarchyPerm
import net.kigawa.kivra.ui.bindingPermsText
import net.kigawa.kivra.ui.grantSourceKind
import net.kigawa.kivra.ui.grantSourcePerms
import net.kigawa.kivra.ui.parsePermLines
import net.kigawa.kivra.ui.permCoverageRows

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
    // 付与元の保有権限 (Domain / Scoped) を読み、要求した権限が covers されるかを表示する。
    val granter = rememberLoad(granterKind to granterId) {
        when (granterKind) {
            "ACTIVITY" -> ApiClient.getHierarchyActivity(granterId).let { it.domainBinds to it.scopedBinds }
            "ORDER" -> ApiClient.getHierarchyOrder(granterId).let { it.domainBinds to it.scopedBinds }
            else -> emptyList<ApiHierarchyPerm>() to emptyList()
        }
    }
    val source = granter.value?.let { grantSourcePerms(assignment, it.first, it.second) }
    val parsed = parsePermLines(permsText)
    val coverage = if (source != null && parsed.second == null) permCoverageRows(source, parsed.first) else emptyList()
    val uncovered = coverage.filter { !it.covered }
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
        // 付与元の権限と要求行の関係 (docs/design/19 §4.4)。最終判定はサーバー。
        when {
            granter.error != null -> SelectableText(
                "付与元の権限を取得できません: ${granter.error}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            source != null -> {
                SelectableText(
                    "付与元の保有権限 (${grantSourceKind(assignment)}): " +
                        if (source.isEmpty()) "なし" else bindingPermsText(source),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (parsed.second == null && parsed.first.isNotEmpty()) {
                    uncovered.forEach { row ->
                        SelectableText(
                            "親から未割当 (付与元が保持していない): " + bindingPermsText(listOf(row.requested)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (uncovered.isEmpty()) {
                        SelectableText(
                            "範囲: 付与元の権限でカバー (${coverage.size} 件)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
        result?.let { SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy && uncovered.isEmpty(),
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
