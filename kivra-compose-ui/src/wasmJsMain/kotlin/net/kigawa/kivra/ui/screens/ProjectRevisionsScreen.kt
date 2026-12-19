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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.NavDestination
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiPlanProjectRevision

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
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("履歴", style = MaterialTheme.typography.headlineSmall)
        SelectableText(
            "この Project の確定済み計画による変更。各行は Plan の確定 Revision と 1 対 1 に対応する。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LoadedList(loaded, emptyText = "Revision がありません。計画 (Plan) の適用で作られます。") { rows ->
            RevisionRows(projectId, rows, onNavigate)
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
