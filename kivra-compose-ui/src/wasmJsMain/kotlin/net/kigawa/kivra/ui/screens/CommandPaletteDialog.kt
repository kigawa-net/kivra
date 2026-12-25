package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.PaletteCommand
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.filterPaletteCommands

/** コマンドパレット (Ctrl/Cmd+K)。コマンドを絞り込み、選ぶと実行して閉じる。 */
@Composable
internal fun CommandPaletteDialog(onCommand: (PaletteCommand) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val commands = filterPaletteCommands(query)
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { SelectableText("閉じる") } },
        title = { SelectableText("コマンドパレット") },
        text = {
            Column(Modifier.fillMaxWidth().widthIn(max = 480.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { SelectableText("コマンド (画面・操作)") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                if (commands.isEmpty()) {
                    SelectableText("該当するコマンドがありません。")
                }
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(commands) { command ->
                        Column(
                            Modifier.fillMaxWidth().clickable {
                                onCommand(command)
                                onDismiss()
                            }.padding(vertical = 8.dp),
                        ) {
                            SelectableText(command.label, style = MaterialTheme.typography.bodyMedium)
                            if (command.hint.isNotBlank()) {
                                SelectableText(
                                    command.hint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
    )
}
