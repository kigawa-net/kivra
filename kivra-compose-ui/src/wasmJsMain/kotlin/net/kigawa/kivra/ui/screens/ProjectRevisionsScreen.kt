package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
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
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.NavDestination
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiException
import net.kigawa.kivra.ui.api.ApiPlanAuditEvent
import net.kigawa.kivra.ui.api.ApiPlanProject
import net.kigawa.kivra.ui.api.ApiPlanProjectRevision
import net.kigawa.kivra.ui.projectStatusLabel
import net.kigawa.kivra.ui.projectStatusTargets

/**
 * Project の Revision 履歴 (`#/projects/<id>/revisions`, docs/design/20 §10, docs/design/21 §2.5)。
 *
 * ここに載るのは Plan の確定によって作られた Revision だけである。Plan を経ずに作られた既存の
 * `projects` 行は Revision を持たないため、空でも誤りではない。
 */
@Composable
fun ProjectRevisionsScreen(projectId: String, onNavigate: (Route) -> Unit) {
    var reload by remember(projectId) { mutableStateOf(0) }
    val loaded = rememberLoad<List<ApiPlanProjectRevision>>(projectId to reload) {
        ApiClient.getPlanProjectRevisions(projectId)
    }
    val audit = rememberLoad<List<ApiPlanAuditEvent>>(projectId to reload) {
        ApiClient.getPlanProjectAudit(projectId)
    }
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("履歴", style = MaterialTheme.typography.headlineSmall)
        SelectableText(
            "この Project の確定済み計画による変更。各行は Plan の確定 Revision と 1 対 1 に対応する。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (canManage) {
            OutlinedButton(
                onClick = { onNavigate(Route.PlanReplan(projectId)) },
                modifier = Modifier.padding(top = 4.dp),
            ) {
                SelectableText("この Project を再計画 (REPLAN)")
            }
        }
        ProjectStatusSection(projectId, reload = { reload += 1 })
        LoadedList(loaded, emptyText = "Revision がありません。計画 (Plan) の適用で作られます。") { rows ->
            RevisionRows(projectId, rows, onNavigate)
        }
        // 監査ログ (docs/design/24-plan-audit.md)。生成・改変・状態変更の理由を追記専用で残す。新しい順。
        SelectableText(
            "監査ログ",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 12.dp),
        )
        LoadedList(audit, emptyText = "監査イベントはまだありません。") { events ->
            events.sortedWith(
                compareByDescending<ApiPlanAuditEvent> { it.occurredAt }.thenByDescending { it.id },
            ).forEach { event -> AuditEventRow(event) }
        }
    }
}

/**
 * Project の状態とその変更 (`POST /api/plan-projects/{id}/status`、docs/design/20 §14 / docs/design/21 §3-7)。
 *
 * 状態は Plan の確定と対になる概念なので履歴のページに置く。移せる先はサーバの遷移表と一致するが、
 * 最終判定はサーバ (`WRONG_STATUS`)。運用者 (ORDER_MANAGE) だけが出せる。
 * Plan を経ない既存行でも状態は変えられる (Revision は増えない)。
 */
@Composable
private fun ProjectStatusSection(projectId: String, reload: () -> Unit) {
    var reloadKey by remember(projectId) { mutableStateOf(0) }
    val project = rememberLoad<ApiPlanProject>(projectId to reloadKey) { ApiClient.getPlanProject(projectId) }
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    val scope = rememberCoroutineScope()
    var busy by remember(projectId) { mutableStateOf(false) }
    var error by remember(projectId) { mutableStateOf<String?>(null) }

    LoadedView(project) { p ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SelectableText("状態", style = MaterialTheme.typography.titleSmall)
                SelectableText(
                    projectStatusLabel(p.status),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (p.status == "CANCELLED" || p.status == "ARCHIVED") {
                        MaterialTheme.colorScheme.outline
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
            if (p.currentRevisionId == null) {
                SelectableText(
                    "Plan を経ずに作られた行 (Revision 無し)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        error?.let {
            SelectableText(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (canManage) {
            val targets = projectStatusTargets(p.status)
            if (targets.isEmpty()) {
                SelectableText(
                    "これ以上移れる状態はありません。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    targets.forEach { target ->
                        FilterChip(
                            selected = false,
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    error = null
                                    try {
                                        ApiClient.changePlanProjectStatus(projectId, target)
                                        reloadKey++
                                        reload()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: ApiException) {
                                        error = "状態の変更ができませんでした: ${e.detail}"
                                    } catch (e: Exception) {
                                        error = "状態の変更ができませんでした (通信エラー)"
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            label = { SelectableText(projectStatusLabel(target)) },
                        )
                    }
                }
            }
        } else {
            SelectableText(
                "状態の変更は運用者の操作です。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RevisionRows(projectId: String, rows: List<ApiPlanProjectRevision>, onNavigate: (Route) -> Unit) {
    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
        rows.forEach { revision ->
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    .clickable { onNavigate(Route.ProjectRevision(projectId, revision.id)) },
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        SelectableText(
                            "Revision ${revision.revision}" +
                                (if (revision.previousRevisionId == null) " (初回)" else ""),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        SelectableText(
                            revision.createdAt,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SelectableText(
                            "定義: ${revision.definition.name}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        SelectableText(
                            "Plan ${revision.sourcePlanId.take(8)}… / Rev ${revision.sourcePlanRevisionId.take(8)}…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Project Revision の詳細 (`#/projects/<id>/revisions/<revisionId>`)。
 * 確定した定義と、由来の Plan Revision (`Route.PlanRevision`) への入口。
 */
@Composable
fun ProjectRevisionDetailScreen(projectId: String, revisionId: String, onNavigate: (Route) -> Unit) {
    val loaded = rememberLoad<List<ApiPlanProjectRevision>>(projectId to revisionId) {
        ApiClient.getPlanProjectRevisions(projectId)
    }
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        TextButton(onClick = { onNavigate(Route.ProjectPage(projectId, NavDestination.Revisions)) }) {
            SelectableText("← 履歴に戻る")
        }
        LoadedView(loaded) { rows ->
            val revision = rows.firstOrNull { it.id == revisionId }
            if (revision == null) {
                SelectableText(
                    "指定の Revision はこの Project にありません。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    SelectableText(
                        "Revision ${revision.revision}" + (if (revision.previousRevisionId == null) " (初回)" else ""),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SelectableText(
                            "由来 Plan ${revision.sourcePlanId.take(8)}…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SelectableText(
                            "由来 Plan Revision ${revision.sourcePlanRevisionId.take(8)}…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    DefinitionView(revision.definition)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
                        Button(onClick = {
                            onNavigate(Route.PlanRevision(revision.sourcePlanId, revision.sourcePlanRevisionId))
                        }) { SelectableText("由来の Plan Revision を開く") }
                        HistoryBackButton(projectId, onNavigate)
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryBackButton(projectId: String, onNavigate: (Route) -> Unit) {
    Button(onClick = { onNavigate(Route.ProjectPage(projectId, NavDestination.Revisions)) }) {
        SelectableText("履歴に戻る")
    }
}
