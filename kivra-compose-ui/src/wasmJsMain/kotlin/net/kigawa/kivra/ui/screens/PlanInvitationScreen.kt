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
import net.kigawa.kivra.ui.LocalActingIdentity
import net.kigawa.kivra.ui.actingMatches
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.NavDestination
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiException
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiPlan
import net.kigawa.kivra.ui.api.ApiPlanInvitation
import net.kigawa.kivra.ui.api.ApiPlanRevision
import net.kigawa.kivra.ui.hierarchyEntityKindText
import net.kigawa.kivra.ui.invitationStatusLabel
import net.kigawa.kivra.ui.planTypeLabel
import net.kigawa.kivra.ui.shortTimestamp

/**
 * Revision 詳細 (`#/plans/<planId>/revisions/<revisionId>`, docs/design/21 §2.5)。
 * 共有のための URL。内容は Revisions タブと同じ表示で、計画へ戻る入口を持つ。
 */
@Composable
fun PlanRevisionScreen(planId: String, revisionId: String, onNavigate: (Route) -> Unit) {
    val plan = rememberLoad<ApiPlan>(planId) { ApiClient.getPlan(planId) }
    val revisions = rememberLoad<List<ApiPlanRevision>>(planId) { ApiClient.getPlanRevisions(planId) }
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        TextButton(onClick = { onNavigate(Route.PlanDetail(planId)) }) { SelectableText("← 計画に戻る") }
        LoadedView(plan) { source ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SelectableText(source.name, style = MaterialTheme.typography.headlineSmall)
                SelectableText(
                    planTypeLabel(source.type),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        LoadedView(revisions) { rows ->
            val revision = rows.firstOrNull { it.id == revisionId }
            if (revision == null) {
                SelectableText(
                    "指定の Revision はこの計画にありません。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                val isActive = revision.id == plan.value?.activeRevisionId
                val creator = rememberLoad<ApiHierarchyActivity?>(revision.createdBy) {
                    ApiClient.getHierarchyActivity(revision.createdBy)
                }
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    SelectableText(
                        "Revision ${revision.revision}" + if (isActive) "（評価中）" else "",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SelectableText(
                            "提案者 ${creator.value?.name ?: "参加者"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SelectableText(
                            shortTimestamp(revision.createdAt),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (revision.rationale.isNotBlank()) {
                        SelectableText("根拠: ${revision.rationale}", style = MaterialTheme.typography.bodyMedium)
                    }
                    DefinitionView(revision.definition)
                }
            }
        }
    }
}

/** 招待の応答 (`#/invitations/<invitationId>`, docs/design/21 §2.5)。通知からの入口。 */
@Composable
fun PlanInvitationScreen(invitationId: String, onNavigate: (Route) -> Unit) {
    val invitation = rememberLoad<ApiPlanInvitation>(invitationId) { ApiClient.getPlanInvitation(invitationId) }
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("計画への招待", style = MaterialTheme.typography.headlineSmall)
        error?.let {
            SelectableText(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        LoadedView(invitation) { inv ->
            val activity = rememberLoad<ApiHierarchyActivity?>(inv.activityId) {
                ApiClient.getHierarchyActivity(inv.activityId)
            }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    overviewRow("Plan", inv.planName?.takeIf { it.isNotBlank() } ?: "計画")
                    overviewRow("招待された Activity", activity.value?.name ?: "Activity")
                    overviewRow("招待者", inv.invitedBy?.let { hierarchyEntityKindText(it.kind) } ?: "—")
                    overviewRow("状態", invitationStatusLabel(inv.status))
                    when {
                        inv.status != "PENDING" -> SelectableText(
                            "この招待はすでに応答済みです (${invitationStatusLabel(inv.status)})。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        !canManage -> SelectableText(
                            "応答には書き込みの権限 (ORDER_MANAGE) が必要です。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> {
                            val allowed = actingMatches(LocalActingIdentity.current, inv.activityId)
                            if (!allowed) {
                                SelectableText(
                                    "応答は ${activity.value?.name ?: "招待された Activity"} として行います (ヘッダーの「操作:」で切り替えてください)。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    busy = true
                                    error = null
                                    scope.launch {
                                        try {
                                            ApiClient.acceptPlanInvitation(inv.planId, invitationId, actingActivityId = inv.activityId)
                                            onNavigate(Route.PlanDetail(inv.planId))
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: ApiException) {
                                            error = "承諾できませんでした: ${e.detail}"
                                        } catch (e: Exception) {
                                            error = "承諾できませんでした (通信エラー)"
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                enabled = !busy && allowed,
                            ) { SelectableText("承諾して計画を開く") }
                            OutlinedButton(
                                onClick = {
                                    busy = true
                                    error = null
                                    scope.launch {
                                        try {
                                            ApiClient.declinePlanInvitation(inv.planId, invitationId, inv.activityId)
                                            onNavigate(Route.Page(NavDestination.Plans))
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: ApiException) {
                                            error = "辞退できませんでした: ${e.detail}"
                                        } catch (e: Exception) {
                                            error = "辞退できませんでした (通信エラー)"
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                enabled = !busy && allowed,
                            ) { SelectableText("辞退") }
                            }
                        }
                    }
                }
            }
        }
    }
}

