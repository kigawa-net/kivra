package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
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
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiPlan
import net.kigawa.kivra.ui.planStatusLabel
import net.kigawa.kivra.ui.planTypeLabel

/**
 * 計画の一覧 (`#/plans`, docs/design/21 §2.2)。
 * Plan は親を持たない独立した計画空間なので、プロジェクトの下には置かない。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlansScreen(onNavigate: (Route) -> Unit) {
    var reload by remember { mutableStateOf(0) }
    val loaded = rememberLoad<List<ApiPlan>>(reload) { ApiClient.getPlans() }
    var filter by remember { mutableStateOf<String?>(null) }
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("計画", style = MaterialTheme.typography.headlineSmall)
        SelectableText(
            "Plan は親を持たない計画の空間。確定すると Project が作られ、再計画もここから始める。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (canManage) {
            Button(onClick = { onNavigate(Route.PlanNew) }, modifier = Modifier.padding(top = 8.dp)) {
                SelectableText("計画を作成")
            }
        }
        LoadedList(loaded, emptyText = "計画がありません。「計画を作成」から始めてください。") { plans ->
            val statuses = remember(plans) { plans.map { it.status }.distinct().sorted() }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 8.dp),
            ) {
                FilterChip(
                    selected = filter == null,
                    onClick = { filter = null },
                    label = { SelectableText("すべて (${plans.size})") },
                )
                statuses.forEach { status ->
                    val count = plans.count { it.status == status }
                    FilterChip(
                        selected = filter == status,
                        onClick = { filter = if (filter == status) null else status },
                        label = { SelectableText("${planStatusLabel(status)} ($count)") },
                    )
                }
            }
            val shown = plans.filter { filter == null || it.status == filter }
            if (shown.isEmpty()) {
                SelectableText("この状態の計画はありません。")
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(shown, key = { it.id }) { plan ->
                        PlanRow(plan) { onNavigate(Route.PlanDetail(plan.id)) }
                    }
                }
            }
        }
    }
}

/** 一覧の 1 行。名前・種別・状態・更新時刻。行を押すと Plan ワークスペースを開く。 */
@Composable
private fun PlanRow(plan: ApiPlan, onClick: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SelectableText(plan.name, style = MaterialTheme.typography.titleMedium)
                SelectableText(
                    planStatusLabel(plan.status),
                    style = MaterialTheme.typography.labelMedium,
                    color = planStatusColor(plan.status),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SelectableText(
                    planTypeLabel(plan.type),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SelectableText(
                    "PLAN ${plan.id.take(8)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                plan.targetProjectId?.let {
                    SelectableText(
                        "対象 PRJ ${it.take(8)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** 状態の色。失敗と確定済みは目立たせ、終端は落ち着く。 */
@Composable
internal fun planStatusColor(status: String): androidx.compose.ui.graphics.Color = when (status) {
    "APPLY_FAILED" -> MaterialTheme.colorScheme.error
    "FINALIZED", "APPLIED" -> MaterialTheme.colorScheme.primary
    "CANCELLED", "ARCHIVED" -> MaterialTheme.colorScheme.outline
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
