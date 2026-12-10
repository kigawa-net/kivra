package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiMe

/*
 * Workspace Shell の純粋ロジック。画面に依存しない。
 * 目標: Title Bar(44) / Activity Bar(48) / Explorer(260) / Inspector(320) / Status Bar(24)。
 * レイアウトとタブはこの端末に保存し、次回に復元する (Phase 7)。複数 Workspace の名前管理は範囲外。
 */

/** 各ペインの推奨サイズ(dp)。 */
const val TITLE_BAR_HEIGHT_DP = 44
const val ACTIVITY_BAR_WIDTH_DP = 48
const val EXPLORER_WIDTH_DP = 260
const val INSPECTOR_WIDTH_DP = 320
const val STATUS_BAR_HEIGHT_DP = 24

/** Activity Bar の機能切替。短い表示名は Activity Bar に出す。 */
enum class ShellActivity(val label: String, val short: String) {
    EXPLORER("Explorer", "探"),
    GRAPH("Graph", "図"),
    APPROVALS("Approvals", "承"),
    PERMISSIONS("Permissions", "権"),
    EXECUTIONS("Executions", "実"),
    SETTINGS("Settings", "設"),
}

/** Activity Bar の選択から Explorer に出す見出し。 */
fun explorerTitleOf(activity: ShellActivity): String = when (activity) {
    ShellActivity.EXPLORER -> "Explorer"
    ShellActivity.GRAPH -> "Graph"
    ShellActivity.APPROVALS -> "Approvals"
    ShellActivity.PERMISSIONS -> "Permissions"
    ShellActivity.EXECUTIONS -> "Executions"
    ShellActivity.SETTINGS -> "Settings"
}

/** シェルの開閉状態。すべて既定は開く。狭い画面では呼び出し側が inspector を閉じる。 */
data class ShellLayout(
    val explorerVisible: Boolean = true,
    val inspectorVisible: Boolean = true,
    val bottomVisible: Boolean = false,
    val activity: ShellActivity = ShellActivity.EXPLORER,
)

/** Explorer の表示・非表示を切り替える(Ctrl+B 相当)。 */
fun ShellLayout.toggleExplorer(): ShellLayout = copy(explorerVisible = !explorerVisible)

/** Inspector の表示・非表示を切り替える。 */
fun ShellLayout.toggleInspector(): ShellLayout = copy(inspectorVisible = !inspectorVisible)

/** Bottom Panel の表示・非表示を切り替える(Ctrl+J 相当)。 */
fun ShellLayout.toggleBottom(): ShellLayout = copy(bottomVisible = !bottomVisible)

/** Activity Bar の選択。同じ項目を選び直しても Explorer は閉じない。 */
fun ShellLayout.selectActivity(next: ShellActivity): ShellLayout = copy(activity = next, explorerVisible = true)

/**
 * 操作主体。OPERATOR はログイン中のアカウント (権限の判定はこの主体で行い、サーバーが最終判定)。
 * ACTIVITY は「誰として操作しているか」の表示専用。権限は変わらない (バックエンドに acting-as は無い)。
 */
enum class ActingKind { OPERATOR, ACTIVITY }

data class ActingIdentity(val kind: ActingKind, val id: String, val label: String)

/** Identity Selector の選択肢。先頭はログイン中の Operator。 */
fun actingAsOptions(me: ApiMe?): List<ActingIdentity> =
    listOf(ActingIdentity(ActingKind.OPERATOR, "operator", "Operator (${me?.role ?: "unknown"})"))

/** Root を選択肢として出してよいか。運用者 (ORDER_MANAGE) だけ。取得前・失敗時は出さない。 */
fun canActAsRoot(me: ApiMe?): Boolean {
    if (me == null) return false
    return CallerPermissions.of(me).can(GatedOperation.MANAGE_ORDER)
}

/**
 * Workspace のタブ。Route のハッシュをそのままタブ id にする。最大 8 件で古いものから詰める。
 * 複数タブの永続化・ペイン分割は範囲外で、ここでは開閉と選択だけを持つ。
 */
const val WORKSPACE_TABS_MAX = 8

data class WorkspaceTabs(val open: List<String> = emptyList(), val selected: String? = null)

/** タブを開く。既にあれば選択だけ移す。 */
fun WorkspaceTabs.openTab(hash: String): WorkspaceTabs {
    val next = (open.filter { it != hash } + hash).takeLast(WORKSPACE_TABS_MAX)
    return copy(open = next, selected = hash)
}

/** タブを閉じる。選択中を閉じたら末尾を選択する。 */
fun WorkspaceTabs.closeTab(hash: String): WorkspaceTabs {
    val next = open.filter { it != hash }
    val nextSelected = if (selected == hash) next.lastOrNull() else selected
    return copy(open = next, selected = nextSelected)
}

/** タブを選ぶ。開いていないハッシュは無視する。 */
fun WorkspaceTabs.selectTab(hash: String): WorkspaceTabs =
    if (hash in open) copy(selected = hash) else this

/** ShellLayout の保存形。「E1I1B0:EXPLORER」(Explorer/Inspector/Bottom の開閉 + Activity)。 */
fun encodeShellLayout(layout: ShellLayout): String {
    val panes = (if (layout.explorerVisible) "1" else "0") +
        (if (layout.inspectorVisible) "1" else "0") +
        (if (layout.bottomVisible) "1" else "0")
    return "E${panes[0]}I${panes[1]}B${panes[2]}:${layout.activity.name}"
}

/** [encodeShellLayout] の逆。形が合わなければ既定に戻す。 */
fun decodeShellLayout(raw: String): ShellLayout {
    val panes = Regex("^E([01])I([01])B([01]):([A-Z_]+)$").matchEntire(raw) ?: return ShellLayout()
    val activity = ShellActivity.entries.firstOrNull { it.name == panes.groupValues[4] } ?: ShellActivity.EXPLORER
    return ShellLayout(
        explorerVisible = panes.groupValues[1] == "1",
        inspectorVisible = panes.groupValues[2] == "1",
        bottomVisible = panes.groupValues[3] == "1",
        activity = activity,
    )
}

/** タブの保存形。ハッシュを `|` でつなぐ (ハッシュはパーセント符号化済みで `|` を含まない)。 */
fun encodeWorkspaceTabs(tabs: WorkspaceTabs): String = tabs.open.joinToString("|")

/** [encodeWorkspaceTabs] の逆。解釈できないハッシュは除き、上限で詰める。 */
fun decodeWorkspaceTabs(raw: String): WorkspaceTabs {
    if (raw.isBlank()) return WorkspaceTabs()
    val open = raw.split("|").filter { it.isNotBlank() && parseRoute(it) !is Route.Invalid }.takeLast(WORKSPACE_TABS_MAX)
    return WorkspaceTabs(open = open, selected = open.lastOrNull())
}

/** キーボードショートカット (Ctrl/Cmd + キー)。ブラウザと競合するものは入れない。 */
enum class ShellShortcut { TOGGLE_EXPLORER, TOGGLE_BOTTOM, SEARCH, COMMAND }

/** 修飾キー付きのキーから操作を引く。該当なしは null。 */
fun shellShortcutOf(key: String): ShellShortcut? = when (key.lowercase()) {
    "b" -> ShellShortcut.TOGGLE_EXPLORER
    "j" -> ShellShortcut.TOGGLE_BOTTOM
    "p" -> ShellShortcut.SEARCH
    "k" -> ShellShortcut.COMMAND
    else -> null
}
