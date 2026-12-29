package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiRun

/*
 * Run の一覧・詳細の表示の純粋な部分。利用データ(dev DB の development_runs、2026-12 時点)では
 * 完了まで平均 8 時間・最長 5 日超かかり、終端 Run の 4 割強が失敗なため、
 * 「どれくらい掛かっているか」と「失敗の種別」を一覧で掴めるようにする。
 * 表示の文言・判定はここで決め、画面(wasmJsMain)は結果を出すだけ。
 */

/** Run の終端の状態。これ以降は更新されない(COMPLETED / FAILED / CANCELLED)。UNKNOWN は解放まで占有が続くので終端ではない。 */
fun runIsTerminal(state: String): Boolean = state == "COMPLETED" || state == "FAILED" || state == "CANCELLED"

/**
 * 2 時刻の差を短い日本語にする(`45秒`、`23分`、`8時間3分`、`3日5時間`)。
 * 1 時間未満は分だけ、1 日未満は時間と分、それ以上は日と時間。分・時間が 0 なら省く。
 * [toMs] が [fromMs] 以前(時計のずれ・データ不備)は空文字(表示しない)。
 */
fun durationText(fromMs: Long, toMs: Long): String {
    val diff = toMs - fromMs
    if (diff <= 0) return ""
    val seconds = diff / 1000L
    if (seconds < 60) return "${seconds}秒"
    val minutes = seconds / 60L
    if (minutes < 60) return "${minutes}分"
    val hours = minutes / 60L
    val restMinutes = minutes % 60L
    if (hours < 24) return if (restMinutes == 0L) "${hours}時間" else "${hours}時間${restMinutes}分"
    val days = hours / 24L
    val restHours = hours % 24L
    return if (restHours == 0L) "${days}日" else "${days}日${restHours}時間"
}

/**
 * Run の所要時間・経過時間の行(`所要時間: 8時間3分` など)。
 * 終端の Run は作成から最終更新までを「所要時間」、それ以外は作成から現在までを「経過時間」で出す。
 * 時刻が読めない、または終端の Run で更新時刻が作成時刻以前のときは空文字(行を出さない)。
 */
fun runDurationText(state: String, createdAt: String?, updatedAt: String?, nowMs: Long): String {
    val created = parseInstantMillis(createdAt) ?: return ""
    if (runIsTerminal(state)) {
        val updated = parseInstantMillis(updatedAt) ?: return ""
        val text = durationText(created, updated)
        return if (text.isEmpty()) "" else "所要時間: $text"
    }
    if (nowMs <= created) return ""
    return "経過時間: " + durationText(created, nowMs)
}

/**
 * PR 待ちの放置のしきい値(24 時間)。利用データでは PULL_REQUEST から完了までの平均が 8 時間、放置された PR は
 * 平均 2 日後に閉じられていたため、平均を大きく超えて待っているものを目立たせる。
 */
const val PULL_REQUEST_STALE_MS = 24L * 3_600_000L

/**
 * 実装(DEVELOPING)が長引くしきい値(15 分)。利用データでは成功した実行の中央値が 2 分程度(78 件中 44 件が 2 分未満、
 * 15 分超は 1 件だけ)なのに対し、CLI 異常終了で失敗した実行は平均 48 分・タイムアウトは平均 30 分掛かっていた。
 * 15 分を超えたら止まりかけとして目立たせる。
 */
const val DEVELOPING_STALE_MS = 15L * 60_000L

/**
 * Run の注意の文言。状態と作成からの経過で決める。
 * - PULL_REQUEST で [PULL_REQUEST_STALE_MS] 以上 → 「24 時間以上、レビュー・マージ待ちです」
 * - DEVELOPING で [DEVELOPING_STALE_MS] 以上 → 「15 分以上、実装が終わりません（通常は 2 分程度）」
 * それ以外・時刻が読めないときは空文字(出さない)。
 */
fun runWaitNotice(state: String, createdAt: String?, nowMs: Long): String {
    val created = parseInstantMillis(createdAt) ?: return ""
    val elapsed = nowMs - created
    return when (state) {
        "PULL_REQUEST" -> if (elapsed >= PULL_REQUEST_STALE_MS) "24 時間以上、レビュー・マージ待ちです" else ""
        "DEVELOPING" -> if (elapsed >= DEVELOPING_STALE_MS) "15 分以上、実装が終わりません（通常は 2 分程度）" else ""
        else -> ""
    }
}

/**
 * Run の一覧の絞り込み。[label] はチップの表示。
 * 「実行中」は終端でないもの全部(UNKNOWN の解放待ちを含む)。「PR 待ち」は人がレビュー・マージするのを待つ
 * PULL_REQUEST。「失敗・中止」は FAILED と CANCELLED。「完了」は COMPLETED。
 */
enum class RunListFilter(val label: String) {
    ALL("すべて"),
    ACTIVE("実行中"),
    WAITING_MERGE("PR 待ち"),
    ENDED_NOT_OK("失敗・中止"),
    COMPLETED_ONLY("完了"),
}

/**
 * Run が [filter] の条件に合うか。知らない状態は終端でないものとして「実行中」に含める(消してしまわないため)。
 * 「PR 待ち」は「実行中」の一部でもある(待っていても終端ではない)。
 */
fun runMatchesFilter(state: String, filter: RunListFilter): Boolean = when (filter) {
    RunListFilter.ALL -> true
    RunListFilter.ACTIVE -> !runIsTerminal(state)
    RunListFilter.WAITING_MERGE -> state == "PULL_REQUEST"
    RunListFilter.ENDED_NOT_OK -> state == "FAILED" || state == "CANCELLED"
    RunListFilter.COMPLETED_ONLY -> state == "COMPLETED"
}

/** 各絞り込みの件数(チップの「すべて 12」など)。[runs] は表示中の一覧と同じ順序・内容。 */
fun runFilterCounts(runs: List<ApiRun>): Map<RunListFilter, Int> {
    val counts = mutableMapOf<RunListFilter, Int>()
    for (filter in RunListFilter.entries) counts[filter] = 0
    for (run in runs) {
        counts[RunListFilter.ALL] = counts.getValue(RunListFilter.ALL) + 1
        for (filter in RunListFilter.entries) {
            if (filter != RunListFilter.ALL && runMatchesFilter(run.state, filter)) {
                counts[filter] = counts.getValue(filter) + 1
            }
        }
    }
    return counts
}

/**
 * 絞り込みのときの並び。PR 待ちは待っている時間が長いもの(作成が早いもの)を先に出し、放置を早く見つけられるようにする
 * (利用データでは放置された PR は平均 2 日後に閉じられていた)。それ以外の絞り込みは一覧の順(新しい順)のまま。
 * 作成時刻が読めない Run は後ろに回す(同順位は元の順を保つ)。
 */
fun sortedRunsForFilter(runs: List<ApiRun>, filter: RunListFilter): List<ApiRun> =
    if (filter == RunListFilter.WAITING_MERGE) {
        runs.sortedBy { parseInstantMillis(it.createdAt) ?: Long.MAX_VALUE }
    } else {
        runs
    }

/**
 * 再投入できる Run の内容(タイトルと本文)。失敗・解放(CANCELLED)された自己開発の Run だけ。
 * 利用データでは 135 Run 中 33 件が同じタイトルの再投入で、同じ題名を 5〜7 回出し直した例もあった。
 * 未分類(疑似プロジェクト)や題名・本文が検査を通らない Run は対象外(null)。
 */
data class RunResubmit(val title: String, val body: String)

private val RESUBMITTABLE_STATES = setOf("FAILED", "CANCELLED")

fun runResubmitContent(run: ApiRun): RunResubmit? {
    if (run.mode != "SELF_DEV") return null
    if (run.state !in RESUBMITTABLE_STATES) return null
    val projectId = run.projectId ?: return null
    if (isUnassigned(projectId)) return null
    val title = validatedTaskTitle(run.title) ?: return null
    val body = validatedBody(run.taskBody.orEmpty()) ?: return null
    return RunResubmit(title, body)
}

/** 失敗サマリーの 1 項目(理由の短い表示と件数)。 */
data class FailureCount(val label: String, val count: Int)

/** 理由の表示の上限(上位この数だけ出し、残りは「ほか N 種」にまとめる)。 */
const val FAILURE_SUMMARY_TOP = 3

/**
 * 失敗 Run の理由の要約の項目(件数の多い順)。[runs] の FAILED だけを数える。FAILED が無ければ null。
 * 理由が記録されていない失敗は「理由の記録なし」として数える。
 */
fun failureReasonCounts(runs: List<ApiRun>): List<FailureCount>? {
    val failed = runs.filter { it.state == "FAILED" }
    if (failed.isEmpty()) return null
    val counts = LinkedHashMap<String, Int>()
    for (run in failed) {
        val label = runReasonShortText(run.reasonCode).ifEmpty { "理由の記録なし" }
        counts[label] = (counts[label] ?: 0) + 1
    }
    return counts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .map { FailureCount(it.key, it.value) }
}

/**
 * 失敗 Run の理由の要約文(`失敗 12 件の理由: CLI が異常終了した 8、変更が無く終了しました 2、ほか 1 種`)。
 * 種別が [FAILURE_SUMMARY_TOP] を超えるときは上位だけ出し、残りの種別数を「ほか」にまとめる。
 * 失敗が無ければ null(行を出さない)。
 */
fun failureReasonSummary(runs: List<ApiRun>): String? {
    val counts = failureReasonCounts(runs) ?: return null
    val total = counts.sumOf { it.count }
    val top = counts.take(FAILURE_SUMMARY_TOP)
    val rest = counts.size - top.size
    val parts = top.map { "${it.label} ${it.count}" }
    val restText = if (rest > 0) "、ほか $rest 種" else ""
    return "失敗 $total 件の理由: " + parts.joinToString("、") + restText
}
