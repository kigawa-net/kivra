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
import net.kigawa.kivra.ui.LocalProjects
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiPlan
import net.kigawa.kivra.ui.api.ApiPlanInvitation
import net.kigawa.kivra.ui.hierarchyEntityKindText
import net.kigawa.kivra.ui.invitationStatusLabel
import net.kigawa.kivra.ui.planStatusLabel
import net.kigawa.kivra.ui.planTypeLabel
import net.kigawa.kivra.ui.unlistedPendingInvitations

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
    val subject = if (acting.kind == ActingKind.ACTIVITY && acting.id.isNotBlank()) acting.id else null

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
        loaded.error?.let {
            SelectableText(
                "計画の読み込みに失敗: $it",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        val plans = loaded.value
        if (plans == null) {
            if (loaded.error == null) {
                SelectableText("読み込み中…", style = MaterialTheme.typography.bodySmall)
            }
            return@Column
        }
        // 通常モードの /api/plans は作成者/Planner の Plan だけを返す。招待されただけの Plan は
        // 招待一覧から補って「招待に応える」を出せるようにする (docs/design/21 §2.5)。
        val pendingInvitations = unlistedPendingInvitations(invitations?.value.orEmpty(), plans)
        if (subject != null) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 4.dp),
            ) {
                scopeChip("すべて (${plans.size + pendingInvitations.size})", scope == SCOPE_ALL) { scope = SCOPE_ALL }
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
            invitations?.error?.let { error ->
                SelectableText(
                    "招待の読み込みに失敗: $error",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            participating?.error?.let { error ->
                SelectableText(
                    "参加中の計画の読み込みに失敗: $error",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        val pendingPlanIds = invitations?.value?.map { it.planId }?.toSet() ?: emptySet()
        val scoped = when (scope) {
            SCOPE_PENDING -> plans.filter { it.id in pendingPlanIds }
            SCOPE_JOINED -> participating?.value ?: emptyList()
            SCOPE_MINE -> plans.filter { it.createdBy == subject }
            else -> plans
        }
        val scopedInvitations = when (scope) {
            SCOPE_ALL, SCOPE_PENDING -> pendingInvitations
            else -> emptyList()
        }
        val statuses = remember(scoped) { scoped.map { it.status }.distinct().sorted() }
        if (scoped.isNotEmpty() && (statuses.size > 1 || statusFilter != null)) {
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
        }
        val shown = scoped.filter { statusFilter == null || it.status == statusFilter }
        val shownInvitations = if (statusFilter == null) scopedInvitations else emptyList()
        if (shown.isEmpty() && shownInvitations.isEmpty()) {
            SelectableText(
                when (scope) {
                    SCOPE_PENDING -> "招待待ちの計画はありません。"
                    SCOPE_JOINED -> "参加中の計画はありません。"
                    SCOPE_MINE -> "作成した計画はありません。"
                    else -> "計画がありません。「計画を作成」から始めてください。"
                },
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(shown, key = { it.id }) { plan ->
                    val invitation = invitations?.value?.firstOrNull { it.planId == plan.id && it.status == "PENDING" }
                    PlanRow(
                        plan = plan,
                        invitation = invitation,
                        onClick = { onNavigate(Route.PlanDetail(plan.id)) },
                        onOpenInvitation = { invitation?.let { onNavigate(Route.PlanInvitation(it.id)) } },
                    )
                }
                items(shownInvitations, key = { "invitation-${it.id}" }) { invitation ->
                    PendingInvitationRow(invitation) { onNavigate(Route.PlanInvitation(invitation.id)) }
                }
            }
        }
    }
}

/** 参加前の招待待ち。Plan 本体はまだ読めない (通常モード) ので、認可された Plan 名と ID だけを出して応答画面へ導く。 */
@Composable
private fun PendingInvitationRow(invitation: ApiPlanInvitation, onOpen: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SelectableText(
                    invitation.planName?.takeIf { it.isNotBlank() } ?: "招待待ちの計画",
                    style = MaterialTheme.typography.titleMedium,
                )
                SelectableText(
                    invitationStatusLabel(invitation.status),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            invitation.invitedBy?.let {
                SelectableText(
                    "招待元: ${hierarchyEntityKindText(it.kind)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                OutlinedButton(onClick = onOpen) { SelectableText("招待に応える") }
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
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SelectableText(
                    planTypeLabel(plan.type),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val projects = LocalProjects.current
                plan.targetProjectId?.let { id ->
                    val name = projects.firstOrNull { it.projectId == id }?.name
                    if (name != null) {
                        SelectableText(
                            "対象: $name",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (plan.description.isNotBlank()) {
                SelectableText(
                    plan.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
