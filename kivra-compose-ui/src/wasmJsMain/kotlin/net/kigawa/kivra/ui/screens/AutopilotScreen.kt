package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import net.kigawa.kivra.ui.SelectableText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.kigawa.kivra.ui.ActionNotice
import net.kigawa.kivra.ui.AUTOPILOT_BREAKER_DONE
import net.kigawa.kivra.ui.AUTOPILOT_PAUSED_DONE
import net.kigawa.kivra.ui.AUTOPILOT_RESUMED_DONE
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.OperatorAction
import net.kigawa.kivra.ui.api.ApiAutopilot
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.autoMergeText
import net.kigawa.kivra.ui.postMergeText
import net.kigawa.kivra.ui.waitingText
import net.kigawa.kivra.ui.waitingTaskLine
import net.kigawa.kivra.ui.autopilotOverallText
import net.kigawa.kivra.ui.autopilotToggleLabel
import net.kigawa.kivra.ui.breakerOpenText
import net.kigawa.kivra.ui.citationsText
import net.kigawa.kivra.ui.canRequeueDependency
import net.kigawa.kivra.ui.canRequeueTask
import net.kigawa.kivra.ui.requeueRefusedText
import kotlinx.coroutines.launch

/**
 * 自律運転の画面(`#/autopilot`、管理グループ)。状態の表示、一時停止・再開、サーキットブレーカーの手動再開。
 * 自律運転が無効(503 `AUTOPILOT_DISABLED`)か取得できないときは、状態の欄の代わりに固定の文言を出す(サイドナビの項目は出ない)。
 * 旧 UI の自律運転の節と同じく、操作に確認は挟まない。送信は OperatorWriteGate で二重送信を防ぎ、
 * 成功でも失敗でも状態を読み直す(旧 UI の refreshAutopilot と同じ)。
 */
@Composable
fun AutopilotScreen() {
    // 操作の後に増やして、状態を読み直させる。
    var reloadKey by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<ActionNotice?>(null) }
    // A failed dependency of a waiting task: requeue it from here (ADR 0011 addendum). The version is read first.
    var requeueBusy by remember { mutableStateOf(false) }
    var requeueNotice by remember { mutableStateOf<ActionNotice?>(null) }
    val scope = rememberCoroutineScope()
    val perms = LocalCallerPermissions.current
    val gate = rememberOperatorWriteGate()
    val state = rememberLoad("autopilot", reloadKey) { ApiClient.getAutopilot() }

    DetailPage {
        notice?.let { n ->
            SelectableText(n.text, color = if (n.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(8.dp))
        }
        LoadedView(state) { status: ApiAutopilot ->
            SelectableText("自律運転", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(12.dp))
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    SelectableText(autopilotOverallText(status.paused, status.runsToday, status.maxRunsPerDay))
                    Spacer(Modifier.height(4.dp))
                    SelectableText(autoMergeText(status.autoMergePaused))
                    status.citations?.let { c ->
                        citationsText(c.runs, c.total, c.served, c.unknown)?.let { text ->
                            Spacer(Modifier.height(4.dp))
                            SelectableText(text)
                        }
                    }
                    status.waiting?.let { w ->
                        w.tasks.take(5).forEach { task ->
                            Spacer(Modifier.height(2.dp))
                            SelectableText(
                                waitingTaskLine(task.taskId, task.reason, task.detail),
                                color = if (task.reason == "DEPENDENCY_FAILED") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            )
                            // The failed dependency is the task to requeue; the waiting task cannot move until it does.
                            val dep = task.detail
                            if (canRequeueDependency(task.reason, dep) && dep != null && perms.can(GatedOperation.APPROVE_GOAL)) {
                                Spacer(Modifier.height(2.dp))
                                OutlinedButton(
                                    enabled = !requeueBusy,
                                    onClick = {
                                        requeueBusy = true
                                        requeueNotice = null
                                        scope.launch {
                                            try {
                                                val task0 = ApiClient.getTask(dep).task
                                                if (!canRequeueTask(task0.state, task0.revision)) {
                                                    requeueNotice = ActionNotice(requeueRefusedText(task0.state), ok = false)
                                                } else {
                                                    ApiClient.requeueTask(task0.taskId, task0.version)
                                                    requeueNotice = ActionNotice("依存を再投入しました（新しい Run の投入を待っています）。", ok = true)
                                                    reloadKey++
                                                }
                                            } catch (e: Exception) {
                                                requeueNotice = ActionNotice("再投入に失敗しました。", ok = false)
                                            } finally {
                                                requeueBusy = false
                                            }
                                        }
                                    },
                                ) { SelectableText("この依存を再投入") }
                            }
                        }
                        requeueNotice?.let { n ->
                            Spacer(Modifier.height(2.dp))
                            SelectableText(n.text, color = if (n.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                        }
                        waitingText(w.dependencyPending, w.dependencyFailed, w.orderHeld, w.siblingInFlight, w.refused)?.let { text ->
                            Spacer(Modifier.height(4.dp))
                            SelectableText(
                                text,
                                color = if (w.dependencyFailed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    status.postMerge?.let { pm ->
                        postMergeText(pm.watching, pm.redLast24h, pm.lastReasonCode, pm.lastMergeSha)?.let { text ->
                            Spacer(Modifier.height(4.dp))
                            SelectableText(
                                text,
                                color = if (pm.redLast24h > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    SelectableText("連続失敗: ${status.consecutiveFailures} 件")
                    Spacer(Modifier.height(4.dp))
                    DetailRow("対象リポジトリ", status.targetRepo?.takeIf { it.isNotBlank() } ?: "（未設定）")
                    if (status.breakerOpen) {
                        Spacer(Modifier.height(8.dp))
                        SelectableText(breakerOpenText(status.consecutiveFailures), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            // 昇格条件の読み取り。自律運転が有効(この分岐)のときだけ読む。
            PromotionSection()
            Spacer(Modifier.height(12.dp))
            if (perms.can(GatedOperation.MANAGE_AUTOPILOT)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !gate.busy,
                        onClick = {
                            val resume = status.paused
                            gate.send(
                                action = if (resume) OperatorAction.RESUME_AUTOPILOT else OperatorAction.PAUSE_AUTOPILOT,
                                call = { if (resume) ApiClient.resumeAutopilot() else ApiClient.pauseAutopilot() },
                                onSuccess = {
                                    notice = ActionNotice(if (resume) AUTOPILOT_RESUMED_DONE else AUTOPILOT_PAUSED_DONE, ok = true)
                                    reloadKey++
                                },
                                onFailure = {
                                    notice = ActionNotice(it, ok = false)
                                    reloadKey++
                                },
                            )
                        },
                    ) { SelectableText(autopilotToggleLabel(status.paused)) }
                    if (status.breakerOpen) {
                        OutlinedButton(
                            enabled = !gate.busy,
                            onClick = {
                                gate.send(
                                    action = OperatorAction.RESET_BREAKER,
                                    call = { ApiClient.resetAutopilotBreaker() },
                                    onSuccess = {
                                        notice = ActionNotice(AUTOPILOT_BREAKER_DONE, ok = true)
                                        reloadKey++
                                    },
                                    onFailure = {
                                        notice = ActionNotice(it, ok = false)
                                        reloadKey++
                                    },
                                )
                            },
                        ) { SelectableText("サーキットブレーカーを手動で再開") }
                    }
                }
            }
        }
    }
}
