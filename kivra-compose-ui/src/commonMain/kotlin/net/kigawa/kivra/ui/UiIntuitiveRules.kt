package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyModification

/*
 * 画面を読みやすくするための表示ラベルと案内の純粋ロジック (2027-01-02 の UI 改善)。
 * サーバーの状態・種別の名前は変えず、画面に出す日本語の説明だけを持つ。
 * 表に無い値はそのまま返す (サーバーが先に値を増やしたときに隠さない)。
 */

/** Activity 種別の表示名。色分け (activityTypeColor) と対にする。 */
fun activityTypeDisplayLabel(type: String): String = when (type.uppercase()) {
    "USER" -> "人"
    "AI" -> "AI"
    "SYSTEM" -> "システム"
    else -> type
}

/** Activity の状態の表示名 (暫定値。docs/design/19 §2)。 */
fun activityStatusLabel(status: String): String = when (status.uppercase()) {
    "ACTIVE" -> "有効"
    "SUSPENDED" -> "一時停止"
    "ARCHIVED" -> "アーカイブ"
    else -> status
}

/** Hierarchy Order の状態の表示名。 */
fun hierarchyOrderStatusLabel(status: String): String = when (status.uppercase()) {
    "OPEN" -> "未完了"
    "IN_PROGRESS" -> "進行中"
    "COMPLETED" -> "完了"
    "CANCELLED" -> "中止"
    else -> status
}

/** Hierarchy Task の状態の表示名。 */
fun hierarchyTaskStatusLabel(status: String): String = when (status.uppercase()) {
    "PENDING" -> "待機中"
    "RUNNING" -> "実行中"
    "COMPLETED" -> "完了"
    "FAILED" -> "失敗"
    "CANCELLED" -> "中止"
    else -> status
}

/** Activity の Operation 種別の表示名。 */
fun operationKindLabel(kind: String): String = when (kind.lowercase()) {
    "noop" -> "なし"
    "manual" -> "手動"
    "polling" -> "定期実行"
    "reactive" -> "メッセージ駆動"
    else -> kind.ifEmpty { "なし" }
}

/** 改変要求の対象パスの表示名。 */
fun modificationPathLabel(path: String): String = when (path) {
    "name" -> "名前"
    "description" -> "説明"
    "status" -> "状態"
    "title" -> "題名"
    else -> path
}

/** 改変要求の種別の表示名。 */
fun modificationKindLabel(kind: String): String = when (kind) {
    "CREATE_CHILD" -> "子の作成"
    "UPDATE" -> "更新"
    "DELETE" -> "削除"
    else -> kind
}

/** 改変要求 1 行の要約。対象 ID は出さず、種別・操作・パス・状態を日本語で並べる。 */
fun modificationSummaryText(m: ApiHierarchyModification): String {
    val what = modificationKindLabel(m.modificationKind)
    val path = modificationPathLabel(m.targetPath)
    val target = hierarchyEntityKindText(m.target.kind)
    return "$target の$what" + if (m.targetPath.isNotBlank()) " ($path)" else ""
}

/** Run の終了ボタンの表示名。終了の選択肢 (hierarchyRunFinishOptions) の値を日本語にする。 */
fun hierarchyRunFinishActionLabel(status: String): String = when (status) {
    "SUCCEEDED" -> "成功で終了"
    "FAILED" -> "失敗で終了"
    "CANCELLED" -> "停止を確認（取消）"
    else -> status
}

/** ISO 8601 の時刻を短く表示する (分まで・UTC)。形が違う値はそのまま返す。 */
fun shortTimestamp(iso: String): String {
    if (iso.length < 16 || iso[10] != 'T') return iso
    return iso.take(16).replace('T', ' ') + " UTC"
}

/**
 * Plan の「次にすること」の案内。状態と読み込み済みの件数だけから決める (新しい遷移ルールは作らない)。
 * 状態に対応する案内が無いときは null。
 */
fun planNextStepText(status: String, plannerCount: Int?, revisionCount: Int?): String? = when (status) {
    "CREATED", "INVITING" ->
        if (plannerCount == 0) "次にすること: 参加者 (Planner) を招待して計画を始めます。"
        else if (revisionCount == 0) "次にすること: 議論して計画案 (Revision) を提案します。"
        else "次にすること: 内容を確認し、評価 (レビュー) へ進みます。"
    "PLANNING" ->
        if (revisionCount == 0) "次にすること: 計画案 (Revision) を提案します。"
        else "次にすること: 評価 (レビュー) へ進み、確定を判断します。"
    "REVIEWING" -> "次にすること: 計画案を確認して確定するか、計画へ戻します。"
    "SUSPENDED" -> "一時停止中です。計画または評価へ戻せます。"
    "FINALIZED" -> "確定済みです。「適用する」で Project を作成します。"
    "APPLYING" -> "Project へ反映中です。完了まで待ちます。"
    "APPLIED" -> "反映済みです。作成された Project を開くか、再計画できます。"
    "APPLY_FAILED" -> "反映に失敗しました。内容を確認して再適用します。"
    "CANCELLED", "ARCHIVED" -> "この計画では操作できません。"
    else -> null
}

/** 書き込み権限が無いときに操作の代わりに出す短い案内。権限があるときは null。 */
fun writePermissionHint(canWrite: Boolean): String? =
    if (canWrite) null else "表示のみ: 作成・変更には ORDER_MANAGE 権限が必要です。"

/** 階層の一覧の空状態に添える案内。作成できるなら次の操作を促し、できないなら事実だけを出す。 */
fun emptyListHint(canCreate: Boolean, createLabel: String): String? =
    if (canCreate) "「$createLabel」から作成できます。" else null
