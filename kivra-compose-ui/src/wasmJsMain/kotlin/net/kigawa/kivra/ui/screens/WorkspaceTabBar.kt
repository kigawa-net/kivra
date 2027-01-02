package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.WorkspaceTabs
import net.kigawa.kivra.ui.parseRoute
import net.kigawa.kivra.ui.tabLabelOf

/**
 * PC/タブレットのタブ列。開いているルートを最大 8 件まで並べる。
 * ラベルは実体の名前を添える ([entityName]) ので、同じ「Activity」というタブが並ばない。
 * スマホ (1 ペイン) では出さない (1 画面ずつ遷移し、パンくずと「戻る」で移動する)。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceTabBar(
    tabs: WorkspaceTabs,
    entityName: (String) -> String? = { null },
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
) {
    if (tabs.open.size <= 1) return
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        tabs.open.forEach { hash ->
            val label = tabLabelOf(parseRoute(hash), entityName)
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = hash == tabs.selected,
                    onClick = { onSelect(hash) },
                    label = { SelectableText(label) },
                )
                TextButton(onClick = { onClose(hash) }) { SelectableText("×") }
            }
        }
    }
}
