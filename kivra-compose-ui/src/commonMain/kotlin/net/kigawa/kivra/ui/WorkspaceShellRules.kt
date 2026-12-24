package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiMe

/*
 * Phase 1 Workspace Shell (docs/design/19 §4.1、提案書 §1 の IDE 型レイアウト)。
 * 画面に依存しない純粋ロジックだけを持つ。描画は App.kt が行う。
 *
 * 目標: Title Bar(44) / Activity Bar(48) / Explorer(260) / Inspector(320) / Status Bar(24)。
 * 現行は PermanentDrawerSheet 200dp + 本文の 2 ペインなので、Inspector は後続で追加する前提の
 * 折りたたみ可能な 3 ペインとして扱う。狭い画面では Inspector を出さない(16 §5 のドロワー化の方針を継続)。
 */

/** 各ペインの推奨サイズ(dp)。提案書 §1 の表。 */
const val TITLE_BAR_HEIGHT_DP = 44
const val ACTIVITY_BAR_WIDTH_DP = 48
const val EXPLORER_WIDTH_DP = 260
const val INSPECTOR_WIDTH_DP = 320
const val STATUS_BAR_HEIGHT_DP = 24

/** Activity Bar の機能切替。提案書 §2 の 10 項目を現行の NavDestination に写像した subset。 */
enum class ShellActivity(val label: String) {
    EXPLORER("Explorer"),
    GRAPH("Graph"),
    APPROVALS("Approvals"),
    PERMISSIONS("Permissions"),
    EXECUTIONS("Executions"),
    SETTINGS("Settings"),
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
 * 操作主体(提案書 §5 Identity Selector)。
 * [OPERATOR] はログイン中のアカウント(権限の判定はこの主体で行い、サーバーが最終判定)。
 * [ACTIVITY] は「誰として操作しているか」の表示専用。権限は変わらない(バックエンドに acting-as は無い)。
 */
enum class ActingKind { OPERATOR, ACTIVITY }

data class ActingIdentity(val kind: ActingKind, val id: String, val label: String)

/**
 * Identity Selector の選択肢。先頭はログイン中の Operator(表示名は role)。続いて最上位の Activity。
 * Root の選択は運用者(ORDER_MANAGE を持つ)に限定するが、ここでは表示の候補だけを作り、最終判定はサーバー。
 */
fun actingAsOptions(me: ApiMe?, activities: List<ApiHierarchyActivity>): List<ActingIdentity> {
    val operator = ActingIdentity(ActingKind.OPERATOR, "operator", "Operator (${me?.role ?: "unknown"})")
    val roots = activities.filter { it.parentId == null }.map { ActingIdentity(ActingKind.ACTIVITY, it.id, it.name) }
    return listOf(operator) + roots
}

/**
 * 本人操作を [selected] の主体として行ってよいか (docs/design/23)。
 * Plan の本人操作 (招待の応答・離脱・Revision の提案・議論の送信) は、
 * 対象の Activity と選択中の主体が一致するときだけ出せる。
 * Operator ([ActingKind.OPERATOR]) は一致しない (対象は必ず Activity)。
 */
fun actingMatches(selected: ActingIdentity, subjectActivityId: String?): Boolean =
    selected.kind == ActingKind.ACTIVITY && subjectActivityId != null && selected.id == subjectActivityId

/** Root を選択肢として出してよいか。運用者(ORDER_MANAGE)だけ。取得前・失敗時は出さない。 */
fun canActAsRoot(me: ApiMe?): Boolean {
    if (me == null) return false
    return CallerPermissions.of(me).can(GatedOperation.MANAGE_ORDER)
}

/**
 * Workspace のタブ。Route のハッシュをそのままタブ id にする。最大 8 件で古いものから詰める。
 * 複数タブの永続化・ペイン分割は Phase 7 Customization の範囲で、ここでは開閉と選択だけを持つ。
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

/** タブの表示名。ページタイトルの「Kivra — 」を外し、長い名前は 20 文字で切る。 */
fun tabLabelOf(route: Route): String {
    val title = documentTitleOf(route).removePrefix("Kivra — ").ifEmpty { "Kivra" }
    return if (title.length > 20) title.take(19) + "…" else title
}

/*
 * Phase 7 Customization の永続化とキー操作(提案書 §12)。レイアウトとタブはこの端末の
 * ブラウザだけに保存する(localStorage)。読めない・壊れた値は既定に戻し、何も壊さない。
 * 複数 Workspace の名前管理は範囲外で、単一 Workspace の復元だけを持つ。
 */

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

/** タブの保存形。ハッシュを `|` でつなぐ(ハッシュはパーセント符号化済みで `|` を含まない)。 */
fun encodeWorkspaceTabs(tabs: WorkspaceTabs): String = tabs.open.joinToString("|")

/** [encodeWorkspaceTabs] の逆。解釈できないハッシュは除き、上限で詰める。 */
fun decodeWorkspaceTabs(raw: String): WorkspaceTabs {
    if (raw.isBlank()) return WorkspaceTabs()
    val open = raw.split("|").filter { it.isNotBlank() && parseRoute(it) !is Route.Invalid }.takeLast(WORKSPACE_TABS_MAX)
    return WorkspaceTabs(open = open, selected = open.lastOrNull())
}

/** キーボードショートカット(Ctrl/Cmd + キー)。ブラウザと競合するものは入れない。 */
enum class ShellShortcut { TOGGLE_EXPLORER, TOGGLE_BOTTOM, SEARCH, COMMAND }

/** 修飾キー付きのキーから操作を引く。該当なしは null。 */
fun shellShortcutOf(key: String): ShellShortcut? = when (key.lowercase()) {
    "b" -> ShellShortcut.TOGGLE_EXPLORER
    "j" -> ShellShortcut.TOGGLE_BOTTOM
    "p" -> ShellShortcut.SEARCH
    "k" -> ShellShortcut.COMMAND
    else -> null
}
