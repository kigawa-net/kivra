package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiRunEvent

/*
 * Run 詳細の「状態の経過」(イベントのタイムライン)の純粋な部分。利用データ(dev DB、1479 件、2026-12 時点)では
 * 自動マージの判定(AUTO_MERGE_JUDGED)が 440 件・1 Run に最大 48 件記録されており、状態の変更が埋もれていた。
 * 2 件以上あるときは 1 行にまとめ、最後の判定の位置に置く。
 */

/** タイムラインで 1 行にまとめる出来事の action。 */
const val AUTO_MERGE_JUDGED_ACTION = "AUTO_MERGE_JUDGED"

/** タイムラインの 1 行。 */
sealed interface RunTimelineEntry {
    /** そのまま 1 件で出す出来事。 */
    data class Event(val event: ApiRunEvent) : RunTimelineEntry

    /**
     * まとめた自動マージの判定。件数と結果の内訳([results] は結果コードと回数)、理由の内訳([reasons] は理由コードと回数。
     * 理由の無い判定は含まない)、期間(最初と最後の時刻)。
     */
    data class AutoMergeJudgements(
        val count: Int,
        val firstAt: String,
        val lastAt: String,
        val results: List<Pair<String, Int>>,
        val reasons: List<Pair<String, Int>>,
    ) : RunTimelineEntry
}

/**
 * イベントの並び([events] は時刻の古い順)をタイムラインの行にする。
 * 自動マージの判定が 2 件以上あるときは 1 行([RunTimelineEntry.AutoMergeJudgements])にまとめ、最後の判定の位置に置く。
 * 結果の内訳は回数の多い順、同数は結果コードの順。理由([ApiRunEvent.reasonCode])の内訳も同じ順でまとめる。
 * 判定が 0〜1 件のときは全てそのままの出来事として出す。
 */
fun runTimeline(events: List<ApiRunEvent>): List<RunTimelineEntry> {
    val judged = events.filter { it.action == AUTO_MERGE_JUDGED_ACTION }
    if (judged.size < 2) return events.map { RunTimelineEntry.Event(it) }
    val lastJudgedIndex = events.indexOfLast { it.action == AUTO_MERGE_JUDGED_ACTION }
    val counts = LinkedHashMap<String, Int>()
    for (event in judged) counts[event.result] = (counts[event.result] ?: 0) + 1
    val results = counts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .map { it.key to it.value }
    val reasonCounts = LinkedHashMap<String, Int>()
    for (event in judged) {
        val reason = event.reasonCode
        if (!reason.isNullOrEmpty()) reasonCounts[reason] = (reasonCounts[reason] ?: 0) + 1
    }
    val reasons = reasonCounts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .map { it.key to it.value }
    val summary = RunTimelineEntry.AutoMergeJudgements(
        count = judged.size,
        firstAt = judged.first().occurredAt,
        lastAt = judged.last().occurredAt,
        results = results,
        reasons = reasons,
    )
    val out = ArrayList<RunTimelineEntry>(events.size)
    events.forEachIndexed { index, event ->
        if (event.action == AUTO_MERGE_JUDGED_ACTION) {
            if (index == lastJudgedIndex) out.add(summary)
        } else {
            out.add(RunTimelineEntry.Event(event))
        }
    }
    return out
}

/**
 * まとめた自動マージの判定の理由の内訳。回数の多い順に最大 [max] 種を「PR が開いていない 3 回・チェックの実行待ち 1 回」と並べ、
 * 残りがあれば「ほか N 種」を付ける。理由が無ければ空文字。
 */
fun autoMergeReasonsText(reasons: List<Pair<String, Int>>, max: Int = 3): String {
    if (reasons.isEmpty()) return ""
    val shown = reasons.take(max).joinToString("・") { (code, count) -> "${autoMergeReasonShortText(code)} $count 回" }
    val rest = reasons.size - max
    return if (rest > 0) "$shown ほか $rest 種" else shown
}

/**
 * 判定の理由から、次に何が起きるか・誰が動くべきかの 1 行の案内。利用データでは同じ理由が繰り返し記録されており
 * （NOT_AUTO_APPROVED 53 回などは運用者の判断待ち、CHECK_PENDING 61 回は自動で再判定される待ち）、
 * 「待ち」と「運用者の判断が必要」の区別が分からなかった。案内の無い理由（知らないコード、判定の理由が無い ELIGIBLE など）は null。
 * 文言は結果(対象外/保留)のどちらにも当てはまるように書く(内訳は別の行が出す)。
 */
fun autoMergeGuidanceText(topReason: String?): String? = when (topReason) {
    "NOT_AUTO_APPROVED", "OPERATOR_APPROVED_TASK", "INCIDENT_FIX" ->
        "自動マージの対象外です。運用者がマージを判断します"
    "CHECK_PENDING" -> "GitHub のチェックの実行を待っています。終わると自動で再判定します"
    "CHECK_PENDING_TIMEOUT" -> "チェックの待ち時間が上限を超えたため、自動マージは止まっています。運用者が確認します"
    "CHECK_MISSING", "CHECK_NOT_SUCCESS" -> "必須チェックがそろっていないため、マージできません。CI の結果を確認してください"
    "REVIEW_PENDING" -> "PR の AI レビューの結果を待っています"
    "REVIEW_NOT_PASS" -> "AI レビューが通過していないため、自動ではマージしません。レビューの指摘を確認してください"
    "MAIN_CI_NOT_GREEN" -> "main の CI が成功でないため、自動マージは止まっています"
    "PR_NOT_OPEN" -> "PR が開いていません（マージ済みかクローズ済みです）"
    "PR_UNREADABLE" -> "PR を読めなかったため判定を飛ばしました。自動で再判定します"
    "DAILY_LIMIT", "HOURLY_LIMIT", "CONCURRENCY_LIMIT" -> "自動マージの回数の上限で待っています。時間が経つと自動で再判定します"
    "PATH_OUT_OF_SCOPE", "TOO_MANY_FILES", "TOO_MANY_LINES", "FILES_OUT_OF_RANGE",
    "STATUS_NOT_ALLOWED", "MODE_NOT_REGULAR", "POLICY_VIOLATION" ->
        "PR の変更が自動マージの基準を超えています（運用者がマージを判断します）"
    "HEAD_MISMATCH", "REBOUND_NOT_ELIGIBLE", "BINDING_MISMATCH" ->
        "PR と Run の結び付きが変わっているため、自動マージは止まっています"
    "HOLD_LABEL", "DRAFT" -> "PR 側の理由（下書き、保留ラベル）で自動マージは止まっています"
    "PAUSED", "FLAG_OFF", "BREAKER_OPEN" -> "機能が一時停止しているため、自動マージは判定していません"
    else -> null
}
