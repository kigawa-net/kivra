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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import net.kigawa.kivra.ui.PlanAction
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiException
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiPlan
import net.kigawa.kivra.ui.api.ApiPlanAuditEvent
import net.kigawa.kivra.ui.api.ApiPlanCosts
import net.kigawa.kivra.ui.api.ApiPlanCostTotal
import net.kigawa.kivra.ui.api.ApiPlanDefinition
import net.kigawa.kivra.ui.api.ApiPlanInvitation
import net.kigawa.kivra.ui.api.ApiPlanJudgements
import net.kigawa.kivra.ui.api.ApiPlanMessage
import net.kigawa.kivra.ui.api.ApiPlanPlanner
import net.kigawa.kivra.ui.api.ApiPlanPlannerContext
import net.kigawa.kivra.ui.api.ApiPlanProject
import net.kigawa.kivra.ui.api.ApiPlanProjectRevision
import net.kigawa.kivra.ui.api.ApiPlanRevision
import net.kigawa.kivra.ui.canDiscuss
import net.kigawa.kivra.ui.canInvitePlan
import net.kigawa.kivra.ui.agreementRuleLabel
import net.kigawa.kivra.ui.agreementRuleNote
import net.kigawa.kivra.ui.agreementRuleSatisfied
import net.kigawa.kivra.ui.canJudgeAsPlanner
import net.kigawa.kivra.ui.canSpeakInDiscussion
import net.kigawa.kivra.ui.canProposeRevision
import net.kigawa.kivra.ui.formatPlanCostTotals
import net.kigawa.kivra.ui.invitationStatusLabel
import net.kigawa.kivra.ui.judgementVerdictLabel
import net.kigawa.kivra.ui.planActionLabel
import net.kigawa.kivra.ui.planAuditActionLabel
import net.kigawa.kivra.ui.planActions
import net.kigawa.kivra.ui.planStatusLabel
import net.kigawa.kivra.ui.planStatusNote
import net.kigawa.kivra.ui.planTypeLabel
import net.kigawa.kivra.ui.plannerStatusLabel
import net.kigawa.kivra.ui.projectStatusLabel
import net.kigawa.kivra.ui.replanTargetNote

private val PLAN_TABS = listOf("概要", "Planners", "Invitations", "Discussion", "Proposal", "Decision", "History", "Apply")

/**
 * Plan ワークスペース (`#/plans/<planId>`, docs/design/21 §2.2)。
 *
 * タブはローカル状態 (URL は変えない)。画面の操作は [planActions] (サーバの遷移表と対) で出し、
 * 最終判定はサーバが行う。確定 ([PlanAction.FINALIZE]) と適用 ([PlanAction.APPLY]) は分ける (§12)。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlanDetailScreen(planId: String, onNavigate: (Route) -> Unit) {
    var reload by remember(planId) { mutableStateOf(0) }
    var tab by remember(planId) { mutableStateOf(PLAN_TABS.first()) }
    var writeError by remember(planId) { mutableStateOf<String?>(null) }
    var notice by remember(planId) { mutableStateOf<String?>(null) }
    var inviteOpen by remember(planId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)

    val plan = rememberLoad<ApiPlan>(planId to reload) { ApiClient.getPlan(planId) }
    val planners = rememberLoad<List<ApiPlanPlanner>>(planId to reload) { ApiClient.getPlanPlanners(planId) }
    val invitations = rememberLoad<List<ApiPlanInvitation>>(planId to reload) { ApiClient.getPlanInvitations(planId) }
    val revisions = rememberLoad<List<ApiPlanRevision>>(planId to reload) { ApiClient.getPlanRevisions(planId) }
    val discussion = rememberLoad<List<ApiPlanMessage>>(planId to reload) { ApiClient.getPlanMessages(planId) }
    val audit = rememberLoad<List<ApiPlanAuditEvent>>(planId to reload) { ApiClient.getPlanAudit(planId) }
    val costs = rememberLoad<ApiPlanCosts>(planId to reload) { ApiClient.getPlanCosts(planId) }
    val activities: Loaded<List<ApiHierarchyActivity>> = if (inviteOpen || canProposeRevision(plan.value?.status ?: "")) {
        rememberLoad(planId to inviteOpen) { ApiClient.getHierarchyActivities() }
    } else {
        Loaded()
    }

    /** Planner から対応 Activity を引く (本人操作の `X-Acting-Activity` に使う、docs/design/23)。 */
    val activityOfPlanner: Map<String, String> = planners.value?.associate { it.id to it.activityId } ?: emptyMap()

    // 本人操作は、ヘッダの主体 (選択中の Identity) と対象の Activity が一致するときだけ出せる (docs/design/23)。
    val acting = LocalActingIdentity.current
    fun canActAs(subjectActivityId: String?): Boolean = actingMatches(acting, subjectActivityId)

    /** 書き込み 1 件。成功は読み直し、失敗は文言を残す (入力は消さない)。 */
    fun write(label: String, block: suspend () -> Unit) {
        scope.launch {
            writeError = null
            notice = null
            try {
                block()
                reload++
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                writeError = "$label できませんでした: ${e.detail}"
            } catch (e: Exception) {
                writeError = "$label できませんでした (通信エラー)"
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        LoadedView(plan) { p ->
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                SelectableText(p.name, style = MaterialTheme.typography.headlineSmall)
                SelectableText(
                    planStatusLabel(p.status),
                    style = MaterialTheme.typography.titleMedium,
                    color = planStatusColor(p.status),
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SelectableText(
                    "PLAN ${p.id.take(12)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SelectableText(
                    planTypeLabel(p.type),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            planStatusNote(p.status)?.let {
                SelectableText(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (p.description.isNotBlank()) {
                SelectableText(p.description, style = MaterialTheme.typography.bodyMedium)
            }

            writeError?.let {
                SelectableText(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            notice?.let {
                SelectableText(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 8.dp),
            ) {
                PLAN_TABS.forEach { name ->
                    FilterChip(
                        selected = tab == name,
                        onClick = { tab = name },
                        label = { SelectableText(name) },
                    )
                }
            }

            // 状態ごとの操作 (docs/design/21 §2.3)。招待は Planners タブのフォームを開く。
            val actions = planActions(p.status)
            if (actions.isNotEmpty() && canManage) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    actions.forEach { action ->
                        PlanActionButton(
                            plan = p,
                            action = action,
                            enabled = action != PlanAction.FINALIZE || p.activeRevisionId != null,
                            onClick = {
                                when (action) {
                                    PlanAction.INVITE -> {
                                        tab = "Planners"
                                        inviteOpen = true
                                    }
                                    PlanAction.OPEN_REVIEW -> write("レビューへ") {
                                        ApiClient.openPlanReview(planId)
                                    }
                                    PlanAction.BACK_TO_PLANNING -> write("計画へ戻す") {
                                        ApiClient.changePlanStatus(planId, "PLANNING")
                                    }
                                    PlanAction.RESUME_REVIEWING -> write("レビューへ戻す") {
                                        ApiClient.changePlanStatus(planId, "REVIEWING")
                                    }
                                    PlanAction.FINALIZE -> {
                                        val revisionId = p.activeRevisionId
                                        if (revisionId != null) write("確定") { ApiClient.finalizePlan(planId, revisionId) }
                                    }
                                    PlanAction.APPLY -> write("適用") {
                                        val reply = ApiClient.applyPlan(planId)
                                        notice = if (reply.created) {
                                            "Project を作成しました (PRJ ${reply.projectId.take(8)}…、Revision ${reply.revision})"
                                        } else {
                                            "同じ確定 Plan の再適用です。既存の Project を返しました (Revision ${reply.revision})"
                                        }
                                    }
                                    PlanAction.SUSPEND -> write("一時停止") {
                                        ApiClient.changePlanStatus(planId, "SUSPENDED")
                                    }
                                    PlanAction.CANCEL -> write("取り消し") {
                                        ApiClient.changePlanStatus(planId, "CANCELLED")
                                    }
                                    PlanAction.ARCHIVE -> write("アーカイブ") {
                                        ApiClient.changePlanStatus(planId, "ARCHIVED")
                                    }
                                }
                            },
                        )
                    }
                }
            } else if (actions.isNotEmpty() && !canManage) {
                SelectableText(
                    "操作には書き込みの権限 (ORDER_MANAGE) が必要です。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            when (tab) {
                "概要" -> PlanOverviewTab(p, planners.value, revisions.value, costs.value?.total)
                "Planners" -> PlanPlannersTab(
                    plan = p,
                    planners = planners,
                    activities = activities,
                    inviteOpen = inviteOpen,
                    onInviteOpenChange = { inviteOpen = it },
                    canManage = canManage,
                    canActAs = ::canActAs,
                    onInvite = { activityId -> write("招待") { ApiClient.invitePlanPlanner(planId, activityId) } },
                    onLeave = { plannerId ->
                        write("離脱") { ApiClient.leavePlanPlanner(planId, plannerId, activityOfPlanner[plannerId]) }
                    },
                    onRemove = { plannerId -> write("参加解除") { ApiClient.removePlanPlanner(planId, plannerId) } },
                    costs = costs.value,
                    onRecordCost = { plannerId, amountMinor, note ->
                        write("費用の記録") { ApiClient.recordPlanPlannerCost(planId, plannerId, amountMinor, note = note) }
                    },
                    reloadKey = reload,
                    onAddMemory = { plannerId, content ->
                        write("メモの追加") {
                            ApiClient.addPlanMemory(planId, plannerId, content, activityOfPlanner[plannerId])
                        }
                    },
                )
                "Invitations" -> PlanInvitationsTab(
                    invitations = invitations,
                    canManage = canManage,
                    canActAs = ::canActAs,
                    onAccept = { invitation ->
                        write("承諾") { ApiClient.acceptPlanInvitation(planId, invitation.id, actingActivityId = invitation.activityId) }
                    },
                    onDecline = { invitation ->
                        write("辞退") { ApiClient.declinePlanInvitation(planId, invitation.id, invitation.activityId) }
                    },
                    onRevoke = { invitation ->
                        write("招待の取り消し") { ApiClient.revokePlanInvitation(planId, invitation.id) }
                    },
                )
                "Discussion" -> PlanDiscussionTab(
                    plan = p,
                    discussion = discussion,
                    planners = planners.value,
                    canManage = canManage,
                    canActAs = ::canActAs,
                    activityOfPlanner = activityOfPlanner,
                    onSend = { sender, recipient, content ->
                        write("送信") {
                            ApiClient.sendPlanMessage(planId, sender, content, recipient, activityOfPlanner[sender])
                        }
                    },
                )
                "Proposal" -> PlanRevisionsTab(
                    plan = p,
                    revisions = revisions,
                    planners = planners.value,
                    activities = activities.value,
                    canManage = canManage,
                    canActAs = ::canActAs,
                    activityOfPlanner = activityOfPlanner,
                    onNavigate = onNavigate,
                    onPropose = { plannerId, definition, rationale ->
                        write("提案") {
                            ApiClient.addPlanRevision(planId, plannerId, definition, rationale, activityOfPlanner[plannerId])
                        }
                    },
                )
                "Decision" -> PlanReviewTab(
                    plan = p,
                    revisions = revisions.value,
                    planners = planners.value,
                    canManage = canManage,
                    canActAs = ::canActAs,
                    reloadKey = reload,
                    onJudge = { revisionId, plannerId, verdict, comment ->
                        write("判断の記録") {
                            ApiClient.judgePlanRevision(
                                planId,
                                revisionId,
                                plannerId,
                                verdict,
                                comment,
                                activityOfPlanner[plannerId],
                            )
                        }
                    },
                )
                "History" -> PlanHistoryTab(plan = p, revisions = revisions, audit = audit, onNavigate = onNavigate)
                "Apply" -> PlanApplyTab(plan = p, onNavigate = onNavigate)
            }
        }
    }
}

/** 状態ごとの 1 操作 (docs/design/21 §2.3 の表)。 */
@Composable
private fun PlanActionButton(
    plan: ApiPlan,
    action: PlanAction,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Button(onClick = onClick, enabled = enabled) {
        SelectableText(planActionLabel(action))
    }
    if (action == PlanAction.FINALIZE && plan.activeRevisionId == null) {
        SelectableText(
            "確定には Active Revision が必要です",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Discussion: 議論の送信 (docs/design/22)。確定以降は読み取りだけ。 */
@Composable
private fun PlanDiscussionTab(
    plan: ApiPlan,
    discussion: Loaded<List<ApiPlanMessage>>,
    planners: List<ApiPlanPlanner>?,
    canManage: Boolean,
    canActAs: (String?) -> Boolean,
    activityOfPlanner: Map<String, String>,
    onSend: (sender: String, recipient: String?, content: String) -> Unit,
) {
    val speakers = planners?.filter { canSpeakInDiscussion(it.status) } ?: emptyList()
    Column {
        if (canManage && canDiscuss(plan.status) && speakers.isNotEmpty()) {
            var sender by remember(plan.id) { mutableStateOf(speakers.first().id) }
            val senderId = sender.takeIf { it in speakers.map { p -> p.id } } ?: speakers.first().id
            var recipient by remember(plan.id) { mutableStateOf<String?>(null) }
            var content by remember(plan.id) { mutableStateOf("") }
            OptionPicker(
                label = "送信者 (Planner)",
                options = speakers.map { it.id to it.activityId + (it.role?.let { r -> " ($r)" } ?: "") },
                selected = senderId,
                onSelect = { sender = it ?: senderId },
                enabled = true,
            )
            val recipientOptions = buildList<Pair<String?, String>> {
                add(null to "全 Planner")
                speakers.filter { it.id != senderId }.forEach { add(it.id to it.activityId) }
            }
            OptionPicker(
                label = "宛先",
                options = recipientOptions,
                selected = recipient,
                onSelect = { recipient = it },
                enabled = true,
            )
            OutlinedTextField(
                value = content,
                onValueChange = { content = it },
                label = { SelectableText("発言") },
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            )
            // 送信は送信する Planner の本人操作 (docs/design/23)。
            val speakable = canActAs(activityOfPlanner[senderId])
            Button(
                onClick = {
                    if (content.isNotBlank()) {
                        onSend(senderId, recipient, content.trim())
                        content = ""
                    }
                },
                enabled = content.isNotBlank() && speakable,
            ) { SelectableText("送信") }
            if (!speakable) {
                SelectableText(
                    "発言は選んだ Planner の Activity として行います (ヘッダの「操作:」で切り替え)。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (canManage && speakers.isEmpty()) {
            SelectableText(
                "発言できる Planner がいません。Planners タブから招待してください。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (canManage) {
            SelectableText(
                "この計画は確定済みです。議論は読み取りのみになります。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LoadedList(discussion, emptyText = "まだ議論はありません。") { rows ->
            rows.forEach { message ->
                Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            SelectableText(
                                message.senderPlannerId.take(12) + " → " +
                                    (message.recipientPlannerId?.take(12) ?: "全員"),
                                style = MaterialTheme.typography.labelMedium,
                            )
                            SelectableText(
                                message.createdAt,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        SelectableText(message.content, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

/** 概要: Plan の主要な項目。 */
@Composable
private fun PlanOverviewTab(
    plan: ApiPlan,
    planners: List<ApiPlanPlanner>?,
    revisions: List<ApiPlanRevision>?,
    costs: List<ApiPlanCostTotal>?,
) {
    val active = revisions?.firstOrNull { it.id == plan.activeRevisionId }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        overviewRow("種別", planTypeLabel(plan.type))
        // 合意形成ルール (docs/design/29-agreement-rule.md)。既定は記録のみ。
        overviewRow("合意形成", agreementRuleLabel(plan.agreementRule))
        overviewRow("作成 Activity", plan.createdBy)
        plan.targetProjectId?.let { overviewRow("対象 Project", it) }
        val baseRevisionId = plan.baseProjectRevisionId
        when {
            baseRevisionId != null -> overviewRow("基準 Revision", baseRevisionId)
            // 基準が無い REPLAN は Revision を持たない既存 Project の初回 Replan (docs/design/28)。
            plan.type == "REPLAN" -> overviewRow("基準 Revision", "なし (適用で Revision 1 を作る)")
        }
        overviewRow("Active Revision", active?.let { "Revision ${it.revision} (${it.id.take(12)}…)" } ?: "未作成")
        overviewRow("Planner", planners?.let { "${it.count { p -> p.status != "LEFT" && p.status != "REMOVED" }} 人参加" } ?: "読み込み中")
        // 計画策定費用 (docs/design/25-plan-cost.md)。未取得は「読み込み中」、記録なしは「未記録」。
        overviewRow("計画策定費用", costs?.let { formatPlanCostTotals(it) } ?: "読み込み中")
        overviewRow("更新", plan.updatedAt)
        plan.appliedProjectId?.let { overviewRow("作られた Project", it) }
    }
}

@Composable
internal fun overviewRow(label: String, value: String) {
    // 狭い幅ではラベルと値を折り返して縦に近い形にする (横に溢れない)。
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SelectableText(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 4.dp),
        )
        SelectableText(value, style = MaterialTheme.typography.bodySmall)
    }
}

/** Planners: 参加者の一覧と招待・離脱・解除 (§7.2 離脱しても履歴は残す)。 */
@Composable
private fun PlanPlannersTab(
    plan: ApiPlan,
    planners: Loaded<List<ApiPlanPlanner>>,
    activities: Loaded<List<ApiHierarchyActivity>>,
    inviteOpen: Boolean,
    onInviteOpenChange: (Boolean) -> Unit,
    canManage: Boolean,
    canActAs: (String?) -> Boolean,
    onInvite: (String) -> Unit,
    onLeave: (String) -> Unit,
    onRemove: (String) -> Unit,
    costs: ApiPlanCosts?,
    onRecordCost: (plannerId: String, amountMinor: Long, note: String) -> Unit,
    reloadKey: Int,
    onAddMemory: (plannerId: String, content: String) -> Unit,
) {
    Column {
        if (canManage && canInvitePlan(plan.status)) {
            TextButton(onClick = { onInviteOpenChange(!inviteOpen) }) {
                SelectableText(if (inviteOpen) "招待フォームを閉じる" else "Planner を招待")
            }
            if (inviteOpen) {
                LoadedList(activities, emptyText = "招待できる Activity がありません。") { rows ->
                    val ids = rows.map { it.id }
                    var picked by remember { mutableStateOf("") }
                    // 選択が一覧から消えたら先頭に戻す (保存した値のまま送らない)。
                    val effective = picked.takeIf { it in ids } ?: ids.firstOrNull() ?: ""
                    OptionPicker(
                        label = "招待する Activity",
                        options = rows.map { it.id to it.name },
                        selected = effective,
                        onSelect = { picked = it ?: effective },
                        enabled = true,
                    )
                    Button(
                        onClick = { if (effective.isNotBlank()) onInvite(effective) },
                        enabled = effective.isNotBlank(),
                        modifier = Modifier.padding(top = 4.dp),
                    ) { SelectableText("招待する") }
                }
            }
        }
        if (canManage && planners.value?.any {
                (it.status != "LEFT" && it.status != "REMOVED") && !canActAs(it.activityId)
            } == true
        ) {
            SelectableText(
                "離脱は対応する Activity として操作します (ヘッダの「操作:」で切り替え)。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LoadedList(planners, emptyText = "Planner はまだいません。招待すると計画が始まります。") { rows ->
            rows.forEach { planner ->
                val plannerCost = costs?.planners?.firstOrNull { it.plannerId == planner.id }
                Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SelectableText(planner.activityId, style = MaterialTheme.typography.bodyMedium)
                            SelectableText(
                                plannerStatusLabel(planner.status),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (planner.status == "LEFT" || planner.status == "REMOVED") {
                                    MaterialTheme.colorScheme.outline
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            planner.role?.let {
                                SelectableText(
                                    "役割: $it",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            SelectableText(
                                "参加 ${planner.joinedAt}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            plannerCost?.let {
                                SelectableText(
                                    "計画費用: ${formatPlanCostTotals(it.totals)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (canManage && planner.status != "LEFT" && planner.status != "REMOVED") {
                                // 離脱は本人の操作 (docs/design/23)。主体が一致しないと出せない。参加解除は運用者の操作。
                                TextButton(
                                    onClick = { onLeave(planner.id) },
                                    enabled = canActAs(planner.activityId),
                                ) { SelectableText("離脱") }
                                TextButton(onClick = { onRemove(planner.id) }) { SelectableText("参加解除") }
                            }
                        }
                    }
                }
            }
        }
        // 計画策定費用 (docs/design/25-plan-cost.md)。運用者は実費を記録できる (対応 Activity の予算から消費する)。
        if (canManage) {
            val allPlanners = planners.value ?: emptyList()
            if (allPlanners.isNotEmpty()) {
                var costOpen by remember(plan.id) { mutableStateOf(false) }
                TextButton(onClick = { costOpen = !costOpen }, modifier = Modifier.padding(top = 8.dp)) {
                    SelectableText(if (costOpen) "費用フォームを閉じる" else "計画策定費用を記録")
                }
                if (costOpen) {
                    val ids = allPlanners.map { it.id }
                    var pickedRaw by remember(plan.id) { mutableStateOf("") }
                    val picked = pickedRaw.takeIf { it in ids } ?: ids.first()
                    var amount by remember(plan.id) { mutableStateOf("") }
                    var note by remember(plan.id) { mutableStateOf("") }
                    OptionPicker(
                        label = "費用を記録する Planner",
                        options = allPlanners.map { it.id to it.activityId },
                        selected = picked,
                        onSelect = { pickedRaw = it ?: picked },
                        enabled = true,
                    )
                    OutlinedTextField(
                        value = amount,
                        onValueChange = { amount = it.filter { c -> c.isDigit() } },
                        label = { SelectableText("金額 (小数なし・通貨は JPY)") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it },
                        label = { SelectableText("備考") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    Button(
                        onClick = {
                            val parsed = amount.toLongOrNull()
                            if (parsed != null && parsed > 0) onRecordCost(picked, parsed, note.trim())
                        },
                        enabled = (amount.toLongOrNull() ?: 0L) > 0,
                        modifier = Modifier.padding(top = 8.dp),
                    ) { SelectableText("費用を記録") }
                }
            }
        }
        // コンテキストと作業メモ (docs/design/26-plan-context-memory.md)。Planner ごとに表示し、メモは本人操作で追加する。
        val contextPlanners = planners.value ?: emptyList()
        if (contextPlanners.isNotEmpty()) {
            var contextPickedRaw by remember(plan.id) { mutableStateOf("") }
            val contextPickedId = contextPickedRaw.takeIf { id -> contextPlanners.any { it.id == id } }
                ?: contextPlanners.first().id
            val contextPlanner = contextPlanners.first { it.id == contextPickedId }
            val context = rememberLoad<ApiPlanPlannerContext>(plan.id to contextPickedId to reloadKey) {
                ApiClient.getPlanPlannerContext(plan.id, contextPickedId)
            }
            SelectableText(
                "作業メモとコンテキスト",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 12.dp),
            )
            OptionPicker(
                label = "Planner を選ぶ",
                options = contextPlanners.map { it.id to it.activityId },
                selected = contextPickedId,
                onSelect = { contextPickedRaw = it ?: contextPickedId },
                enabled = true,
            )
            LoadedView(context) { ctx ->
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SelectableText(
                        "Active Revision: " + (ctx.activeRevision?.let { "Revision ${it.revision}" } ?: "未作成"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectableText(
                        "議論 ${ctx.messages.size} 件 · メモ ${ctx.memories.size} 件",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ctx.targetProject?.let {
                        SelectableText(
                            "対象 Project: ${projectStatusLabel(it.status)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                ctx.memories.sortedByDescending { it.createdAt }.forEach { memory ->
                    SelectableText("・ ${memory.content}", style = MaterialTheme.typography.bodySmall)
                }
            }
            val writableMemory = canDiscuss(plan.status) && canSpeakInDiscussion(contextPlanner.status)
            if (canManage && writableMemory) {
                val allowed = canActAs(contextPlanner.activityId)
                var memoryText by remember(plan.id, contextPickedId) { mutableStateOf("") }
                OutlinedTextField(
                    value = memoryText,
                    onValueChange = { memoryText = it.take(2000) },
                    label = { SelectableText("作業メモ (2000 文字まで)") },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    minLines = 2,
                )
                Button(
                    onClick = {
                        if (memoryText.isNotBlank()) {
                            onAddMemory(contextPickedId, memoryText.trim())
                            memoryText = ""
                        }
                    },
                    enabled = allowed && memoryText.isNotBlank(),
                    modifier = Modifier.padding(top = 4.dp),
                ) { SelectableText("メモを追加") }
                if (!allowed) {
                    SelectableText(
                        "メモの追加は ${contextPlanner.activityId} として行います (ヘッダの「操作:」で切り替え)。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Invitations: 招待の一招待の一覧と応答 (§7.1)。 */
@Composable
private fun PlanInvitationsTab(
    invitations: Loaded<List<ApiPlanInvitation>>,
    canManage: Boolean,
    canActAs: (String?) -> Boolean,
    onAccept: (ApiPlanInvitation) -> Unit,
    onDecline: (ApiPlanInvitation) -> Unit,
    onRevoke: (ApiPlanInvitation) -> Unit,
) = Column {
    LoadedList(invitations, emptyText = "招待はありません。") { rows ->
        rows.forEach { invitation ->
            Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Column(modifier = Modifier.padding(8.dp)) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SelectableText(invitation.activityId, style = MaterialTheme.typography.bodyMedium)
                        SelectableText(invitationStatusLabel(invitation.status), style = MaterialTheme.typography.labelMedium)
                    }
                    if (canManage && invitation.status == "PENDING") {
                        val allowed = canActAs(invitation.activityId)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { onAccept(invitation) },
                                enabled = allowed,
                            ) { SelectableText("承諾") }
                            OutlinedButton(
                                onClick = { onDecline(invitation) },
                                enabled = allowed,
                            ) { SelectableText("辞退") }
                        }
                        if (!allowed) {
                            SelectableText(
                                "応答は招待された Activity として行います (ヘッダの「操作:」で ${invitation.activityId} に切り替え)。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        // 招待の取消は計画の作成者/Planner の管理操作 (通常は範囲、特権は上書き)。
                        TextButton(onClick = { onRevoke(invitation) }) { SelectableText("招待を取り消す") }
                    }
                }
            }
        }
    }
}

/** Revisions: 提案の履歴と、計画中の提案フォーム (FINALIZED 以降は読み取りだけ)。 */
@Composable
private fun PlanRevisionsTab(
    plan: ApiPlan,
    revisions: Loaded<List<ApiPlanRevision>>,
    planners: List<ApiPlanPlanner>?,
    activities: List<ApiHierarchyActivity>?,
    canManage: Boolean,
    canActAs: (String?) -> Boolean,
    activityOfPlanner: Map<String, String>,
    onNavigate: (Route) -> Unit,
    onPropose: (plannerId: String, definition: ApiPlanDefinition, rationale: String) -> Unit,
) {
    Column {
        if (canManage && canProposeRevision(plan.status)) {
            var open by remember(plan.id) { mutableStateOf(false) }
            TextButton(onClick = { open = !open }) {
                SelectableText(if (open) "提案フォームを閉じる" else "Revision を提案")
            }
            if (open) {
                val activePlanners = planners?.filter { it.status == "ACTIVE" || it.status == "THINKING" || it.status == "WAITING" }
                    ?: emptyList()
                val latest = revisions.value?.lastOrNull()
                if (activePlanners.isEmpty()) {
                    SelectableText(
                        "提案できる Planner がいません。Planners タブから招待してください。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val plannerIds = activePlanners.map { it.id }
                    var pickedPlannerRaw by remember(plan.id) { mutableStateOf("") }
                    val pickedPlanner = pickedPlannerRaw.takeIf { it in plannerIds } ?: plannerIds.first()
                    var name by remember(plan.id) { mutableStateOf(latest?.definition?.name ?: plan.name) }
                    var description by remember(plan.id) { mutableStateOf(latest?.definition?.description ?: plan.description) }
                    var parent by remember(plan.id) { mutableStateOf(latest?.definition?.parentProjectId ?: "") }
                    var parentActivity by remember(plan.id) { mutableStateOf(latest?.definition?.parentActivityId ?: "") }
                    var strategy by remember(plan.id) { mutableStateOf(latest?.definition?.strategy ?: "") }
                    var criteria by remember(plan.id) {
                        mutableStateOf((latest?.definition?.completionCriteria ?: emptyList()).joinToString("\n"))
                    }
                    var rationale by remember(plan.id) { mutableStateOf("") }

                    OptionPicker(
                        label = "提案する Planner",
                        options = activePlanners.map { it.id to (it.activityId + (it.role?.let { r -> " ($r)" } ?: "")) },
                        selected = pickedPlanner,
                        onSelect = { pickedPlannerRaw = it ?: pickedPlanner },
                        enabled = true,
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { SelectableText("Project 名") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { SelectableText("説明") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    OutlinedTextField(
                        value = parentActivity,
                        onValueChange = { parentActivity = it },
                        label = { SelectableText("親 Activity id (空なら指定なし)") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    OutlinedTextField(
                        value = parent,
                        onValueChange = { parent = it },
                        label = { SelectableText("親 Project id (空なら Root)") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    OutlinedTextField(
                        value = strategy,
                        onValueChange = { strategy = it },
                        label = { SelectableText("実施方針") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    OutlinedTextField(
                        value = criteria,
                        onValueChange = { criteria = it },
                        label = { SelectableText("完了条件 (1 行 1 件)") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        minLines = 3,
                    )
                    OutlinedTextField(
                        value = rationale,
                        onValueChange = { rationale = it },
                        label = { SelectableText("根拠 (rationale)") },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        minLines = 2,
                    )
                    // 提案は提案する Planner の本人操作 (docs/design/23)。主体が一致するときだけ出せる。
                    val proposable = canActAs(activityOfPlanner[pickedPlanner])
                    Button(
                        onClick = {
                            val definition = ApiPlanDefinition(
                                name = name.trim(),
                                description = description.trim(),
                                parentProjectId = parent.trim().ifBlank { null },
                                parentActivityId = parentActivity.trim().ifBlank { null },
                                strategy = strategy.trim(),
                                completionCriteria = criteria.lines().map { it.trim() }.filter { it.isNotEmpty() },
                            )
                            if (definition.name.isNotBlank()) onPropose(pickedPlanner, definition, rationale.trim())
                        },
                        enabled = name.isNotBlank() && proposable,
                        modifier = Modifier.padding(top = 8.dp),
                    ) { SelectableText("Revision を提案") }
                    if (!proposable) {
                        SelectableText(
                            "提案は選んだ Planner の Activity として行います (ヘッダの「操作:」で切り替え)。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else if (canProposeRevision(plan.status)) {
            SelectableText(
                "提案には書き込みの権限 (ORDER_MANAGE) が必要です。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            SelectableText(
                "確定済みの計画です。内容は読み取り専用です。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        LoadedList(revisions, emptyText = "Revision はまだありません。上のフォームから提案してください。") { rows ->
            rows.forEach { revision ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        .clickable { onNavigate(Route.PlanRevision(plan.id, revision.id)) },
                ) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SelectableText(
                                "Revision ${revision.revision}" +
                                    if (revision.id == plan.activeRevisionId) " (Active)" else "",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            SelectableText(
                                revision.createdAt,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        SelectableText(
                            "提案者: ${revision.createdBy}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (revision.rationale.isNotBlank()) {
                            SelectableText("根拠: ${revision.rationale}", style = MaterialTheme.typography.bodySmall)
                        }
                        SelectableText(
                            "定義: ${revision.definition.name}" +
                                revision.definition.parentProjectId?.let { " / 親 $it" }.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

/** Review: Active Revision の内容 (§8)。ここで見て、確定する。 */
@Composable
private fun PlanReviewTab(
    plan: ApiPlan,
    revisions: List<ApiPlanRevision>?,
    planners: List<ApiPlanPlanner>?,
    canManage: Boolean,
    canActAs: (String?) -> Boolean,
    reloadKey: Int,
    onJudge: (revisionId: String, plannerId: String, verdict: String, comment: String) -> Unit,
) {
    val active = revisions?.firstOrNull { it.id == plan.activeRevisionId }
    if (active == null) {
        SelectableText(
            "Active Revision がありません。Proposal タブから提案してください。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        // Active Revision への Planner の判断 (docs/design/27)。賛同・反対の集計と履歴。確定条件には影響しない記録。
        val judgements = rememberLoad<ApiPlanJudgements>(plan.id to active.id to reloadKey) {
            ApiClient.getPlanJudgements(plan.id, active.id)
        }
        val activityOf: (String) -> String = { plannerId ->
            planners?.firstOrNull { it.id == plannerId }?.activityId ?: plannerId
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText("Revision ${active.revision} をレビュー中", style = MaterialTheme.typography.titleMedium)
            DefinitionView(active.definition)
            if (active.rationale.isNotBlank()) {
                SelectableText("根拠: ${active.rationale}", style = MaterialTheme.typography.bodySmall)
            }
            SelectableText(
                "Planner の判断 (賛同・反対)",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 8.dp),
            )
            LoadedView(judgements) { data ->
                val summary = data.summary
                val rule = plan.agreementRule
                val satisfied = agreementRuleSatisfied(rule, summary.approved.size, summary.rejected.size, summary.pending.size)
                SelectableText(
                    "賛同 ${summary.approved.size} · 反対 ${summary.rejected.size} · 未判断 ${summary.pending.size}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 合意形成ルール (docs/design/29)。確定が判断の集計を見るかと、現在の状況を出す。
                SelectableText(
                    if (rule == "RECORD_ONLY") "合意形成: ${agreementRuleLabel(rule)} — ${agreementRuleNote(rule)}"
                    else "合意形成: ${agreementRuleLabel(rule)} — ${if (satisfied) "条件を満たしています" else "未達 (確定できません)"}。${agreementRuleNote(rule)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (rule == "RECORD_ONLY" || satisfied) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
                )
                data.judgements.groupBy { it.plannerId }.forEach { (plannerId, rows) ->
                    val latest = rows.last()
                    val note = latest.comment.takeIf { it.isNotBlank() }?.let { " — $it" } ?: ""
                    SelectableText(
                        "${activityOf(plannerId)}: ${judgementVerdictLabel(latest.verdict)}$note",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            // 判断の記録フォーム。判断は提案と同じ状態の Planner の本人操作 (docs/design/23)。
            val eligible = planners?.filter { canJudgeAsPlanner(it.status) } ?: emptyList()
            if (canManage && canProposeRevision(plan.status) && eligible.isNotEmpty()) {
                val ids = eligible.map { it.id }
                var pickedRaw by remember(plan.id, active.id) { mutableStateOf("") }
                val picked = pickedRaw.takeIf { it in ids } ?: ids.first()
                val pickedPlanner = eligible.first { it.id == picked }
                var approve by remember(plan.id, active.id) { mutableStateOf(true) }
                var comment by remember(plan.id, active.id) { mutableStateOf("") }
                OptionPicker(
                    label = "判断する Planner",
                    options = eligible.map { it.id to it.activityId },
                    selected = picked,
                    onSelect = { pickedRaw = it ?: picked },
                    enabled = true,
                )
                OptionPicker(
                    label = "判断",
                    options = listOf("approve" to "賛同", "reject" to "反対"),
                    selected = if (approve) "approve" else "reject",
                    onSelect = { approve = it != "reject" },
                    enabled = true,
                )
                OutlinedTextField(
                    value = comment,
                    onValueChange = { comment = it.take(2000) },
                    label = { SelectableText("コメント (任意・2000 文字まで)") },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    minLines = 2,
                )
                val allowed = canActAs(pickedPlanner.activityId)
                Button(
                    onClick = {
                        onJudge(active.id, picked, if (approve) "APPROVE" else "REJECT", comment.trim())
                        comment = ""
                    },
                    enabled = allowed,
                    modifier = Modifier.padding(top = 4.dp),
                ) { SelectableText("判断を記録") }
                if (!allowed) {
                    SelectableText(
                        "判断は ${pickedPlanner.activityId} として行います (ヘッダの「操作:」で切り替え)。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Project Definition の読み取り表示 (docs/design/20 §3)。 */
@Composable
internal fun DefinitionView(d: ApiPlanDefinition) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        overviewRow("名前", d.name)
        overviewRow("説明", d.description.ifBlank { "—" })
        overviewRow("親 Project", d.parentProjectId ?: "(Root)")
        overviewRow("方針", d.strategy.ifBlank { "—" })
        if (d.requirements.isNotEmpty()) {
            overviewRow("要求", d.requirements.joinToString("、") { it.title })
        }
        if (d.completionCriteria.isNotEmpty()) {
            overviewRow("完了条件", d.completionCriteria.joinToString(" / "))
        }
        d.budgetMinor?.let { overviewRow("予算見積", "${it / 1_000_000} 円 (${d.currency})") }
        if (d.milestones.isNotEmpty()) {
            overviewRow("Milestone", d.milestones.joinToString("、") { m -> m.name + (m.target?.let { " ($it)" } ?: "") })
        }
        if (d.risks.isNotEmpty()) {
            overviewRow("リスク", d.risks.joinToString("、") { it.description })
        }
    }
}

/** History: 確定・提案の履歴 (Revision 一覧)。内容は読み取り専用で、詳細 URL へ開く。 */
@Composable
private fun PlanHistoryTab(
    plan: ApiPlan,
    revisions: Loaded<List<ApiPlanRevision>>,
    audit: Loaded<List<ApiPlanAuditEvent>>,
    onNavigate: (Route) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableText("Revision 履歴", style = MaterialTheme.typography.titleSmall)
        LoadedList(revisions, emptyText = "Revision はまだありません。") { rows ->
            rows.sortedByDescending { it.revision }.forEach { revision ->
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { onNavigate(Route.PlanRevision(plan.id, revision.id)) },
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        SelectableText("Revision ${revision.revision} · ${revision.definition.name}", style = MaterialTheme.typography.titleSmall)
                        SelectableText(
                            "提案者 ${revision.createdBy} · ${revision.createdAt}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (revision.rationale.isNotBlank()) {
                            SelectableText(revision.rationale, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
        // 監査ログ (docs/design/24-plan-audit.md)。追記専用で、生成・改変の理由と操作主体を残す。新しい順に出す。
        SelectableText(
            "監査ログ",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 12.dp),
        )
        SelectableText(
            "操作と、その理由 (Revision の rationale・状態変更の理由) の記録。書き換えはできない。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LoadedList(audit, emptyText = "監査イベントはまだありません。") { events ->
            events.sortedWith(
                compareByDescending<ApiPlanAuditEvent> { it.occurredAt }.thenByDescending { it.id },
            ).forEach { event ->
                AuditEventRow(event)
            }
        }
    }
}

/** 監査イベント 1 件 (Plan / Project の両方の画面で使う)。 */
@Composable
internal fun AuditEventRow(event: ApiPlanAuditEvent) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SelectableText(planAuditActionLabel(event.action), style = MaterialTheme.typography.titleSmall)
                event.detail?.takeIf { it.isNotBlank() }?.let {
                    SelectableText(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            SelectableText(
                listOfNotNull(
                    event.occurredAt.ifBlank { null },
                    event.actorActivityId?.let { "操作主体 $it" } ?: "操作主体なし (運用者/特権)",
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (event.reason.isNotBlank()) {
                SelectableText(event.reason, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Apply: 適用の結果と、作られた Project への入口 (§9, §19)。 */
@Composable
private fun PlanApplyTab(plan: ApiPlan, onNavigate: (Route) -> Unit) {
    val projectId = plan.appliedProjectId
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when (plan.type) {
            "CREATE" -> SelectableText(
                "確定すると新しい Project が作られます。親 Project は Revision の定義で決まります。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> SelectableText(
                replanTargetNote(plan.targetProjectId, plan.baseProjectRevisionId),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (plan.status == "APPLYING") {
            SelectableText("反映中です。完了まで待ちます (再適用は冪等です)。", style = MaterialTheme.typography.bodySmall)
        }
        if (projectId == null) {
            SelectableText(
                "まだ Project は作られていません。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else AppliedProjectView(projectId, plan.updatedAt, onNavigate)
    }
}

@Composable
private fun AppliedProjectView(projectId: String, updatedAt: String, onNavigate: (Route) -> Unit) {
    val projectActivities = rememberLoad<List<ApiHierarchyActivity>>(projectId to updatedAt) {
        ApiClient.getHierarchyActivities(projectId = projectId)
    }
    val project = rememberLoad<ApiPlanProject>(projectId to updatedAt) { ApiClient.getPlanProject(projectId) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // 計画案で指定した親 Activity へ遷移する (確定 UI 仕様)。無ければ Project に属する Activity を探す。
        val parentActivityId = project.value?.parentActivityId ?: projectActivities.value?.firstOrNull()?.id
        if (parentActivityId != null) {
            Button(onClick = { onNavigate(Route.ActivityDetail(parentActivityId)) }) {
                SelectableText("作成先 Activity を開く")
            }
        }
        Button(onClick = { onNavigate(Route.ProjectPage(projectId, NavDestination.Dashboard)) }) {
            SelectableText("作られた Project を開く")
        }
        LoadedView(project) { p ->
            overviewRow("Project", p.id)
            overviewRow("状態", projectStatusLabel(p.status))
            overviewRow("現在 Revision", p.currentRevisionId ?: "—")
            overviewRow("親", p.parentId ?: "(Root)")
            overviewRow("親 Activity", p.parentActivityId ?: "—")
        }
        val projectRevisions = rememberLoad<List<ApiPlanProjectRevision>>(projectId to updatedAt) {
            ApiClient.getPlanProjectRevisions(projectId)
        }
        LoadedList(projectRevisions, emptyText = "Project Revision がありません。") { rows ->
            SelectableText("Project の Revision 履歴", style = MaterialTheme.typography.titleSmall)
            rows.forEach { revision ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SelectableText("Revision ${revision.revision}", style = MaterialTheme.typography.labelMedium)
                    SelectableText(
                        "Plan ${revision.sourcePlanId.take(8)}… / Rev ${revision.sourcePlanRevisionId.take(8)}…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectableText(
                        revision.definition.name,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
