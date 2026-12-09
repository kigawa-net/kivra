package net.kigawa.kivra.ui

/*
 * Hierarchy (Activity / Order / Task) の作成の純粋ロジック。画面と ApiClient に依存しない。
 * サーバー (kivra-app `HierarchyRoutes.kt` の validatedText と HIERARCHY_TEXT_MAX、core の ActivityType) の検査に合わせる。
 * 権限集合 (binds / execPerms) は送らない (作成時の記録は REST の任意項目。UI では扱わない)。
 */

/** Hierarchy の題名・説明の上限 (コードポイント)。サーバーの HIERARCHY_TEXT_MAX。 */
const val HIERARCHY_TEXT_MAX = 256

/** Activity の種別。サーバーの `ActivityType` と同じ。 */
val HIERARCHY_ACTIVITY_TYPES: List<Pair<String, String>> = listOf(
    "AI" to "AI",
    "USER" to "User (人間)",
    "SYSTEM" to "System",
)

/** Activity の実行方式。サーバーの `OperationKind` の名前と一致させる (Custom は UI では扱わない)。 */
val HIERARCHY_OPERATION_KINDS: List<Pair<String, String>> = listOf(
    "Manual" to "Manual (人間駆動)",
    "Noop" to "Noop (なし)",
    "Polling" to "Polling (定期実行・未配線)",
    "Reactive" to "Reactive (Message 駆動・未配線)",
)

const val HIERARCHY_CREATE_BAD_MESSAGE = "題名 (1〜256 文字) を確認してください。制御文字は使えません。"
const val HIERARCHY_CREATE_SENDING_MESSAGE = "作成しています…"
const val HIERARCHY_CREATE_DONE_MESSAGE = "作成しました。"

/**
 * Hierarchy の題名・説明の検査。前後の空白を除き、1〜上限コードポイント、制御文字なし。
 * 通れば trim 済みの値、通らなければ null。サーバーの validatedText と同じ条件。
 */
fun validatedHierarchyText(raw: String, max: Int = HIERARCHY_TEXT_MAX): String? {
    val text = raw.trim()
    val n = codePointCount(text)
    if (n == 0 || n > max || hasControlChars(text) || hasBidiControl(text)) return null
    return text
}

/** 作成の失敗文言。サーバーの本文は出さない。 */
fun hierarchyCreateFailureText(status: Int?): String = when (status) {
    400 -> "作成できませんでした (入力を確認してください)。"
    401 -> "ログインが必要です。再読み込みしてサインインし直してください。"
    403 -> "権限がありません (運用者のみ)。"
    404 -> "親が見つかりません。一覧を読み直してください。"
    409 -> "既に存在します。一覧を読み直してください。"
    else -> loadFailureText(status, null)
}
