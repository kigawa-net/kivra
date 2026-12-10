package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.MESSAGE_LIST_LIMIT
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiHierarchyMessage
import net.kigawa.kivra.ui.conversationIdsOf
import net.kigawa.kivra.ui.hierarchyEntityKindText
import net.kigawa.kivra.ui.hierarchyMessageTypeText
import net.kigawa.kivra.ui.sortMessagesByTime

/**
 * Message ワークスペース。見る主体 (エンティティ) を選び、受信・会話を切り替える。
 * 送信は受信タブのフォームで行う (送信主体は見る主体に固定)。送信可否と宛先の閲覧権限はサーバーが判定する。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MessagesScreen() {
    var viewerKind by remember { mutableStateOf("ACTIVITY") }
    var viewerId by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf("受信") }
    var conversation by remember { mutableStateOf<String?>(null) }
    val canCreate = LocalCallerPermissions.current.can(GatedOperation.MANAGE_HIERARCHY)
    val recent = rememberLoad(Unit) { ApiClient.getHierarchyActivities() }
    val messages: Loaded<List<ApiHierarchyMessage>> = if (viewerId.isBlank()) Loaded()
    else rememberLoad("$viewerKind:$viewerId") { ApiClient.getHierarchyMessages(viewerKind, viewerId.trim()) }

    // 見る主体を変えたら会話の選択を戻す。
    LaunchedEffect(viewerKind, viewerId) { conversation = null }
    val conversationMessages: Loaded<List<ApiHierarchyMessage>> = if (conversation == null) Loaded()
    else rememberLoad("conv:$conversation") {
        ApiClient.getHierarchyMessagesByConversation(conversation!!.trim())
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("メッセージ", style = MaterialTheme.typography.headlineSmall)
        SelectableText(
            "エンティティ間の通信。送信可否と宛先の閲覧権限はサーバーが判定します。一覧は $MESSAGE_LIST_LIMIT 件まで。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("ACTIVITY", "ORDER", "TASK").forEach { kind ->
                FilterChip(
                    selected = viewerKind == kind,
                    onClick = { viewerKind = kind },
                    label = { SelectableText(kind) },
                )
            }
        }
        OutlinedTextField(
            value = viewerId,
            onValueChange = { viewerId = it },
            label = { SelectableText("見る主体の id ($viewerKind)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        LoadedView(recent) { rows ->
            if (rows.isNotEmpty()) {
                SelectableText(
                    "最近の Activity から選ぶ",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rows.take(12).forEach { a ->
                        FilterChip(
                            selected = viewerKind == "ACTIVITY" && viewerId == a.id,
                            onClick = { viewerKind = "ACTIVITY"; viewerId = a.id },
                            label = { SelectableText(a.name.ifBlank { a.id }.take(16)) },
                        )
                    }
                }
            }
        }
        if (viewerId.isBlank()) {
            SelectableText("見る主体の id を入力するか、最近の Activity から選んでください。")
            return@Column
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("受信", "会話").forEach { name ->
                FilterChip(selected = tab == name, onClick = { tab = name }, label = { SelectableText(name) })
            }
        }
        when (tab) {
            "受信" -> HierarchyMessagesSection(
                recipientKind = viewerKind,
                recipientId = viewerId.trim(),
                senderKind = viewerKind,
                senderId = viewerId.trim(),
            )
            else -> {
                val options = messages.value?.let { conversationIdsOf(it) } ?: emptyList()
                if (options.isEmpty()) {
                    LoadedView(messages) {
                        SelectableText("会話がありません。先に受信の一覧が読めることを確認してください。")
                    }
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        options.take(12).forEach { id ->
                            FilterChip(
                                selected = conversation == id,
                                onClick = { conversation = id },
                                label = { SelectableText(id.take(8)) },
                            )
                        }
                    }
                    if (conversation == null) {
                        SelectableText("会話を選んでください。")
                    } else {
                        LoadedList(conversationMessages, emptyText = "この会話の Message がありません。") { rows ->
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(sortMessagesByTime(rows), key = { it.id }) { message ->
                                    Card(modifier = Modifier.fillMaxWidth()) {
                                        Column(modifier = Modifier.padding(12.dp)) {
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
                    }
                }
            }
        }
        if (!canCreate) {
            SelectableText(
                "送信は運用者のみです (MANAGE_HIERARCHY)。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
