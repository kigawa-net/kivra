package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiClaudeAccount
import net.kigawa.kivra.ui.api.ApiClaudeAccountList
import net.kigawa.kivra.ui.api.ApiException
import net.kigawa.kivra.ui.api.ApiSession
import net.kigawa.kivra.ui.api.ClaudeAccountBody

private val ACCOUNT_ID = Regex("^[a-z0-9][a-z0-9-]{0,62}$")

private data class RegistryRead(val list: ApiClaudeAccountList?)

/**
 * 運用者の Claude アカウント登録（V68、ADR 0010 追補 9）。WIF の 4 つの ID は秘密ではない（資格情報は proxy が持つ）。
 * 登録した id は、プロジェクトの設定の選択肢に出る。proxy は agent API から 1 分ごとに取り直す。
 */
@Composable
internal fun ClaudeAccountRegistrySection() {
    var reload by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<ApiClaudeAccount?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val loaded = key(reload) {
        rememberLoad("claude-accounts") {
            try {
                RegistryRead(ApiClient.getClaudeAccounts())
            } catch (e: ApiException) {
                if (e.status == 403) RegistryRead(null) else throw e
            }
        }
    }

    fun run(action: suspend () -> String) {
        if (busy || ApiSession.expired) return
        busy = true
        notice = null
        failure = null
        scope.launch {
            try {
                notice = action()
                reload += 1
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = when ((e as? ApiException)?.status) {
                    400 -> "入力が正しくありません (ID は英小文字・数字・ハイフン、先頭は英小文字か数字)。"
                    403 -> "この操作は運用者だけができます。"
                    404 -> "対象のアカウントが見つかりません。"
                    409 -> "環境変数で設定したアカウントは、この画面からは削除できません。"
                    else -> "保存できませんでした。時間をおいて試してください。"
                }
            } finally {
                busy = false
                pendingDelete = null
            }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectableText("アカウントの登録（運用者）", style = MaterialTheme.typography.titleMedium)
        SelectableText(
            "WIF の 4 つの ID を登録すると、プロジェクトの設定で選べるようになります。登録は proxy に 1 分ほどで反映されます。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        notice?.let { SelectableText(it, color = MaterialTheme.colorScheme.primary) }
        failure?.let { SelectableText(it, color = MaterialTheme.colorScheme.error) }
        LoadedView(loaded) { read ->
            val list = read.list
            if (list == null) {
                SelectableText("アカウントの登録は運用者だけができます。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                if (list.accounts.isEmpty()) {
                    SelectableText("まだ登録されていません。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                list.accounts.forEach { account ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SelectableText(
                            "${account.id} — ${account.label}" + if (account.registered) "" else "（環境変数）",
                            modifier = Modifier.weight(1f),
                        )
                        if (account.registered) {
                            OutlinedButton(enabled = !busy && !ApiSession.expired, onClick = { pendingDelete = account }) {
                                SelectableText("削除…")
                            }
                        }
                    }
                }
                AddAccountForm(busy = busy, onAdd = { id, label, f, o, s, w ->
                    run {
                        ApiClient.putClaudeAccount(id, ClaudeAccountBody(label, f, o, s, w))
                        "アカウント「$id」を登録しました。"
                    }
                })
            }
        }
    }

    val deleting = pendingDelete
    if (deleting != null) {
        ReasonDialog(
            title = "アカウントを削除",
            message = "「${deleting.id}」を削除します。この id を選んでいるプロジェクトは、次の実行から失敗します。",
            submitLabel = "削除する",
            reasonLabel = null,
            busy = busy,
            errorText = failure,
            onSubmit = {
                run {
                    ApiClient.deleteClaudeAccount(deleting.id)
                    "アカウント「${deleting.id}」を削除しました。"
                }
            },
            onDismiss = { if (!busy) pendingDelete = null },
        )
    }
}

@Composable
private fun AddAccountForm(
    busy: Boolean,
    onAdd: (id: String, label: String, federation: String, organization: String, serviceAccount: String, workspace: String) -> Unit,
) {
    var id by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var federation by remember { mutableStateOf("") }
    var organization by remember { mutableStateOf("") }
    var serviceAccount by remember { mutableStateOf("") }
    var workspace by remember { mutableStateOf("") }

    val complete = ACCOUNT_ID.matches(id) && id.isNotBlank() && label.isNotBlank() &&
        listOf(federation, organization, serviceAccount, workspace).all { it.isNotBlank() }
    val enabled = complete && !busy && !ApiSession.expired

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SelectableText("追加・更新", style = MaterialTheme.typography.titleSmall)
        Field("ID (英小文字・数字・ハイフン、例: main-account)", id) { id = it }
        Field("表示名", label) { label = it }
        Field("federation_rule_id (fdrl_...)", federation) { federation = it }
        Field("organization_id", organization) { organization = it }
        Field("service_account_id (svac_...)", serviceAccount) { serviceAccount = it }
        Field("workspace_id (wrkspc_...)", workspace) { workspace = it }
        OutlinedButton(
            enabled = enabled,
            onClick = {
                onAdd(id.trim(), label.trim(), federation.trim(), organization.trim(), serviceAccount.trim(), workspace.trim())
            },
        ) { SelectableText("登録する") }
    }
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { SelectableText(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
