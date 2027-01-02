package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.operationKindLabel
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.activityTypeDisplayLabel
import net.kigawa.kivra.ui.hierarchyEntityKindText
import net.kigawa.kivra.ui.hierarchyMessageTypeText
import net.kigawa.kivra.ui.parsePermLines
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiHierarchyDependencyList

/**
 * Hierarchy の作成系フォーム (Activity / Order / Task の作成、Message 送信、改変要求)。
 * 送信可否・範囲検証・承認者解決はサーバーが行い、UI は入力の下限 (空・256文字超) だけを弾く。
 * 成功時は入力を消して [onDone] を呼ぶ (呼び出し側が一覧を読み直す)。
 */
private const val HIERARCHY_TEXT_LIMIT = 256

internal fun textError(value: String): String? = when {
    value.isBlank() -> "入力してください。"
    value.length > HIERARCHY_TEXT_LIMIT -> "256 文字以内で入力してください。"
    else -> null
}

/** 権限の一括入力欄。1行1権限 (`resource: action1,action2 | constraint`)。 */
@Composable
private fun PermsInput(label: String, text: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = text, onValueChange = onChange,
        label = { SelectableText(label) },
        placeholder = { SelectableText("repo: read,write | branch=main") },
        modifier = Modifier.fillMaxWidth(),
        minLines = 2,
    )
}

@Composable
internal fun OptionDropdown(
    label: String,
    options: List<String>,
    value: String,
    display: (String) -> String = { it },
    onChange: (String) -> Unit,
) {
    var expanded by remember(value) { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            SelectableText("$label: ${display(value)}")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(text = { SelectableText(display(option)) }, onClick = {
                    expanded = false
                    onChange(option)
                })
            }
        }
    }
}

@Composable
fun ActivityCreateForm(parentId: String?, projectId: String? = null, onCreated: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember(parentId, projectId) { mutableStateOf("") }
    var description by remember(parentId, projectId) { mutableStateOf("") }
    var type by remember(parentId, projectId) { mutableStateOf("AI") }
    var domainText by remember(parentId, projectId) { mutableStateOf("") }
    var scopedText by remember(parentId, projectId) { mutableStateOf("") }
    var busy by remember(parentId, projectId) { mutableStateOf(false) }
    var error by remember(parentId, projectId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (projectId != null) {
            SelectableText(
                "プロジェクトに所属して作成 (子のプロジェクトは親と一致が必要)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = name, onValueChange = { name = it; error = null },
            label = { SelectableText("名前") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = description, onValueChange = { description = it; error = null },
            label = { SelectableText("説明") }, modifier = Modifier.fillMaxWidth(),
        )
        OptionDropdown("種別", listOf("AI", "USER", "SYSTEM"), type, display = ::activityTypeDisplayLabel) { type = it }
        PermsInput("Domain 権限の割当 (任意)", domainText) { domainText = it; error = null }
        PermsInput("Scoped 権限の割当 (任意)", scopedText) { scopedText = it; error = null }
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy,
            onClick = {
                val invalid = textError(name)
                    ?: if (description.length > HIERARCHY_TEXT_LIMIT) "256 文字以内で入力してください。" else null
                if (invalid != null) {
                    error = invalid
                    return@Button
                }
                val (domainBinds, domainError) = parsePermLines(domainText)
                if (domainError != null) {
                    error = "Domain 権限の割当: $domainError"
                    return@Button
                }
                val (scopedBinds, scopedError) = parsePermLines(scopedText)
                if (scopedError != null) {
                    error = "Scoped 権限の割当: $scopedError"
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        val id = ApiClient.createHierarchyActivity(
                            name.trim(), description.trim(), type, parentId, projectId, domainBinds, scopedBinds,
                        )
                        name = ""
                        description = ""
                        domainText = ""
                        scopedText = ""
                        onCreated(id)
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText(if (busy) "作成中…" else "作成する") }
    }
}

@Composable
fun OrderCreateForm(activityId: String, parentOrderId: String?, onCreated: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var title by remember(activityId, parentOrderId) { mutableStateOf("") }
    var description by remember(activityId, parentOrderId) { mutableStateOf("") }
    var domainText by remember(activityId, parentOrderId) { mutableStateOf("") }
    var scopedText by remember(activityId, parentOrderId) { mutableStateOf("") }
    var busy by remember(activityId, parentOrderId) { mutableStateOf(false) }
    var error by remember(activityId, parentOrderId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = title, onValueChange = { title = it; error = null },
            label = { SelectableText("題名") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = description, onValueChange = { description = it; error = null },
            label = { SelectableText("説明") }, modifier = Modifier.fillMaxWidth(),
        )
        PermsInput("Domain 権限の割当 (任意)", domainText) { domainText = it; error = null }
        PermsInput("Scoped 権限の割当 (任意)", scopedText) { scopedText = it; error = null }
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy,
            onClick = {
                val invalid = textError(title) ?: if (description.length > HIERARCHY_TEXT_LIMIT) "256 文字以内で入力してください。" else null
                if (invalid != null) {
                    error = invalid
                    return@Button
                }
                val (domainBinds, domainError) = parsePermLines(domainText)
                if (domainError != null) {
                    error = "Domain 権限の割当: $domainError"
                    return@Button
                }
                val (scopedBinds, scopedError) = parsePermLines(scopedText)
                if (scopedError != null) {
                    error = "Scoped 権限の割当: $scopedError"
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        val id = ApiClient.createHierarchyOrder(
                            title.trim(), description.trim(), activityId, parentOrderId, domainBinds, scopedBinds,
                        )
                        title = ""
                        description = ""
                        domainText = ""
                        scopedText = ""
                        onCreated(id)
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText(if (busy) "作成中…" else "作成する") }
    }
}

@Composable
fun TaskCreateForm(orderId: String, parentTaskId: String?, onCreated: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var title by remember(orderId, parentTaskId) { mutableStateOf("") }
    var description by remember(orderId, parentTaskId) { mutableStateOf("") }
    var execText by remember(orderId, parentTaskId) { mutableStateOf("") }
    var busy by remember(orderId, parentTaskId) { mutableStateOf(false) }
    var error by remember(orderId, parentTaskId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = title, onValueChange = { title = it; error = null },
            label = { SelectableText("題名") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = description, onValueChange = { description = it; error = null },
            label = { SelectableText("説明") }, modifier = Modifier.fillMaxWidth(),
        )
        PermsInput("実行権限の割当 (任意・Order の Domain 範囲内)", execText) { execText = it; error = null }
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy,
            onClick = {
                val invalid = textError(title) ?: if (description.length > HIERARCHY_TEXT_LIMIT) "256 文字以内で入力してください。" else null
                if (invalid != null) {
                    error = invalid
                    return@Button
                }
                val (execPerms, execError) = parsePermLines(execText)
                if (execError != null) {
                    error = "実行権限の割当: $execError"
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        val id = ApiClient.createHierarchyTask(
                            title.trim(), description.trim(), orderId, parentTaskId, execPerms,
                        )
                        title = ""
                        description = ""
                        execText = ""
                        onCreated(id)
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText(if (busy) "作成中…" else "作成する") }
    }
}

/** Message 送信フォーム。送信主体は今のエンティティに固定し、宛先だけを選ぶ。 */
@Composable
fun MessageSendForm(senderKind: String, senderId: String, onSent: () -> Unit) {
    val scope = rememberCoroutineScope()
    var recipientKind by remember(senderId) { mutableStateOf("ACTIVITY") }
    var recipientId by remember(senderId) { mutableStateOf("") }
    var type by remember(senderId) { mutableStateOf("REPORT") }
    var content by remember(senderId) { mutableStateOf("") }
    var busy by remember(senderId) { mutableStateOf(false) }
    var error by remember(senderId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectableText(
            "送信: $senderKind/$senderId",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OptionDropdown("宛先の種別", listOf("ACTIVITY", "ORDER", "TASK"), recipientKind, display = ::hierarchyEntityKindText) { recipientKind = it }
        OutlinedTextField(
            value = recipientId, onValueChange = { recipientId = it; error = null },
            label = { SelectableText("宛先の ID") }, modifier = Modifier.fillMaxWidth(),
        )
        OptionDropdown(
            "用途",
            listOf("INFO_SHARE", "QUESTION", "RESPONSE", "REQUEST", "PROPOSAL", "REPORT", "NOTIFY"),
            type,
            display = ::hierarchyMessageTypeText,
        ) { type = it }
        OutlinedTextField(
            value = content, onValueChange = { content = it; error = null },
            label = { SelectableText("本文") }, modifier = Modifier.fillMaxWidth(),
        )
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy,
            onClick = {
                val invalid = textError(content) ?: if (recipientId.isBlank()) "宛先の ID を入力してください。" else null
                if (invalid != null) {
                    error = invalid
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        ApiClient.sendHierarchyMessage(senderKind, senderId, recipientKind, recipientId.trim(), type, content.trim())
                        content = ""
                        onSent()
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText(if (busy) "送信中…" else "送信する") }
    }
}

/** 改変要求フォーム。対象の自己改変のみ (承認者はサーバーが解決)。 */
@Composable
fun ModificationRequestForm(
    targetKind: String,
    targetId: String,
    expectedRevision: Long,
    paths: List<String>,
    onRequested: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var targetPath by remember(targetId) { mutableStateOf(paths.firstOrNull().orEmpty()) }
    var newValue by remember(targetId) { mutableStateOf("") }
    var reason by remember(targetId) { mutableStateOf("") }
    var busy by remember(targetId) { mutableStateOf(false) }
    var error by remember(targetId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectableText(
            "対象: $targetKind/$targetId (rev $expectedRevision)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OptionDropdown("変更箇所", paths, targetPath) { targetPath = it }
        OutlinedTextField(
            value = newValue, onValueChange = { newValue = it; error = null },
            label = { SelectableText("新しい値") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = reason, onValueChange = { reason = it; error = null },
            label = { SelectableText("理由") }, modifier = Modifier.fillMaxWidth(),
        )
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy && targetPath.isNotBlank(),
            onClick = {
                val invalid = textError(newValue) ?: textError(reason)
                if (invalid != null) {
                    error = invalid
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        val id = ApiClient.requestHierarchyModification(
                            targetKind, targetId, expectedRevision, targetPath, newValue.trim(), reason.trim(),
                        )
                        newValue = ""
                        reason = ""
                        onRequested(id)
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText(if (busy) "要求中…" else "改変を要求する") }
    }
}

/** Activity の operation 更新フォーム (種別・polling 間隔)。対象の自己改変ではなく運転調整のため親の承認は要さない。 */
@Composable
fun OperationUpdateForm(
    activityId: String,
    currentKind: String,
    currentConfig: Map<String, String>,
    expectedRevision: Long,
    onUpdated: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var kind by remember(activityId, expectedRevision) { mutableStateOf(currentKind) }
    var interval by remember(activityId, expectedRevision) { mutableStateOf(currentConfig["intervalSeconds"].orEmpty()) }
    var busy by remember(activityId, expectedRevision) { mutableStateOf(false) }
    var error by remember(activityId, expectedRevision) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectableText(
            "現在: ${operationKindLabel(currentKind)}" + currentConfig.entries.joinToString(prefix = " (", postfix = ")", transform = { "${it.key}=${it.value}" }).takeIf { currentConfig.isNotEmpty() }.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OptionDropdown(
            label = "種別",
            options = listOf("noop", "manual", "polling", "reactive", "custom"),
            value = kind,
            display = { operationKindLabel(it) },
            onChange = { kind = it },
        )
        if (kind == "polling") {
            OutlinedTextField(
                value = interval, onValueChange = { interval = it; error = null },
                label = { SelectableText("intervalSeconds (5〜3600、範囲外は既定間隔)") },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy && kind.isNotBlank(),
            onClick = {
                if (kind == "polling" && interval.isNotBlank() && interval.toLongOrNull() == null) {
                    error = "intervalSeconds は整数で入力してください。"
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        ApiClient.updateHierarchyOperation(
                            activityId,
                            kind,
                            if (kind == "polling" && interval.isNotBlank()) mapOf("intervalSeconds" to interval.trim()) else null,
                            expectedRevision,
                        )
                        onUpdated()
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText("Operation を更新") }
    }
}
/** 依存関係の表示と編集 (Order/Task 共通)。循環・自己依存はサーバーが拒否する。 */
@Composable
fun DepsSection(
    depsKey: Any?,
    load: suspend () -> ApiHierarchyDependencyList,
    onAdd: suspend (String) -> Unit,
    onRemove: suspend (String) -> Unit,
    canEdit: Boolean,
) {
    val scope = rememberCoroutineScope()
    var reload by remember(depsKey) { mutableStateOf(0) }
    val deps = rememberLoad<ApiHierarchyDependencyList>(depsKey to reload, reload) { load() }
    var newId by remember(depsKey) { mutableStateOf("") }
    var busy by remember(depsKey) { mutableStateOf(false) }
    var error by remember(depsKey) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    LoadedView(deps) { value ->
        SelectableText("依存先 (${value.dependsOn.size})", style = MaterialTheme.typography.titleSmall)
        if (value.dependsOn.isEmpty()) SelectableText("なし")
        value.dependsOn.forEach { id ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    SelectableText(id, style = MaterialTheme.typography.bodyMedium)
                    if (canEdit) {
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                busy = true
                                error = null
                                scope.launch {
                                    try {
                                        onRemove(id)
                                        reload++
                                    } catch (e: Exception) {
                                        error = loadErrorMessage(e)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { SelectableText("外す") }
                    }
                }
            }
        }
        SelectableText("被依存 (${value.dependents.size})", style = MaterialTheme.typography.titleSmall)
        if (value.dependents.isEmpty()) SelectableText("なし")
        value.dependents.forEach { id ->
            SelectableText(id, style = MaterialTheme.typography.bodyMedium)
        }
    }
    if (canEdit) {
        OutlinedTextField(
            value = newId, onValueChange = { newId = it; error = null },
            label = { SelectableText("依存先の ID") }, modifier = Modifier.fillMaxWidth(),
        )
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy && newId.isNotBlank(),
            onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        onAdd(newId.trim())
                        newId = ""
                        reload++
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText("依存を追加") }
    }
}

/** 作成フォームの開閉ボタン。権限が無い利用者には出さない。 */
@Composable
fun CreateToggle(
    label: String,
    canCreate: Boolean,
    openSignal: Int = 0,
    onOpened: () -> Unit = {},
    content: @Composable () -> Unit,
) {
    if (!canCreate) return
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(openSignal) {
        if (openSignal > 0) {
            open = true
            onOpened()
        }
    }
    Column {
        TextButton(onClick = { open = !open }) { SelectableText(if (open) "閉じる" else label) }
        if (open) content()
    }
}
