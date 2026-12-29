package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.InspectorContent
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText

/** 右 Inspector (3 ペインの右側、docs/design/19 §4.1)。選択中のエンティティと関連画面への導線を表示する。 */
@Composable
internal fun InspectorPane(content: InspectorContent, onNavigate: (Route) -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SelectableText(
            "Inspector",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SelectableText(content.title, style = MaterialTheme.typography.titleMedium)
        content.rows.forEach { row -> DetailRow(row.label, row.value) }
        if (content.links.isNotEmpty()) {
            SelectableText("関連", style = MaterialTheme.typography.titleSmall)
            content.links.forEach { item ->
                TextButton(onClick = { onNavigate(item.target) }) {
                    SelectableText(item.label ?: item.dest.label)
                }
            }
        }
    }
}
