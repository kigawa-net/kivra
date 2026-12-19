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
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.ActingKind
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.LocalActingIdentity
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiPlan
import net.kigawa.kivra.ui.api.ApiPlanInvitation
import net.kigawa.kivra.ui.invitationStatusLabel
import net.kigawa.kivra.ui.planStatusLabel
import net.kigawa.kivra.ui.planTypeLabel

/** 一覧の絞り込み (docs/design/21 §2.2)。操作主体 (Identity Selector) がある Activity のときだけ出す。 */
private const val SCOPE_ALL = "all"
private const val SCOPE_PENDING = "pending"
private const val SCOPE_JOINED = "joined"
private const val SCOPE_MINE = "mine"

/**
 * 計画の一覧 (`#/plans`, docs/design/21 §2.2)。
 *
 * Plan は親を持たない独立した計画空間なので、プロジェクトの下には置かない。
 * 操作主体が Activity のときは、その Activity としての見え方 (招待待ち / 参加中 / 作成した) で絞り込める。
 * 招待待ちは行の「応答」から `#/invitations/<id>` を開く (docs/design/23 の主体確認に進む)。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlansScreen(onNavigate: (Route) -> Unit) {
    var reload by remember { mutableStateOf(0) }
    val loaded = rememberLoad<List<ApiPlan>>(reload) { ApiClient.getPlans() }
    var statusFilter by remember { mutableStateOf<String?>(null) }
    var scope by remember { mutableStateOf(SCOPE_ALL) }
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    val acting = LocalActingIdentity.current
    val subject = if (acting.kind == ActingKind.ACTIVITY) acting.id else null

    // Activity 主体のときだけ、招待待ちと参加中を引く (docs/design/21 §2.5 の「招待待ちはバッジ」)。
    val invitations: Loaded<List<ApiPlanInvitation>>? = if (subject != null) {
        rememberLoad("invitations" to subject to reload) { ApiClient.getPlanInvitationsFor(subject) }
    } else {
        null
    }
    val participating: Loaded<List<ApiPlan>>? = if (subject != null) {
        rememberLoad("participating" to subject to reload) { ApiClient.getPlansWithPlanner(subject) }
    } else {
        null
    }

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
            if (subject != null) {
                val pendingPlanIds = invitations?.value?.map { it.planId }?.toSet() ?: emptySet()
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    scopeChip("すべて (${plans.size})", scope == SCOPE_ALL) { scope = SCOPE_ALL }
                    scopeChip(
                        "招待待ち (${invitations?.value?.size ?: 0})",
                        scope == SCOPE_PENDING,
                    ) { scope = SCOPE_PENDING }
                    scopeChip(
                        "参加中 (${participating?.value?.size ?: "…"})",
                        scope == SCOPE_JOINED,
                    ) { scope = SCOPE_JOINED }
                    scopeChip(
                        "作成した (${plans.count { it.createdBy == subject }})",
                        scope == SCOPE_MINE,
                    ) { scope = SCOPE_MINE }
                }
                if (scope == SCOPE_PENDING && invitations?.error != null) {
                    SelectableText(
                        "招待の読み込みに失敗: ${invitations.error}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            val scoped = when (scope) {
                SCOPE_PENDING -> plans.filter { it.id in (invitations?.value?.map { p -> p.planId } ?: emptyList()) }
                SCOPE_JOINED -> participating?.value ?: emptyList()
                SCOPE_MINE -> plans.filter { it.createdBy == subject }
                else -> plans
            }
            val statuses = remember(scoped) { scoped.map { it.status }.distinct().sorted() }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 8.dp),
            ) {
                FilterChip(
                    selected = statusFilter == null,
                    onClick = { statusFilter = null },
                    label = { SelectableText("すべて (${scoped.size})") },
                )
                statuses.forEach { status ->
                    val count = scoped.count { it.status == status }
                    FilterChip(
                        selected = statusFilter == status,
                        onClick = { statusFilter = if (statusFilter == status) null else status },
                        label = { SelectableText("${planStatusLabel(status)} ($count)") },
                    )
                }
            }
            val shown = scoped.filter { statusFilter == null || it.status == statusFilter }
            if (shown.isEmpty()) {
                SelectableText(
                    when (scope) {
                        SCOPE_PENDING -> "招待待ちの計画はありません。"
                        SCOPE_JOINED -> "参加中の計画はありません。"
                        SCOPE_MINE -> "作成した計画はありません。"
                        else -> "この状態の計画はありません。"
                    },
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(shown, key = { it.id }) { plan ->
                        val invitation = invitations?.value?.firstOrNull { it.planId == plan.id }
                        PlanRow(
                            plan = plan,
                            invitation = invitation,
                            onClick = { onNavigate(Route.PlanDetail(plan.id)) },
                            onOpenInvitation = { invitation?.let { onNavigate(Route.PlanInvitation(it.id)) } },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun scopeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { SelectableText(label) })
}

/** 一覧の 1 行。名前・種別・状態・更新時刻。行を押すと Plan ワークスペースを開く。招待待ちは応答の入口も持つ。 */
@Composable
private fun PlanRow(plan: ApiPlan, invitation: ApiPlanInvitation?, onClick: () -> Unit, onOpenInvitation: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SelectableText(plan.name, style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (invitation != null) {
                        SelectableText(
                            invitationStatusLabel(invitation.status),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    SelectableText(
                        planStatusLabel(plan.status),
                        style = MaterialTheme.typography.labelMedium,
                        color = planStatusColor(plan.status),
                    )
                }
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
            if (invitation != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                    OutlinedButton(onClick = onOpenInvitation) { SelectableText("招待に応える") }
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
