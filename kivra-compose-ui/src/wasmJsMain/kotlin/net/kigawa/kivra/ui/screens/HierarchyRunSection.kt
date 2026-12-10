package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.HIERARCHY_RUN_FINISH_OPTIONS
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiHierarchyRun
import net.kigawa.kivra.ui.api.ApiSession
import net.kigawa.kivra.ui.canFinishHierarchyRun
import net.kigawa.kivra.ui.hierarchyArtifactNameError
import net.kigawa.kivra.ui.hierarchyRunStatusLabel
import net.kigawa.kivra.ui.hierarchyRunStatusSummary
import net.kigawa.kivra.ui.loadFailureText
import net.kigawa.kivra.ui.submitBlocked

/**
 * Task の実行 (TaskRun) の一覧・開始・終端・成果物の添付。
 * ログ・Terminal・Diff の API は無いため、状態と成果物名だけを扱う。最終判定はサーバー。
 */
@Composable
internal fun HierarchyTaskRunSection(
    taskId: String,
    runs: Loaded<List<ApiHierarchyRun>>,
    onChanged: () -> Unit,
) {
    val perms = LocalCallerPermissions.current
    val canManage = perms.can(GatedOperation.MANAGE_HIERARCHY)
    val scope = rememberCoroutineScope()
    var runBusy by remember(taskId) { mutableStateOf(false) }
    var runError by remember(taskId) { mutableStateOf<String?>(null) }

    SelectableText("Runs", style = MaterialTheme.typography.titleSmall)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        LoadedList(runs, emptyText = "Run はありません。") { rows ->
        SelectableText(hierarchyRunStatusSummary(rows), style = MaterialTheme.typography.bodyMedium)
        SelectableText(
            "ログ・Terminal・Diff の表示はバックエンド未配線のためありません。成果物は名前のみです。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (canManage) {
            OutlinedButton(
                enabled = !runBusy && !ApiSession.expired,
                onClick = {
                    if (submitBlocked(runBusy, ApiSession.expired)) return@OutlinedButton
                    runBusy = true
                    runError = null
                    scope.launch {
                        try {
                            ApiClient.startHierarchyRun(taskId)
                            onChanged()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val api = e as? net.kigawa.kivra.ui.api.ApiException
                            runError = loadFailureText(api?.status, api?.detail)
                        } finally {
                            runBusy = false
                        }
                    }
                },
            ) { SelectableText("Run を開始") }
            runError?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(rows, key = { it.id }) { run -> HierarchyRunCard(run, canManage, onChanged) }
        }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HierarchyRunCard(run: ApiHierarchyRun, canManage: Boolean, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    var reloadArtifacts by remember(run.id) { mutableStateOf(0) }
    var busy by remember(run.id) { mutableStateOf(false) }
    var error by remember(run.id) { mutableStateOf<String?>(null) }
    var artifactName by remember(run.id) { mutableStateOf("") }
    val artifacts = rememberLoad("hart:${run.id}", reload = reloadArtifacts) {
        ApiClient.getHierarchyArtifacts(run.id)
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText(run.id, style = MaterialTheme.typography.titleSmall)
            DetailRow("状態", hierarchyRunStatusLabel(run.status))
            DetailRow("開始", run.createdAt)
            if (canManage && canFinishHierarchyRun(run.status)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HIERARCHY_RUN_FINISH_OPTIONS.forEach { status ->
                        Button(
                            enabled = !busy && !ApiSession.expired,
                            onClick = {
                                if (submitBlocked(busy, ApiSession.expired)) return@Button
                                busy = true
                                error = null
                                scope.launch {
                                    try {
                                        ApiClient.finishHierarchyRun(run.id, status)
                                        onChanged()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        val api = e as? net.kigawa.kivra.ui.api.ApiException
                                        error = loadFailureText(api?.status, api?.detail)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { SelectableText(status) }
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
                    singleLine = true,
                    supportingText = { hierarchyArtifactNameError(artifactName.trim())?.let { SelectableText(it) } },
                )
                Button(
                    enabled = !busy && !ApiSession.expired && hierarchyArtifactNameError(artifactName.trim()) == null,
                    onClick = {
                        if (submitBlocked(busy, ApiSession.expired)) return@Button
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                ApiClient.attachHierarchyArtifact(run.id, artifactName.trim())
                                artifactName = ""
                                reloadArtifacts++
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                val api = e as? net.kigawa.kivra.ui.api.ApiException
                                error = loadFailureText(api?.status, api?.detail)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { SelectableText("成果物を添付") }
            }
        }
    }
}
