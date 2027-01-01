package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiHierarchyPerm
import net.kigawa.kivra.ui.api.ApiKeycloakUserCandidate
import net.kigawa.kivra.ui.api.ApiOperationContext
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


/**
 * 認証ユーザーと User Activity の対応付け (docs/design/23 V87)。
 * Activity の Permissions タブ内に置き、独立した第三系統は作らない。特権モードかつ ASSIGNEE_MANAGE のある利用者だけに表示する。
 * owner key は応答に返らないため memberRef で一覧・解除する。担当に紐付く候補・Keycloak 検索の候補から選び、
 * 一覧に無い認証ユーザーは Keycloak の sub を手入力する (サーバが OIDC issuer から owner key を組み立てる)。
 */
/** 候補の表示名。本人の候補には「（自分）」を付ける。 */
private fun candidateLabel(candidate: net.kigawa.kivra.ui.api.ApiOperationMemberCandidate): String =
    if (candidate.self && candidate.displayName != "自分") "${candidate.displayName}（自分）" else candidate.displayName

/** Keycloak 検索候補の表示名。username が表示名と異なるときだけ併記する。 */
private fun keycloakCandidateLabel(candidate: ApiKeycloakUserCandidate): String =
    candidate.username?.takeIf { it.isNotBlank() && it != candidate.displayName }
        ?.let { "${candidate.displayName} ($it)" } ?: candidate.displayName

@Composable
internal fun ActivityMembersSection(activityId: String) {
    if (!ApiOperationContext.isPrivileged) return
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ASSIGNEE)
    if (!canManage) return
    var reload by remember(activityId) { mutableStateOf(0) }
    val requestRefresh = LocalRequestRefresh.current
    val members = rememberLoad("operation-members" to activityId to reload) {
        ApiClient.getOperationUserActivityMembers(activityId)
    }
    val candidateRows = rememberLoad("operation-member-candidates" to reload) {
        ApiClient.getOperationMemberCandidates()
    }
    val scope = rememberCoroutineScope()
    var subInput by remember(activityId) { mutableStateOf("") }
    var searchQuery by remember(activityId) { mutableStateOf("") }
    var keycloakRows by remember(activityId) { mutableStateOf<List<ApiKeycloakUserCandidate>?>(null) }
    var keycloakSearching by remember(activityId) { mutableStateOf(false) }
    var busy by remember(activityId) { mutableStateOf(false) }
    var error by remember(activityId) { mutableStateOf<String?>(null) }
    var result by remember(activityId) { mutableStateOf<String?>(null) }
    val boundRows = candidateRows.value.orEmpty()
    val boundByRef = boundRows.associateBy { it.memberRef }
    val boundRefs = members.value.orEmpty().map { it.memberRef }.toSet()
    val addable = boundRows.filter { it.memberRef !in boundRefs }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SelectableText("認証ユーザーの対応付け", style = MaterialTheme.typography.titleSmall)
        SelectableText(
            "通常モードで操作主体として選べる USER Activity と認証ユーザーの対応。owner key は表示せず memberRef で管理する。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LoadedList(members, emptyText = "対応付けられた認証ユーザーはありません。") { rows ->
            rows.forEach { member ->
                val bound = boundByRef[member.memberRef]
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(modifier = Modifier.weight(1f)) {
                        if (bound != null) {
                            SelectableText("${candidateLabel(bound)}（${bound.role} / ${bound.state}）")
                            SelectableText(
                                "memberRef: ${member.memberRef}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            SelectableText("memberRef: ${member.memberRef}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            error = null
                            result = null
                            scope.launch {
                                try {
                                    ApiClient.removeOperationUserActivityMember(activityId, member.memberRef)
                                    result = "対応付けを解除しました。"
                                    reload += 1
                                    requestRefresh()
                                } catch (e: Exception) {
                                    error = loadErrorMessage(e)
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) { SelectableText("解除") }
                }
            }
        }
        SelectableText("対応付けする認証ユーザーを一覧から選ぶ", style = MaterialTheme.typography.titleSmall)
        LoadedList(
            candidateRows,
            emptyText = "対応付けの候補がありません。担当の管理で認証ユーザーを担当に紐付けてください。",
        ) { _ ->
            if (addable.isEmpty()) {
                SelectableText(
                    "すべての候補は対応付け済みです。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                addable.forEach { candidate ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            SelectableText("${candidateLabel(candidate)}（${candidate.role} / ${candidate.state}）")
                            SelectableText(
                                "memberRef: ${candidate.memberRef}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(
                            enabled = !busy,
                            onClick = {
                                busy = true
                                error = null
                                result = null
                                scope.launch {
                                    try {
                                        ApiClient.addOperationUserActivityMemberByRef(activityId, candidate.memberRef)
                                        result = "${candidateLabel(candidate)} を対応付けました。"
                                        reload += 1
                                        requestRefresh()
                                    } catch (e: Exception) {
                                        error = loadErrorMessage(e)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { SelectableText("追加") }
                    }
                }
            }
        }
        SelectableText("Keycloak で認証ユーザーを検索", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it; error = null },
            label = { SelectableText("表示名・ユーザー名で検索") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        Button(
            enabled = !busy && !keycloakSearching && searchQuery.isNotBlank(),
            onClick = {
                if (searchQuery.isBlank()) return@Button
                keycloakSearching = true
                error = null
                result = null
                keycloakRows = null
                scope.launch {
                    try {
                        keycloakRows = ApiClient.searchKeycloakUsers(searchQuery.trim())
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        keycloakSearching = false
                    }
                }
            },
        ) { SelectableText("Keycloak で検索") }
        if (keycloakSearching) {
            SelectableText(
                "検索中…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        keycloakRows?.let { rows ->
            if (rows.isEmpty()) {
                SelectableText(
                    "該当する認証ユーザーが見つかりません。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                rows.forEach { candidate ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            SelectableText(keycloakCandidateLabel(candidate))
                            SelectableText(
                                "Keycloak sub: ${candidate.sub}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(
                            enabled = !busy,
                            onClick = {
                                busy = true
                                error = null
                                result = null
                                scope.launch {
                                    try {
                                        ApiClient.addOperationUserActivityMemberBySub(activityId, candidate.sub)
                                        result = "${keycloakCandidateLabel(candidate)} を対応付けました。"
                                        keycloakRows = null
                                        searchQuery = ""
                                        reload += 1
                                        requestRefresh()
                                    } catch (e: Exception) {
                                        error = loadErrorMessage(e)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { SelectableText("対応付ける") }
                    }
                }
            }
        }
        SelectableText("手動入力（Keycloak 検索で見つからない場合）", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = subInput,
            onValueChange = { subInput = it; error = null },
            label = { SelectableText("認証ユーザーの Keycloak の sub") },
            supportingText = {
                SelectableText(
                    "入力した sub は、サーバが設定済みの OIDC issuer から owner key を組み立てる（担当の紐付けと同じ規約）。" +
                        "通常は上の候補一覧・Keycloak 検索から選ぶ。入力した値は送信後に消える。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        result?.let { SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        error?.let { SelectableText("エラー: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy && subInput.isNotBlank(),
            onClick = {
                busy = true
                error = null
                result = null
                scope.launch {
                    try {
                        ApiClient.addOperationUserActivityMemberBySub(activityId, subInput.trim())
                        subInput = ""
                        result = "対応付けました。"
                        reload += 1
                        requestRefresh()
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText("対応付ける") }
    }
}
