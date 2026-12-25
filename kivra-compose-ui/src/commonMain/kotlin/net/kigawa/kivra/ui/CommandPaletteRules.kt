package net.kigawa.kivra.ui

/**
 * コマンドパレット (Ctrl/Cmd+K、docs/design/19 §4.1 / §7 Phase 7)。
 * 画面・操作を名前とキーワードで絞り込む。実行は呼び出し側 (App.kt / CommandPaletteDialog) が行う。
 */
enum class PaletteCommand(val label: String, val hint: String = "", val keywords: List<String> = emptyList()) {
    OPEN_ACTIVITIES("Root Operation (Activities) を開く", "Activities", listOf("activities", "root", "activity", "tree")),
    OPEN_PLANS("計画一覧を開く", "Plans", listOf("plans", "plan", "計画")),
    NEW_PLAN("新しい Plan を作る", "Plans / New", listOf("plan", "new", "create", "計画")),
    OPEN_MESSAGES("メッセージを開く", "Messages", listOf("messages", "message", "inbox")),
    OPEN_SEARCH("検索を開く", "Ctrl/Cmd+P", listOf("search", "find", "検索")),
    TOGGLE_EXPLORER("サイドバーを切り替える", "Ctrl/Cmd+B", listOf("sidebar", "explorer", "toggle")),
    TOGGLE_INSPECTOR("Inspector を切り替える", "", listOf("inspector", "toggle", "pane")),
    TOGGLE_BOTTOM("Bottom Panel を切り替える", "Ctrl/Cmd+J", listOf("bottom", "panel", "output", "toggle", "ctrl+j", "cmd+j")),
    REFRESH("表示を更新する", "更新", listOf("refresh", "reload", "更新")),
}

/** クエリでコマンドを絞り込む。空なら全件、該当なしは空。 */
fun filterPaletteCommands(query: String): List<PaletteCommand> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return PaletteCommand.entries
    return PaletteCommand.entries.filter { command ->
        command.label.lowercase().contains(q) ||
            command.hint.lowercase().contains(q) ||
            command.keywords.any { it.contains(q) }
    }
}
