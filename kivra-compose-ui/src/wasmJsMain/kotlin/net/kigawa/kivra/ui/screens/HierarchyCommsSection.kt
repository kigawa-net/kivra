package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import net.kigawa.kivra.ui.ActionNotice
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiHierarchyMessage
import net.kigawa.kivra.ui.api.ApiSession
import net.kigawa.kivra.ui.hierarchyEntityKindText
import net.kigawa.kivra.ui.hierarchyMessageTypeText
import net.kigawa.kivra.ui.hierarchyModificationStatusText
import net.kigawa.kivra.ui.isHierarchyId
import net.kigawa.kivra.ui.loadFailureText
import net.kigawa.kivra.ui.revisionConsistencyText
import net.kigawa.kivra.ui.submitBlocked
import net.kigawa.kivra.ui.SelectableText

private val HIERARCHY_ENTITY_OPTIONS = listOf("ACTIVITY" to "Activity", "ORDER" to "Order", "TASK" to "Task")

private val HIERARCHY_MESSAGE_TYPE_OPTIONS = listOf(
    "INFO_SHARE" to "情報共有",
    "QUESTION" to "質問",
    "RESPONSE" to "応答",
    "REQUEST" to "作業依頼",
    "PROPOSAL" to "提案",
    "REPORT" to "報告",
    "NOTIFY" to "通知",
)

/**
 * Message の一覧と送信 (docs/design/19 §4.3)。
 * 一覧はこの実体宛て (`recipientKind` + `recipientId`) の最大 50 件。送信主体 (sender) はこの実体に固定して明示する。
 * 送信可否の最終判定はサーバー (fail-closed)。UI の出し分けは UX のため。
 */
@Composable
internal fun HierarchyMessagesSection(
    recipientKind: String,
    recipientId: String,
    senderKind: String,
    senderId: String,
) {
    val perms = LocalCallerPermissions.current
    var listReload by remember(recipientKind, recipientId) { mutableStateOf(0) }
    val loaded = rememberLoad("hmsg:$recipientKind:$recipientId", reload = listReload) {
        ApiClient.getHierarchyMessages(recipientKind, recipientId)
    }

    SelectableText("Messages", style = MaterialTheme.typography.titleSmall)
    SelectableText(
        "この${hierarchyEntityKindText(recipientKind)}宛ての Message (最大 50 件)。送信主体は ${hierarchyEntityKindText(senderKind)} $senderId。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    Column {
        LoadedList(loaded, emptyText = "Message はありません。") { messages ->
            MessageList(messages)
        }
    }
    if (perms.can(GatedOperation.MANAGE_HIERARCHY)) {
        Spacer(Modifier.height(8.dp))
        HierarchyMessageSendForm(
            senderKind = senderKind,
            senderId = senderId,
            defaultRecipientKind = recipientKind,
            defaultRecipientId = recipientId,
            onSent = { listReload += 1 },
        )
    }
}

@Composable
private fun MessageList(messages: List<ApiHierarchyMessage>) {
    LazyColumn(
        modifier = Modifier.fillMaxWidth().height(240.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(messages, key = { it.id }) { message ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SelectableText(
                        "${hierarchyEntityKindText(message.sender.kind)} ${message.sender.id} → " +
                            "${hierarchyEntityKindText(message.recipient.kind)} ${message.recipient.id}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectableText(
                        "${hierarchyMessageTypeText(message.type)} / ${message.createdAt}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectableText(message.content, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun HierarchyMessageSendForm(
    senderKind: String,
    senderId: String,
    defaultRecipientKind: String,
    defaultRecipientId: String,
    onSent: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var recipientKind by remember(senderId, defaultRecipientId) { mutableStateOf(defaultRecipientKind) }
    var recipientId by remember(senderId, defaultRecipientId) { mutableStateOf(defaultRecipientId) }
    var type by remember { mutableStateOf("INFO_SHARE") }
    var content by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<ActionNotice?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableText("Message を送る", style = MaterialTheme.typography.titleSmall)
        OptionPicker(
            label = "宛先の種別",
            options = HIERARCHY_ENTITY_OPTIONS,
            selected = recipientKind,
            onSelect = { recipientKind = it ?: defaultRecipientKind },
            enabled = !busy && !ApiSession.expired,
        )
        OutlinedTextField(
            value = recipientId,
            onValueChange = { recipientId = it },
            label = { SelectableText("宛先の id") },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        OptionPicker(
            label = "用途",
            options = HIERARCHY_MESSAGE_TYPE_OPTIONS,
            selected = type,
            onSelect = { type = it ?: "INFO_SHARE" },
            enabled = !busy && !ApiSession.expired,
        )
        OutlinedTextField(
            value = content,
            onValueChange = { content = it },
            label = { SelectableText("本文") },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = !busy && !ApiSession.expired,
            onClick = {
                if (submitBlocked(busy, ApiSession.expired)) return@OutlinedButton
                if (!isHierarchyId(recipientId) || content.isBlank()) {
                    notice = ActionNotice("宛先の id の形か、本文を確認してください。", ok = false)
                    return@OutlinedButton
                }
                busy = true
                notice = null
                scope.launch {
                    var done = false
                    try {
                        ApiClient.sendHierarchyMessage(senderKind, senderId, recipientKind, recipientId.trim(), type, content.trim())
                        done = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val api = e as? net.kigawa.kivra.ui.api.ApiException
                        notice = ActionNotice(loadFailureText(api?.status, api?.detail), ok = false)
                    } finally {
                        busy = false
                    }
                    if (done) {
                        notice = ActionNotice("Message を送りました。", ok = true)
                        content = ""
                        onSent()
                    }
                }
            },
        ) {
            SelectableText("送信")
        }
        notice?.let { n ->
            SelectableText(
                n.text,
                color = if (n.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }
}

/**
 * 権限の表示 (docs/design/19 §4.4)。読み取り専用。
 * 割当 (binds) は作成時に記録されるが、一覧・取得の REST には含まれないため、ここでは取得の仕組みと制約だけを示す。
 */
@Composable
internal fun HierarchyPermsNote(operationKind: String) {
    SelectableText("Permissions", style = MaterialTheme.typography.titleSmall)
    DetailRow("operation", operationKind.ifBlank { "未設定" })
    SelectableText(
        "Domain Bind / Scoped Bind の割当は作成時に記録されます。一覧・取得の API には含まれないため、この画面では割当の一覧は出せません。" +
            "失効の影響範囲はサーバーが `revokeDetailed` で計算します。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * 自己改変の申請・照会・承認・適用 (docs/design/19 §4.5)。
 * 改変要求の一覧 API は無いため、要求 id の照会方式。承認者はサーバーが親子関係から解決し、決定は承認者本人のみ。
 */
@Composable
internal fun HierarchyModificationSection(targetKind: String, targetId: String, expectedRevision: Long) {
    val perms = LocalCallerPermissions.current
    SelectableText("Modifications", style = MaterialTheme.typography.titleSmall)
    SelectableText(
        "対象の自己改変だけを申請できます (要求者 = 対象)。一覧 API は無いため、要求 id で照会します。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (perms.can(GatedOperation.MANAGE_HIERARCHY)) {
        Spacer(Modifier.height(4.dp))
        HierarchyModificationRequestForm(targetKind, targetId, expectedRevision)
    }
    Spacer(Modifier.height(8.dp))
    HierarchyModificationLookup()
}

@Composable
private fun HierarchyModificationRequestForm(targetKind: String, targetId: String, expectedRevision: Long) {
    val scope = rememberCoroutineScope()
    var kind by remember(targetId) { mutableStateOf("UPDATE") }
    var targetPath by remember(targetId) { mutableStateOf("") }
    var newValue by remember(targetId) { mutableStateOf("") }
    var reason by remember(targetId) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<ActionNotice?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableText("改変を申請する", style = MaterialTheme.typography.titleSmall)
        DetailRow("対象", "$targetKind $targetId (revision $expectedRevision)")
        OptionPicker(
            label = "改変の種類 (適用できるのは UPDATE のみ)",
            options = listOf("UPDATE" to "UPDATE", "CREATE_CHILD" to "CREATE_CHILD", "DELETE" to "DELETE"),
            selected = kind,
            onSelect = { kind = it ?: "UPDATE" },
            enabled = !busy && !ApiSession.expired,
        )
        OutlinedTextField(
            value = targetPath,
            onValueChange = { targetPath = it },
            label = { SelectableText("targetPath (例: status)") },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        OutlinedTextField(
            value = newValue,
            onValueChange = { newValue = it },
            label = { SelectableText("newValue") },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        OutlinedTextField(
            value = reason,
            onValueChange = { reason = it },
            label = { SelectableText("理由 (必須)") },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = !busy && !ApiSession.expired,
            onClick = {
                if (submitBlocked(busy, ApiSession.expired)) return@OutlinedButton
                if (reason.isBlank()) {
                    notice = ActionNotice("理由を入力してください。", ok = false)
                    return@OutlinedButton
                }
                busy = true
                notice = null
                scope.launch {
                    var createdId: String? = null
                    try {
                        val created = ApiClient.requestHierarchyModification(
                            targetKind, targetId, expectedRevision, kind,
                            targetPath.takeIf { it.isNotBlank() }, newValue.takeIf { it.isNotBlank() }, reason.trim(),
                        )
                        createdId = created.id
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val api = e as? net.kigawa.kivra.ui.api.ApiException
                        notice = ActionNotice(loadFailureText(api?.status, api?.detail), ok = false)
                    } finally {
                        busy = false
                    }
                    createdId?.let {
                        notice = ActionNotice("申請を受け付けました。要求 id: $it", ok = true)
                        reason = ""
                    }
                }
            },
        ) {
            SelectableText("申請する")
        }
        notice?.let { n ->
            SelectableText(
                n.text,
                color = if (n.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun HierarchyModificationLookup() {
    val scope = rememberCoroutineScope()
    val perms = LocalCallerPermissions.current
    var input by remember { mutableStateOf("") }
    var queriedId by remember { mutableStateOf<String?>(null) }
    var lookupReload by remember { mutableStateOf(0) }
    var decideBusy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<ActionNotice?>(null) }
    val queried = queriedId?.let { id ->
        rememberLoad("hmod:$id", reload = lookupReload) {
            ApiClient.getHierarchyModification(id) to ApiClient.getHierarchyModificationRevisions(id)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableText("要求の照会", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { SelectableText("要求 id") },
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            OutlinedButton(
                enabled = input.isNotBlank(),
                onClick = {
                    if (!isHierarchyId(input.trim())) {
                        notice = ActionNotice("要求 id の形を確認してください。", ok = false)
                        return@OutlinedButton
                    }
                    notice = null
                    queriedId = input.trim()
                },
            ) {
                SelectableText("照会")
            }
        }
        notice?.let { n ->
            SelectableText(
                n.text,
                color = if (n.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
        val loaded = queried ?: return@Column
        loaded.error?.let {
            SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error)
        }
        val pair = loaded.value
        if (pair == null) {
            if (loaded.error == null) SelectableText("読み込み中…")
            return@Column
        }
        val (request, revisions) = pair
        StatusBadgeInfo(request.status)
        SelectableText(
            hierarchyModificationStatusText(request.status).desc,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DetailRow("対象", "${request.target.kind} ${request.target.id}")
        DetailRow("承認者", "${request.approver.kind} ${request.approver.id}")
        DetailRow("expectedRevision", request.expectedRevision.toString())
        // Revision 一致表示。最終判定はサーバー。Task に revision は無いため取得できない。
        val currentRevision: Long? = when (request.target.kind) {
            "ACTIVITY" -> rememberLoad("hrev:${request.target.id}") {
                ApiClient.getHierarchyActivity(request.target.id).revision
            }.value
            "ORDER" -> rememberLoad("hrev:${request.target.id}") {
                ApiClient.getHierarchyOrder(request.target.id).revision
            }.value
            else -> null
        }
        DetailRow("revision一致", revisionConsistencyText(request.expectedRevision, currentRevision))
        if (revisions.isNotEmpty()) {
            SelectableText(
                "履歴: " + revisions.joinToString(" / ") { "${it.fromStatus}→${it.toStatus}" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (perms.can(GatedOperation.MANAGE_HIERARCHY) && request.status == "REQUESTED") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !decideBusy && !ApiSession.expired,
                    onClick = {
                        if (submitBlocked(decideBusy, ApiSession.expired)) return@OutlinedButton
                        decideBusy = true
                        notice = null
                        scope.launch {
                            var done: String? = null
                            try {
                                ApiClient.decideHierarchyModification(request.id, request.approver.kind, request.approver.id, true)
                                done = "承認しました。適用は「適用する」で行います。"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                val api = e as? net.kigawa.kivra.ui.api.ApiException
                                notice = ActionNotice(loadFailureText(api?.status, api?.detail), ok = false)
                            } finally {
                                decideBusy = false
                            }
                            done?.let {
                                notice = ActionNotice(it, ok = true)
                                lookupReload += 1
                            }
                        }
                    },
                ) {
                    SelectableText("承認する")
                }
                OutlinedButton(
                    enabled = !decideBusy && !ApiSession.expired,
                    onClick = {
                        if (submitBlocked(decideBusy, ApiSession.expired)) return@OutlinedButton
                        decideBusy = true
                        notice = null
                        scope.launch {
                            var done = false
                            try {
                                ApiClient.decideHierarchyModification(request.id, request.approver.kind, request.approver.id, false)
                                done = true
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                val api = e as? net.kigawa.kivra.ui.api.ApiException
                                notice = ActionNotice(loadFailureText(api?.status, api?.detail), ok = false)
                            } finally {
                                decideBusy = false
                            }
                            if (done) {
                                notice = ActionNotice("却下しました。", ok = true)
                                lookupReload += 1
                            }
                        }
                    },
                ) {
                    SelectableText("却下する")
                }
            }
        }
        if (perms.can(GatedOperation.MANAGE_HIERARCHY) && request.status == "APPROVED") {
            OutlinedButton(
                enabled = !decideBusy && !ApiSession.expired,
                onClick = {
                    if (submitBlocked(decideBusy, ApiSession.expired)) return@OutlinedButton
                    decideBusy = true
                    notice = null
                    scope.launch {
                        var done = false
                        try {
                            ApiClient.applyHierarchyModification(request.id)
                            done = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val api = e as? net.kigawa.kivra.ui.api.ApiException
                            notice = ActionNotice(loadFailureText(api?.status, api?.detail), ok = false)
                        } finally {
                            decideBusy = false
                        }
                        if (done) {
                            notice = ActionNotice("適用しました。", ok = true)
                            lookupReload += 1
                        }
                    }
                },
            ) {
                SelectableText("適用する")
            }
        }
    }
}
