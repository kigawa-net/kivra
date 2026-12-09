package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import net.kigawa.kivra.ui.HIERARCHY_ACTIVITY_TYPES
import net.kigawa.kivra.ui.HIERARCHY_CREATE_BAD_MESSAGE
import net.kigawa.kivra.ui.HIERARCHY_CREATE_DONE_MESSAGE
import net.kigawa.kivra.ui.HIERARCHY_CREATE_SENDING_MESSAGE
import net.kigawa.kivra.ui.HIERARCHY_OPERATION_KINDS
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiException
import net.kigawa.kivra.ui.api.ApiSession
import net.kigawa.kivra.ui.hierarchyCreateFailureText
import net.kigawa.kivra.ui.submitBlocked
import net.kigawa.kivra.ui.validatedHierarchyText
import net.kigawa.kivra.ui.SelectableText

/**
 * Activity の作成フォーム。ORDER_MANAGE の人だけ出す。ID はサーバ採番。
 * 権限集合 (binds) は送らない (作成時の任意項目。UI では扱わない)。
 */
@Composable
internal fun HierarchyActivityCreateCard(parentId: String?, onCreated: (String) -> Unit) {
    if (!LocalCallerPermissions.current.can(GatedOperation.MANAGE_HIERARCHY)) return
    val scope = rememberCoroutineScope()
    var name by remember(parentId) { mutableStateOf("") }
    var description by remember(parentId) { mutableStateOf("") }
    var type by remember(parentId) { mutableStateOf("AI") }
    var operationKind by remember(parentId) { mutableStateOf("Manual") }
    var submitting by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<ActionNotice?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableText("Activity を作る", style = MaterialTheme.typography.titleSmall)
        if (parentId != null) {
            SelectableText(
                "親: Activity $parentId",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { SelectableText("名前 (必須)") },
            enabled = !submitting,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        OutlinedTextField(
            value = description,
            onValueChange = { description = it },
            label = { SelectableText("説明 (任意)") },
            enabled = !submitting,
            modifier = Modifier.fillMaxWidth(),
        )
        OptionPicker(
            label = "種別",
            options = HIERARCHY_ACTIVITY_TYPES,
            selected = type,
            onSelect = { type = it ?: "AI" },
            enabled = !submitting && !ApiSession.expired,
        )
        OptionPicker(
            label = "実行方式",
            options = HIERARCHY_OPERATION_KINDS,
            selected = operationKind,
            onSelect = { operationKind = it ?: "Manual" },
            enabled = !submitting && !ApiSession.expired,
        )
        OutlinedButton(
            enabled = !submitting && !ApiSession.expired,
            onClick = {
                if (submitBlocked(submitting, ApiSession.expired)) return@OutlinedButton
                val validName = validatedHierarchyText(name)
                val trimmedDescription = description.trim()
                if (validName == null || (trimmedDescription.isNotEmpty() && validatedHierarchyText(trimmedDescription) == null)) {
                    notice = ActionNotice(HIERARCHY_CREATE_BAD_MESSAGE, ok = false)
                    return@OutlinedButton
                }
                submitting = true
                notice = ActionNotice(HIERARCHY_CREATE_SENDING_MESSAGE, ok = true)
                scope.launch {
                    var createdId: String? = null
                    try {
                        createdId = ApiClient.createHierarchyActivity(
                            validName,
                            trimmedDescription.takeIf { it.isNotEmpty() },
                            type,
                            parentId,
                            operationKind,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        notice = ActionNotice(hierarchyCreateFailureText((e as? ApiException)?.status), ok = false)
                    } finally {
                        submitting = false
                    }
                    createdId?.let {
                        notice = ActionNotice(HIERARCHY_CREATE_DONE_MESSAGE, ok = true)
                        name = ""
                        description = ""
                        onCreated(it)
                    }
                }
            },
        ) {
            SelectableText("作成する")
        }
        notice?.let { n ->
            SelectableText(
                n.text,
                color = if (n.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** Order の作成フォーム。所属する Activity は固定。子 Order の指定は送らない。 */
@Composable
internal fun HierarchyOrderCreateCard(activityId: String, onCreated: (String) -> Unit) {
    if (!LocalCallerPermissions.current.can(GatedOperation.MANAGE_HIERARCHY)) return
    val scope = rememberCoroutineScope()
    var title by remember(activityId) { mutableStateOf("") }
    var description by remember(activityId) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<ActionNotice?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableText("Order を作る", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { SelectableText("題名 (必須)") },
            enabled = !submitting,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        OutlinedTextField(
            value = description,
            onValueChange = { description = it },
            label = { SelectableText("説明 (任意)") },
            enabled = !submitting,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = !submitting && !ApiSession.expired,
            onClick = {
                if (submitBlocked(submitting, ApiSession.expired)) return@OutlinedButton
                val validTitle = validatedHierarchyText(title)
                val trimmedDescription = description.trim()
                if (validTitle == null || (trimmedDescription.isNotEmpty() && validatedHierarchyText(trimmedDescription) == null)) {
                    notice = ActionNotice(HIERARCHY_CREATE_BAD_MESSAGE, ok = false)
                    return@OutlinedButton
                }
                submitting = true
                notice = ActionNotice(HIERARCHY_CREATE_SENDING_MESSAGE, ok = true)
                scope.launch {
                    var createdId: String? = null
                    try {
                        createdId = ApiClient.createHierarchyOrder(
                            validTitle,
                            trimmedDescription.takeIf { it.isNotEmpty() },
                            activityId,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        notice = ActionNotice(hierarchyCreateFailureText((e as? ApiException)?.status), ok = false)
                    } finally {
                        submitting = false
                    }
                    createdId?.let {
                        notice = ActionNotice(HIERARCHY_CREATE_DONE_MESSAGE, ok = true)
                        title = ""
                        description = ""
                        onCreated(it)
                    }
                }
            },
        ) {
            SelectableText("作成する")
        }
        notice?.let { n ->
            SelectableText(
                n.text,
                color = if (n.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** Task の作成フォーム。所属する Order は固定。execPerms は送らない。 */
@Composable
internal fun HierarchyTaskCreateCard(orderId: String, onCreated: (String) -> Unit) {
    if (!LocalCallerPermissions.current.can(GatedOperation.MANAGE_HIERARCHY)) return
    val scope = rememberCoroutineScope()
    var title by remember(orderId) { mutableStateOf("") }
    var description by remember(orderId) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<ActionNotice?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableText("Task を作る", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { SelectableText("題名 (必須)") },
            enabled = !submitting,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        OutlinedTextField(
            value = description,
            onValueChange = { description = it },
            label = { SelectableText("説明 (任意)") },
            enabled = !submitting,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = !submitting && !ApiSession.expired,
            onClick = {
                if (submitBlocked(submitting, ApiSession.expired)) return@OutlinedButton
                val validTitle = validatedHierarchyText(title)
                val trimmedDescription = description.trim()
                if (validTitle == null || (trimmedDescription.isNotEmpty() && validatedHierarchyText(trimmedDescription) == null)) {
                    notice = ActionNotice(HIERARCHY_CREATE_BAD_MESSAGE, ok = false)
                    return@OutlinedButton
                }
                submitting = true
                notice = ActionNotice(HIERARCHY_CREATE_SENDING_MESSAGE, ok = true)
                scope.launch {
                    var createdId: String? = null
                    try {
                        createdId = ApiClient.createHierarchyTask(
                            validTitle,
                            trimmedDescription.takeIf { it.isNotEmpty() },
                            orderId,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        notice = ActionNotice(hierarchyCreateFailureText((e as? ApiException)?.status), ok = false)
                    } finally {
                        submitting = false
                    }
                    createdId?.let {
                        notice = ActionNotice(HIERARCHY_CREATE_DONE_MESSAGE, ok = true)
                        title = ""
                        description = ""
                        onCreated(it)
                    }
                }
            },
        ) {
            SelectableText("作成する")
        }
        notice?.let { n ->
            SelectableText(
                n.text,
                color = if (n.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }
}
