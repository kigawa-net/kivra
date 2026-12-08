package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.ActionNotice
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.IdempotencyKeys
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiException
import net.kigawa.kivra.ui.api.ApiTaskRequest
import net.kigawa.kivra.ui.displayTime
import net.kigawa.kivra.ui.requestStateText
import net.kigawa.kivra.ui.validatedTaskTitle
import net.kigawa.kivra.ui.writeFailureOf
import net.kigawa.kivra.ui.writeFailureText

/**
 * 承認画面の「Task への依頼」の節(ADR 0025)。依頼の一覧、作成、承認・却下、自分の依頼の取り消し。
 *
 * 出す条件はサーバーの権限に合わせる(UX の出し分け。最終的な判定はサーバー): 作成は REQUEST_SUBMIT、承認・却下は REQUEST_DECIDE。
 * 一覧は自分の依頼と、判断者なら他人の PENDING を返す。依頼はプロジェクトに属するので、未分類では出さない。
 */
@Composable
internal fun TaskRequestsSection(projectId: String) {
    val perms = LocalCallerPermissions.current
    var reloadKey by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<ActionNotice?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pendingReject by remember { mutableStateOf<ApiTaskRequest?>(null) }
    var rejectError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val loaded = rememberLoad(projectId, reloadKey) { ApiClient.getTaskRequests(projectId) }

    fun send(onSuccess: String, onFailure: (String) -> Unit = {}, call: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                call()
                notice = ActionNotice(onSuccess, ok = true)
                pendingReject = null
                rejectError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = writeFailureText(writeFailureOf((e as? ApiException)?.status))
                notice = ActionNotice(failure, ok = false)
                onFailure(failure)
            } finally {
                busy = false
                reloadKey++
            }
        }
    }

    // 一覧は常に出す(自律運転の設定に依らない)。作成は権限がある人だけ。
    Column(modifier = Modifier.fillMaxWidth()) {
        SelectableText("Task への依頼", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))
        notice?.let { n ->
            SelectableText(
                n.text,
                color = if (n.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        if (perms.can(GatedOperation.SUBMIT_TASK_REQUEST)) {
            SubmitTaskRequestCard(
                projectId = projectId,
                busy = busy,
                onSubmitted = { message, ok ->
                    notice = ActionNotice(message, ok)
                    reloadKey++
                },
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
        LoadedList(loaded, emptyText = "依頼はありません") { requests ->
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(requests, key = { it.requestId }) { request ->
                    TaskRequestCard(
                        request = request,
                        busy = busy,
                        canDecide = perms.can(GatedOperation.DECIDE_TASK_REQUEST),
                        canCancel = perms.can(GatedOperation.SUBMIT_TASK_REQUEST),
                        onApprove = {
                            send("依頼を承認しました。依頼者の Run を作成しています。") {
                                ApiClient.approveTaskRequest(projectId, request.requestId)
                            }
                        },
                        onReject = {
                            rejectError = null
                            pendingReject = request
                        },
                        onCancel = {
                            send("依頼を取り消しました。") {
                                ApiClient.cancelTaskRequest(projectId, request.requestId)
                            }
                        },
                        onRetryRun = {
                            send("Run を作り直しています。") {
                                ApiClient.approveTaskRequest(projectId, request.requestId)
                            }
                        },
                    )
                    HorizontalDivider()
                }
            }
        }
    }

    pendingReject?.let { target ->
        RejectTaskRequestDialog(
            request = target,
            busy = busy,
            errorText = rejectError,
            onSubmit = { reason ->
                send("依頼を却下しました。", onFailure = { rejectError = it }) {
                    ApiClient.rejectTaskRequest(projectId, target.requestId, reason)
                }
            },
            onDismiss = { if (!busy) pendingReject = null },
        )
    }
}

/**
 * 依頼の作成フォーム。題名だけ(固定の種別は無い)。投入キーは題名ごとに管理し、成功したら作り直す。
 * 失敗しても入力を残す(直して送り直せるように)。
 */
@Composable
private fun SubmitTaskRequestCard(projectId: String, busy: Boolean, onSubmitted: (String, Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val keys = remember { IdempotencyKeys() }
    var title by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }

    fun send() {
        if (submitting || busy) return
        val valid = validatedTaskTitle(title)
        if (valid == null) {
            onSubmitted("題名は 1〜200 文字で入力してください（制御文字は使えません）。", false)
            return
        }
        val key = keys.keyFor(valid)
        submitting = true
        scope.launch {
            try {
                ApiClient.submitTaskRequest(projectId, valid, key)
                keys.rotate()
                title = ""
                onSubmitted("依頼しました。承認されると Run が作られます。", true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                // 409 は同じキーを違う内容で使ったとき。作り直して、改めて送ってもらう。
                if (e.status == 409) keys.rotate()
                onSubmitted(writeFailureText(writeFailureOf(e.status)), false)
            } catch (e: Exception) {
                onSubmitted(writeFailureText(writeFailureOf(null)), false)
            } finally {
                submitting = false
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { SelectableText("依頼の題名") },
                singleLine = true,
                enabled = !submitting && !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            Button(enabled = !submitting && !busy && title.isNotBlank(), onClick = { send() }) {
                SelectableText("依頼する")
            }
        }
    }
}

/** 依頼 1 件。判断者は他人の PENDING を承認・却下でき、依頼者は自分の PENDING を取り消せる。Run の無い承認済みは、判断者が承認の再送で Run を作り直せる。 */
@Composable
private fun TaskRequestCard(
    request: ApiTaskRequest,
    busy: Boolean,
    canDecide: Boolean,
    canCancel: Boolean,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    onCancel: () -> Unit,
    onRetryRun: () -> Unit,
) {
    val state = requestStateText(request.state)
    // requestedBy は「判断者から見た他人の依頼」だけに入る(自分の依頼では null)。サーバーの showRequester と同じ規則。
    val isOthers = request.requestedBy != null
    val pending = request.isPending()
    // 承認済みなのに Run が無い行: 承認の呼び出しが決定の後に失敗したままのもの。判断者の再送で Run を作る。
    val stuck = request.state == "APPROVED" && request.runId == null
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(modifier = Modifier.padding(16.dp)) {
            SelectableText(request.title, style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(4.dp))
            SelectableText(
                "${state.label} | 依頼の時刻: ${displayTime(request.createdAt)}" +
                    (request.decidedAt?.let { " | 判断の時刻: ${displayTime(it)}" } ?: "") +
                    (request.runId?.let { " | Run: $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectableText(
                state.desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            request.decisionNote?.let { note ->
                SelectableText(
                    "理由: $note",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (stuck && !isOthers) {
                SelectableText(
                    "Run を作成できませんでした。判断者が承認をもう一度送ると作り直せます。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (pending) Row(modifier = Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isOthers && canDecide) {
                    Button(enabled = !busy, onClick = onApprove) { SelectableText("承認") }
                    OutlinedButton(enabled = !busy, onClick = onReject) { SelectableText("却下") }
                }
                if (!isOthers && canCancel) {
                    OutlinedButton(enabled = !busy, onClick = onCancel) { SelectableText("取り消し") }
                }
            }
            if (stuck && isOthers && canDecide) Row(modifier = Modifier.padding(top = 8.dp)) {
                Button(enabled = !busy, onClick = onRetryRun) { SelectableText("Run を作り直す") }
            }
        }
    }
}

/** 却下のダイアログ。理由は任意(空でも送れる)。 */
@Composable
private fun RejectTaskRequestDialog(
    request: ApiTaskRequest,
    busy: Boolean,
    errorText: String?,
    onSubmit: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var reason by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { SelectableText("依頼の却下") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                SelectableText("この依頼を却下します。Run は作られません。\n題名: ${request.title}")
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { SelectableText("理由（任意）") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                errorText?.let {
                    Spacer(modifier = Modifier.height(8.dp))
                    SelectableText(it, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = { onSubmit(reason.trim().takeIf { it.isNotEmpty() }) },
            ) { SelectableText("却下する") }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { SelectableText("やめる") }
        },
    )
}

/** 判断できる状態か(サーバーの PENDING。大文字小文字はそのまま)。 */
private fun ApiTaskRequest.isPending(): Boolean = state == "PENDING"
