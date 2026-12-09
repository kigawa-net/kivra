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
import net.kigawa.kivra.ui.sortMessagesByTime

/**
 * Message Workspace (提案書 §8、docs/design/19 §4.3)。
 * Slack 型の会話 UI。見る主体(エンティティ)を選び、受信・会話・送信を切り替える。
 * 送信可否と宛先の閲覧権限はサーバーが判定する。一覧は 50 件まで。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MessagesScreen() {
    var viewerKind by remember { mutableStateOf("ACTIVITY") }
    var viewerId by remember { mutableStateOf("") }
    var reload by remember(viewerKind, viewerId) { mutableStateOf(0) }
    var tab by remember { mutableStateOf("受信") }
    var conversation by remember { mutableStateOf<String?>(null) }
    val canCreate = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    val recent = rememberLoad<List<ApiHierarchyActivity>>(Unit) { ApiClient.getHierarchyActivities() }
    val messages: Loaded<List<ApiHierarchyMessage>> = if (viewerId.isBlank()) Loaded()
    else rememberLoad(Triple(viewerKind, viewerId, reload)) {
        ApiClient.getHierarchyMessages(viewerKind, viewerId.trim())
    }
    // 見る主体を変えたら会話の選択を戻す。
    LaunchedEffect(viewerKind, viewerId) { conversation = null }
    val conversationMessages: Loaded<List<ApiHierarchyMessage>> = if (conversation == null) Loaded()
    else rememberLoad(conversation to reload) {
        ApiClient.getHierarchyMessagesByConversation(conversation!!.trim())
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        SelectableText("メッセージ", style = MaterialTheme.typography.headlineSmall)
        SelectableText(
            "エンティティ間の通信。送信可否と宛先の閲覧権限はサーバーが判定します。一覧は $MESSAGE_LIST_LIMIT 件まで。受領は各行の「受領する」。",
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
            label = { SelectableText("見る主体の ID ($viewerKind)") },
            modifier = Modifier.fillMaxWidth(),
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
                            label = { SelectableText(a.name.take(16)) },
                        )
                    }
                }
            }
        }
        if (viewerId.isBlank()) {
            SelectableText("見る主体の ID を入力するか、最近の Activity から選んでください。")
            return@Column
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("受信", "会話", "送信").forEach { name ->
                FilterChip(selected = tab == name, onClick = { tab = name }, label = { SelectableText(name) })
            }
        }
        when (tab) {
            "受信" -> LoadedList(messages, emptyText = "受信した Message がありません。") { rows ->
                SelectableText("${rows.size} 件 (最大 $MESSAGE_LIST_LIMIT 件)", style = MaterialTheme.typography.bodyMedium)
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(rows, key = { it.id }) { message -> MessageCard(message) }
                }
            }
            "会話" -> {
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
                                items(sortMessagesByTime(rows), key = { it.id }) { message -> MessageCard(message) }
                            }
                        }
                    }
                }
            }
            else -> CreateToggle("Message を送信", canCreate) {
                MessageSendForm(senderKind = viewerKind, senderId = viewerId.trim()) { reload++ }
            }
        }
    }
}
