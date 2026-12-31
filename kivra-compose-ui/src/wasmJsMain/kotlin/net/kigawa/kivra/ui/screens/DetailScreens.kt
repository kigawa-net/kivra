package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import net.kigawa.kivra.ui.SelectableText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.IdempotencyKeys
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.LocalSelfDevAvailability
import net.kigawa.kivra.ui.OperatorAction
import net.kigawa.kivra.ui.RUN_RELEASE_REASON_MAX
import net.kigawa.kivra.ui.ReleaseKind
import net.kigawa.kivra.ui.Route
import net.kigawa.kivra.ui.RunResubmit
import net.kigawa.kivra.ui.SESSION_EXPIRED_MESSAGE
import net.kigawa.kivra.ui.SubmitFailure
import net.kigawa.kivra.ui.SubmitKind
import net.kigawa.kivra.ui.SubmitResult
import net.kigawa.kivra.ui.TaskSignature
import net.kigawa.kivra.ui.releaseButtonLabel
import net.kigawa.kivra.ui.releaseKindOf
import net.kigawa.kivra.ui.releaseTextsOf
import net.kigawa.kivra.ui.runResubmitContent
import net.kigawa.kivra.ui.safePullRequestUrl
import net.kigawa.kivra.ui.selfDevSelectable
import net.kigawa.kivra.ui.submitBlocked
import net.kigawa.kivra.ui.taskFailureText
import net.kigawa.kivra.ui.nowMillis
import net.kigawa.kivra.ui.runDurationText
import net.kigawa.kivra.ui.runWaitNotice
import net.kigawa.kivra.ui.showsExecutionSection
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiRun
import net.kigawa.kivra.ui.api.ApiRunEvent
import net.kigawa.kivra.ui.api.ApiSession
import net.kigawa.kivra.ui.displayTime
import net.kigawa.kivra.ui.displayUtcTime
import net.kigawa.kivra.ui.prReviewText
import net.kigawa.kivra.ui.pullRequestText
import net.kigawa.kivra.ui.autoMergeReasonText
import net.kigawa.kivra.ui.autoMergeReasonsText
import net.kigawa.kivra.ui.autoMergeGuidanceText
import net.kigawa.kivra.ui.runActionText
import net.kigawa.kivra.ui.runKindText
import net.kigawa.kivra.ui.runReasonText
import net.kigawa.kivra.ui.runResultText
import net.kigawa.kivra.ui.runStateText
import net.kigawa.kivra.ui.runTimeline
import net.kigawa.kivra.ui.runTitleText
import net.kigawa.kivra.ui.AUTO_MERGE_JUDGED_ACTION
import net.kigawa.kivra.ui.RunTimelineEntry

/*
 * 詳細画面。Run 詳細は UNKNOWN などの Run に運用者の解放を出す。
 * order 詳細は一時停止・再開と、停止要求・取り消しを出す(緊急停止系)。
 * 表示する項目は旧 UI(kivra-app/src/main/resources/ui/app.js)と同じ範囲に合わせる。
 * 時刻は API の文字列のまま表示する(旧 UI のローカル時刻変換は未移植)。
 */

/** Run 詳細: 基本情報、PR、イベント一覧。 */
@Composable
fun RunDetailScreen(runId: String, onNavigate: (Route) -> Unit) {
    // 解放の後に増やして、詳細を読み直させる。
    var reloadKey by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    val perms = LocalCallerPermissions.current
    val state = rememberLoad(runId, reloadKey) { ApiClient.getRun(runId) }
    DetailPage {
        notice?.let { n ->
            SelectableText(n, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
        }
        LoadedView(state) { run ->
            SelectableText(runTitleText(run.mode, run.title), style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(12.dp))
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    val kind = runKindText(run.mode)
                    DetailRow("種別", kind.label + (kind.note?.let { "（$it）" } ?: ""))
                    val state = runStateText(run.state)
                    DetailRow("状態", "${state.label} — ${state.desc}")
                    DetailRow("実行", run.executed?.let { if (it) "実行した" else "実行していない" } ?: "—")
                    DetailRow("効果", run.effect)
                    DetailRow("理由", runReasonText(run.reasonCode).ifEmpty { "なし" })
                    run.taskBody?.takeIf { it.isNotBlank() }?.let { DetailRow("本文", it) }
                    DetailRow("プロジェクト", run.projectName ?: "未割り当て")
                    run.taskSource?.let { DetailRow("解決元（参照）", it) }
                    run.createdBy?.let { DetailRow("作成者", it) }
                    DetailRow("PR", pullRequestText(run.pullRequestRepository, run.pullRequestNumber))
                    DetailRow("Run ID", run.runId)
                    DetailRow("Task ID", run.taskId)
                    DetailRow("作成日時（ローカル）", displayTime(run.createdAt))
                    displayUtcTime(run.createdAt).takeIf { it.isNotEmpty() }?.let { DetailRow("作成日時（UTC）", it) }
                    DetailRow("更新日時（ローカル）", displayTime(run.updatedAt))
                    // 所要時間(終端)・経過時間(実行中)。一覧と同じ [runDurationText]。読めないときは行ごと出さない。
                    runDurationText(run.state, run.createdAt, run.updatedAt, nowMillis().toLong())
                        .takeIf { it.isNotEmpty() }
                        ?.let { DetailRow(it.substringBefore(": "), it.substringAfter(": ")) }
                }
            }
            // 長引いている実装・PR 待ちの注意(一覧と同じ [runWaitNotice])。
            runWaitNotice(run.state, run.createdAt, nowMillis().toLong()).takeIf { it.isNotEmpty() }?.let { waitNotice ->
                Spacer(Modifier.height(8.dp))
                SelectableText(waitNotice, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(12.dp))
            // 運用者の解放。UNKNOWN、または束縛のない PULL_REQUEST の Run だけ出す(旧 UI と同じ条件)。BUDGET_OVERRIDE の人だけ。
            releaseKindOf(run)?.takeIf { perms.can(GatedOperation.RELEASE_RUN) }?.let { kind ->
                RunReleaseSection(runId = run.runId, kind = kind, onReleased = { notice = it; reloadKey++ })
                Spacer(Modifier.height(12.dp))
            }
            // 失敗・解放された自己開発の Run は、同じ内容(タイトル・本文)で新しい Run として再投入できる。
            val resubmit = runResubmitContent(run)
            if (resubmit != null && perms.can(GatedOperation.SUBMIT_TASK) && selfDevSelectable(LocalSelfDevAvailability.current)) {
                RunResubmitSection(run = run, content = resubmit, onResubmitted = { newRunId ->
                    onNavigate(Route.RunDetail(newRunId, run.projectId))
                })
                Spacer(Modifier.height(12.dp))
            }
            PullRequestSection(run)
            // 実行の経過(自己開発の Run だけ。読み取りの定期更新。詳細を離れると止まる)。
            if (showsExecutionSection(run.mode, run.runId)) {
                Spacer(Modifier.height(12.dp))
                RunExecutionSection(run.runId)
            }
            Spacer(Modifier.height(16.dp))
            SelectableText("状態の経過", style = MaterialTheme.typography.titleMedium)
            val events = run.events
            if (events == null) {
                SelectableText("イベントは含まれていません。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (events.isEmpty()) {
                SelectableText("記録がありません")
            } else {
                // 自動マージの判定の連投は 1 行にまとめる(利用データでは 1 Run に最大 48 件あった)。
                runTimeline(events).forEach { entry ->
                    when (entry) {
                        is RunTimelineEntry.Event -> EventLine(entry.event)
                        is RunTimelineEntry.AutoMergeJudgements -> AutoMergeJudgementLine(entry)
                    }
                }
            }
        }
    }
}

/**
 * 運用者の解放ボタンと理由入力のダイアログ。成功なら [onReleased] に操作結果の文言を渡す(詳細の読み直しは呼び出し側)。
 * 失敗はダイアログ内に出し、ダイアログは開いたままにする。
 */
@Composable
private fun RunReleaseSection(runId: String, kind: ReleaseKind, onReleased: (String) -> Unit) {
    val gate = rememberOperatorWriteGate()
    val texts = releaseTextsOf(kind)
    var open by remember { mutableStateOf(false) }
    var dialogError by remember { mutableStateOf<String?>(null) }

    OutlinedButton(onClick = { dialogError = null; open = true }) { SelectableText(releaseButtonLabel(kind)) }
    if (open) {
        ReasonDialog(
            title = texts.title,
            message = texts.explain,
            submitLabel = "解放する",
            reasonLabel = "理由",
            busy = gate.busy,
            errorText = dialogError,
            maxCodePoints = RUN_RELEASE_REASON_MAX,
            onSubmit = { reason ->
                if (reason != null) {
                    dialogError = null
                    gate.send(
                        action = OperatorAction.RELEASE_RUN,
                        call = { ApiClient.releaseRun(runId, kind, reason) },
                        onSuccess = {
                            open = false
                            onReleased("解放しました（状態: CANCELLED）。")
                        },
                        onFailure = { dialogError = it },
                    )
                }
            },
            onDismiss = {
                if (!gate.busy) {
                    open = false
                    dialogError = null
                }
            },
        )
    }
}

/**
 * 同じ内容(タイトル・本文)で新しい自己開発の Run を投入する。元の Run は変えない。
 * 投入キーは内容ごとに管理し(同じ内容で再送すると同じ Run になる)、成功したら [onResubmitted] に新しい Run の id を渡す。
 * 失敗は固定の文言([taskFailureText])でこの節に出す。
 */
@Composable
private fun RunResubmitSection(run: ApiRun, content: RunResubmit, onResubmitted: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val keys = remember(run.runId) { IdempotencyKeys() }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val blocked = submitBlocked(busy, ApiSession.expired)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            SelectableText("同じ内容で再投入", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            SelectableText(
                "この Run のタイトルと本文のまま、新しい自己開発の Run を作成します（元の Run は変わりません）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    if (submitBlocked(busy, ApiSession.expired)) return@Button
                    val projectId = run.projectId ?: return@Button
                    val key = keys.keyFor(TaskSignature(SubmitKind.SELF_DEV, content.title, content.body, projectId))
                    busy = true
                    error = null
                    scope.launch {
                        val outcome = try {
                            ApiClient.submitTask(
                                content.title,
                                content.body.takeIf { it.isNotEmpty() },
                                SubmitKind.SELF_DEV,
                                projectId,
                                key,
                            )
                        } finally {
                            busy = false
                        }
                        when (outcome) {
                            is SubmitResult.Created -> {
                                keys.rotate()
                                onResubmitted(outcome.id)
                            }
                            is SubmitResult.Replayed -> {
                                keys.rotate()
                                onResubmitted(outcome.id)
                            }
                            is SubmitResult.Failed -> {
                                // 409 は別の内容で使われたキー。作り直して、利用者が改めて送る。
                                if (outcome.failure == SubmitFailure.CONFLICT) keys.rotate()
                                error = taskFailureText(outcome.failure, SubmitKind.SELF_DEV)
                            }
                        }
                    }
                },
                enabled = !blocked,
            ) {
                SelectableText(if (busy) "送信中です…" else "同じ内容で再投入")
            }
            if (ApiSession.expired) {
                SelectableText(SESSION_EXPIRED_MESSAGE, color = MaterialTheme.colorScheme.error)
            }
            error?.let { SelectableText(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

/**
 * PR のリンク。PR が無い Run は「なし」。リンクは URL の形が GitHub の PR と合う時だけ出す([safePullRequestUrl]、旧 UI と同じ判定)。
 * 合わない URL は開かず、リポジトリと番号の行だけを出す。
 */
@Composable
private fun PullRequestSection(run: ApiRun) {
    val uriHandler = LocalUriHandler.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            SelectableText("PR", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            val repo = run.pullRequestRepository
            val number = run.pullRequestNumber
            val url = safePullRequestUrl(run.pullRequestUrl)
            if (repo == null && number == null && run.pullRequestUrl == null) {
                SelectableText("PR はありません", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                DetailRow("リポジトリ", repo ?: "—")
                DetailRow("番号", number?.let { "#$it" } ?: "—")
                // PR の AI レビューの最新の結果(利用データ: PASS 45 / CONCERNS 7 / FAILED 9 / INVALID 2)。未実行の Run では出さない。
                run.prReview?.let { DetailRow("AI レビュー", prReviewText(it)) }
                if (url != null) {
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(onClick = { uriHandler.openUri(url) }) { SelectableText("PR を開く") }
                }
            }
        }
    }
}

@Composable
private fun EventLine(event: ApiRunEvent) {
    val transition = event.toState?.let { " → $it" } ?: ""
    // 自動マージの判定の reasonCode は判定の理由なので、状態遷移の理由とは別の表で訳す。
    val reasonLabel = if (event.action == AUTO_MERGE_JUDGED_ACTION) autoMergeReasonText(event.reasonCode) else runReasonText(event.reasonCode)
    val reason = reasonLabel.takeIf { it.isNotEmpty() }?.let { "（$it）" } ?: ""
    SelectableText(
        text = "${displayTime(event.occurredAt)}  ${runActionText(event.action)}$transition$reason  [${runResultText(event.result)}]",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(vertical = 2.dp),
    )
    // 判定 1 件のときも「待ち」か「運用者の判断」かの案内を出す(まとめた行と同じ)。
    if (event.action == AUTO_MERGE_JUDGED_ACTION) {
        autoMergeGuidanceText(event.reasonCode)?.let {
            SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** まとめた自動マージの判定の 1 行。件数・結果の内訳・主な理由・期間と、次に何が起きるかの案内を出す。 */
@Composable
private fun AutoMergeJudgementLine(entry: RunTimelineEntry.AutoMergeJudgements) {
    val results = entry.results.joinToString("・") { (code, count) -> "${runResultText(code)} $count 回" }
    val reasons = autoMergeReasonsText(entry.reasons).takeIf { it.isNotEmpty() }?.let { "、理由: $it" } ?: ""
    SelectableText(
        text = "${displayTime(entry.lastAt)}  ${runActionText(AUTO_MERGE_JUDGED_ACTION)} ${entry.count} 回（$results$reasons、${displayTime(entry.firstAt)} から）",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(vertical = 2.dp),
    )
    // 最も多い理由から「待ち」か「運用者の判断が必要」かの案内を出す。
    autoMergeGuidanceText(entry.reasons.firstOrNull()?.first)?.let {
        SelectableText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 詳細画面の外枠。 */
@Composable
internal fun DetailPage(scrollable: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Column(
        modifier = Modifier.fillMaxSize().then(if (scrollable) Modifier.verticalScroll(scroll) else Modifier).padding(16.dp),
        content = content,
    )
}
