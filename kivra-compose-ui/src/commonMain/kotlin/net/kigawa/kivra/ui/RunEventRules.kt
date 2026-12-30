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
