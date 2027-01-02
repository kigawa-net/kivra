package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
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
import net.kigawa.kivra.ui.ActingKind
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.LocalActingIdentity
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.LocalProjects
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiException
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.agreementRuleLabel
import net.kigawa.kivra.ui.agreementRuleNote
import net.kigawa.kivra.ui.replanBaseNote

/**
 * 計画の作成 (`#/plans/new`, docs/design/21 §2.2)。
 *
 * CREATE は新しい Project を作り、REPLAN は既存 Project を改変する (docs/design/20 §4)。
 * REPLAN は対象 Project の現在 Revision を基準として固定する。Plan を経ていない既存 Project
 * (`currentRevisionId` が null) は基準なしで作り、適用で Revision 1 を作る (docs/design/28)。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlanNewScreen(
    onNavigate: (Route) -> Unit,
    initialType: String = "CREATE",
    initialProjectId: String? = null,
) {
    var reload by remember { mutableStateOf(0) }
    val activities = rememberLoad<List<ApiHierarchyActivity>>("activities" to reload) {
        ApiClient.getHierarchyActivities()
    }
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    val acting = LocalActingIdentity.current
    val subjectLocked = acting.kind == ActingKind.ACTIVITY && acting.id.isNotEmpty()
    val projects = LocalProjects.current
    val scope = rememberCoroutineScope()

    var type by remember(initialType) { mutableStateOf(if (initialType == "REPLAN") "REPLAN" else "CREATE") }
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var createdBy by remember { mutableStateOf<String?>(if (subjectLocked) acting.id else null) }
    var agreementRule by remember { mutableStateOf("RECORD_ONLY") }
    var targetProjectId by remember(initialProjectId) { mutableStateOf(initialProjectId) }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // OptionPicker は未選択のとき先頭を表示するので、送信・基準 Revision の取得も同じ実効値を使う。
    val effectiveCreator = if (subjectLocked) acting.id else createdBy ?: activities.value?.firstOrNull()?.id
    val effectiveTarget = targetProjectId ?: projects.firstOrNull()?.projectId
    // REPLAN の対象を選ぶと、その Project の現在 Revision を基準として読む (競合検知はサーバでも行う)。
    // Revision を持たない Project は基準なしで作れる (初回の再計画。適用で Revision 1 が作られる)。
    val target = effectiveTarget
    val baseProject: Loaded<net.kigawa.kivra.ui.api.ApiPlanProject>? = if (type == "REPLAN" && target != null) {
        rememberLoad(target to reload) { ApiClient.getPlanProject(target) }
    } else {
        null
    }
    val baseRevisionId: String? = baseProject?.value?.currentRevisionId
    val baseMessage: String? = when {
        baseProject == null -> null
        baseProject.error != null -> "対象 Project を読み込めませんでした: ${baseProject.error}"
        // 読み込み中 (value が null) は出さない。
        baseProject.value != null -> replanBaseNote(baseProject.value.currentRevisionId)
        else -> null
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("計画の作成", style = MaterialTheme.typography.headlineSmall)
        SelectableText(
            "Plan は親を持ちません。確定すると Project が作られ、その親もここで決めます。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!canManage) {
            SelectableText(
                "計画の作成には書き込みの権限 (ORDER_MANAGE) が必要です。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("CREATE" to "新規作成 (Project を作る)", "REPLAN" to "再計画 (既存 Project を改える)").forEach { (value, label) ->
                    FilterChip(
                        selected = type == value,
                        onClick = {
                            type = value
                            if (value == "CREATE") targetProjectId = null
                            error = null
                        },
                        label = { SelectableText(label) },
                    )
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { SelectableText("名前") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                enabled = canManage && !submitting,
            )
            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                label = { SelectableText("説明") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                enabled = canManage && !submitting,
            )

            SelectableText(
                "合意形成ルール (確定の条件、docs/design/29)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp),
            )
            OptionPicker(
                label = "合意形成",
                options = listOf("RECORD_ONLY", "UNANIMOUS", "MAJORITY").map { it to agreementRuleLabel(it) },
                selected = agreementRule,
                onSelect = { agreementRule = it ?: agreementRule },
                enabled = canManage && !submitting,
            )
            SelectableText(
                agreementRuleNote(agreementRule),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SelectableText(
                "作成する Activity",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp),
            )
            LoadedList(activities, emptyText = "Activity がありません。先に Activity を作成してください。") { rows ->
                val scopedRows = if (subjectLocked) rows.filter { it.id == acting.id } else rows
                val options = scopedRows.map { it.id to it.name }
                val selected = if (subjectLocked) acting.id else effectiveCreator
                OptionPicker(
                    label = if (subjectLocked) "操作主体" else "Activity",
                    options = options,
                    selected = selected,
                    onSelect = { createdBy = it ?: selected },
                    enabled = canManage && !submitting && !subjectLocked,
                )
                if (subjectLocked) {
                    SelectableText(
                        "選択中の操作主体として作成します (切り替えはヘッダーの「操作:」)。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (type == "REPLAN") {
                SelectableText(
                    "対象 Project",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                if (projects.isEmpty()) {
                    SelectableText(
                        "再計画できる Project がありません。プロジェクト一覧を確認してください。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    OptionPicker(
                        label = "Project",
                        options = projects.map { it.projectId to it.name },
                        selected = effectiveTarget,
                        onSelect = { targetProjectId = it },
                        enabled = canManage && !submitting,
                    )
                    when {
                        baseMessage != null -> SelectableText(
                            baseMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (baseProject?.error != null) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        baseProject?.value == null && baseProject?.error == null -> SelectableText(
                            "対象 Project を読み込み中…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> null
                    }
                }
            }

            error?.let {
                SelectableText(
                    "作成できませんでした: $it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 12.dp),
            ) {
                Button(
                    onClick = {
                        val creator = effectiveCreator ?: return@Button
                        val base = baseRevisionId
                        if (type == "REPLAN" && (target == null || baseProject?.value == null)) {
                            error = "REPLAN には対象 Project が必要です。"
                            return@Button
                        }
                        submitting = true
                        error = null
                        scope.launch {
                            try {
                                val plan = ApiClient.createPlan(
                                    type = type,
                                    createdBy = creator,
                                    name = name.trim(),
                                    description = description.trim(),
                                    targetProjectId = if (type == "REPLAN") target else null,
                                    baseProjectRevisionId = if (type == "REPLAN") base else null,
                                    agreementRule = agreementRule,
                                )
                                onNavigate(Route.PlanDetail(plan.id))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: ApiException) {
                                error = e.detail
                            } catch (e: Exception) {
                                error = "通信に失敗しました"
                            } finally {
                                submitting = false
                            }
                        }
                    },
                    enabled = canManage && !submitting && name.isNotBlank() && effectiveCreator != null &&
                        (type != "REPLAN" || (effectiveTarget != null && baseProject?.value != null)),
                ) {
                    SelectableText(if (submitting) "作成中…" else "計画を作成")
                }
                OutlinedButton(onClick = { onNavigate(Route.Page(net.kigawa.kivra.ui.NavDestination.Plans)) }, enabled = !submitting) {
                    SelectableText("一覧に戻る")
                }
            }
        }
    }
}
