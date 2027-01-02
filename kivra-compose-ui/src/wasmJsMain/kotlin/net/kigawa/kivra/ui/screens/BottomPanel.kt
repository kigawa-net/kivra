package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.WorkspaceTabs
import net.kigawa.kivra.ui.api.ApiSession
import net.kigawa.kivra.ui.documentTitleOf
import net.kigawa.kivra.ui.toHash

/**
 * Bottom Panel (Ctrl/Cmd+J、docs/design/19 §4.1)。端末に保存した開閉状態に従って出す。
 * 固定のサンプル値は置かず、今の画面・接続・セッション・タブの実状態だけを表示する。
 */
@Composable
internal fun BottomPanel(
    route: Route,
    connection: String,
    lastRefreshText: String,
    realtimeStatus: String,
    roleText: String? = null,
    tabs: WorkspaceTabs,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            SelectableText("状態パネル", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onClose) { SelectableText("閉じる") }
        }
        DetailRow("画面", documentTitleOf(route))
        roleText?.let { DetailRow("役割", it) }
        DetailRow("接続", connection)
        DetailRow("リアルタイム", realtimeStatus)
        DetailRow("最終更新", lastRefreshText)
        DetailRow("セッション", if (ApiSession.expired) "期限切れ" else "有効")
        DetailRow("開いているタブ", tabs.open.size.toString())
        SelectableText(
            "ショートカット: Ctrl/Cmd+P 検索 · Ctrl/Cmd+K コマンドパレット · Ctrl/Cmd+B サイドバー · Ctrl/Cmd+J 状態パネル",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
