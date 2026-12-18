package net.kigawa.kivra.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.kigawa.kivra.ui.GatedOperation
import net.kigawa.kivra.ui.GraphEdge
import net.kigawa.kivra.ui.LocalCallerPermissions
import net.kigawa.kivra.ui.SelectableText
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiHierarchyBudget
import net.kigawa.kivra.ui.api.ApiHierarchyBudgetAllocation
import net.kigawa.kivra.ui.api.ApiHierarchyBudgetRequest
import net.kigawa.kivra.ui.api.ApiHierarchyBudgetOverview
import net.kigawa.kivra.ui.api.ApiHierarchyBudgetReservation
import net.kigawa.kivra.ui.api.ApiHierarchyCostEntry

private val BUDGET_PERIODS = listOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY", "LIFETIME", "CUSTOM")
private val BUDGET_POLICIES = setOf("HARD_LIMIT", "SOFT_LIMIT", "REQUEST_INCREASE", "DOWNGRADE_MODEL", "DEFER", "NOTIFY")

/** Activity 詳細の Budget タブ (P3 S4a)。予算・割当・予約・コスト・追加申請の表示と操作。金額は最小通貨単位の整数。 */
@Composable
fun BudgetTab(activityId: String) {
    var reload by remember(activityId) { mutableStateOf(0) }
    val budgets = rememberLoad<List<ApiHierarchyBudget>>(activityId to reload) { ApiClient.getHierarchyBudgets(activityId) }
    val allocOut = rememberLoad<List<ApiHierarchyBudgetAllocation>>(activityId to reload) { ApiClient.getHierarchyAllocations(activityId, "out") }
    val allocIn = rememberLoad<List<ApiHierarchyBudgetAllocation>>(activityId to reload) { ApiClient.getHierarchyAllocations(activityId, "in") }
    val reservations = rememberLoad<List<ApiHierarchyBudgetReservation>>(activityId to reload) { ApiClient.getHierarchyReservations(activityId) }
    val costs = rememberLoad<List<ApiHierarchyCostEntry>>(activityId to reload) { ApiClient.getHierarchyCosts(activityId) }
    val requests = rememberLoad<List<ApiHierarchyBudgetRequest>>(activityId to reload) { ApiClient.getHierarchyBudgetRequests(activityId) }
    val canManage = LocalCallerPermissions.current.can(GatedOperation.MANAGE_ORDER)
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText("Budget", style = MaterialTheme.typography.titleSmall)
            LoadedList(budgets, emptyText = "Budget がありません。") { rows ->
                rows.forEach { b ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            SelectableText("${b.limitMinor} ${b.currency} / ${b.period}", style = MaterialTheme.typography.titleSmall)
                            SelectableText("Policy: ${b.policy.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                            SelectableText("rev ${b.revision}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            CreateToggle("Budget を作成", canManage) {
                BudgetCreateForm(activityId) { reload++ }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText("子への割当", style = MaterialTheme.typography.titleSmall)
            LoadedList(allocOut, emptyText = "割当がありません。") { rows ->
                rows.forEach { a ->
                    AllocationRow(a, "→ ${a.childActivityId}", activityId, a.childActivityId, canManage) { reload++ }
                }
            }
            SelectableText("親からの割当", style = MaterialTheme.typography.titleSmall)
            LoadedList(allocIn, emptyText = "親からの割当がありません。") { rows ->
                rows.forEach { a ->
                    SelectableText(
                        "${a.parentActivityId} → ${a.amountMinor} ${a.currency} / ${a.period}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            CreateToggle("子へ割り当て", canManage) {
                AllocationCreateForm(activityId) { reload++ }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText("予約", style = MaterialTheme.typography.titleSmall)
            LoadedList(reservations, emptyText = "予約がありません。") { rows ->
                rows.forEach { r -> ReservationRow(r, canManage) { reload++ } }
            }
            CreateToggle("予約する", canManage) {
                ReservationCreateForm(activityId) { reload++ }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText("コスト", style = MaterialTheme.typography.titleSmall)
            LoadedList(costs, emptyText = "コスト記録がありません。") { rows ->
                rows.forEach { c ->
                    SelectableText(
                        "${c.costType}: ${c.amountMinor} ${c.currency} (${c.executorKind}/${c.executorId})",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                val byType = rows.groupBy { it.costType to it.currency }
                    .mapValues { (_, entries) -> entries.sumOf { it.amountMinor } }
                    .toList().sortedByDescending { it.second }
                if (byType.isNotEmpty()) {
                    val max = byType.maxOf { it.second }.coerceAtLeast(1)
                    SelectableText("用途別", style = MaterialTheme.typography.titleSmall)
                    byType.forEach { (type, total) ->
                        SelectableText(
                            "${type.first}: $total ${type.second}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        LinearProgressIndicator(
                            progress = { total.toFloat() / max },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableText("追加申請", style = MaterialTheme.typography.titleSmall)
            LoadedList(requests, emptyText = "申請がありません。") { rows ->
                rows.forEach { q -> BudgetRequestRow(q, canManage) { reload++ } }
            }
            CreateToggle("追加を申請", canManage) {
                BudgetRequestCreateForm(activityId) { reload++ }
            }
        }
    }
}

@Composable
private fun AllocationRow(
    allocation: ApiHierarchyBudgetAllocation,
    label: String,
    activityId: String,
    childId: String,
    canManage: Boolean,
    onChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember(allocation.id) { mutableStateOf(false) }
    var error by remember(allocation.id) { mutableStateOf<String?>(null) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            SelectableText(
                "$label: ${allocation.amountMinor} ${allocation.currency} / ${allocation.period}",
                style = MaterialTheme.typography.bodyMedium,
            )
            error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
            if (canManage) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                ApiClient.revokeHierarchyAllocation(activityId, childId, allocation.period)
                                onChanged()
                            } catch (e: Exception) {
                                error = loadErrorMessage(e)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { SelectableText("回収する") }
            }
        }
    }
}

@Composable
private fun ReservationRow(reservation: ApiHierarchyBudgetReservation, canManage: Boolean, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember(reservation.id) { mutableStateOf(false) }
    var error by remember(reservation.id) { mutableStateOf<String?>(null) }
    var actual by remember(reservation.id) { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            SelectableText(
                "${reservation.executorKind}/${reservation.executorId}: 見積 ${reservation.estimatedMinor} ${reservation.currency}",
                style = MaterialTheme.typography.bodyMedium,
            )
            SelectableText("期限: ${reservation.expiresAt}", style = MaterialTheme.typography.bodySmall)
            error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
            if (canManage) {
                OutlinedTextField(
                    value = actual, onValueChange = { actual = it; error = null },
                    label = { SelectableText("実費 (最小通貨単位)") }, modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    enabled = !busy,
                    onClick = {
                        val value = actual.trim().toLongOrNull()
                        if (value == null || value < 0) {
                            error = "実費を整数で入力してください。"
                            return@TextButton
                        }
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                ApiClient.settleHierarchyReservation(reservation.id, value, reservation.currency)
                                onChanged()
                            } catch (e: Exception) {
                                error = loadErrorMessage(e)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { SelectableText("精算する") }
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                ApiClient.cancelHierarchyReservation(reservation.id)
                                onChanged()
                            } catch (e: Exception) {
                                error = loadErrorMessage(e)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { SelectableText("取り消す") }
            }
        }
    }
}

@Composable
private fun BudgetRequestRow(request: ApiHierarchyBudgetRequest, canManage: Boolean, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember(request.id) { mutableStateOf(false) }
    var error by remember(request.id) { mutableStateOf<String?>(null) }
    var approverId by remember(request.id) { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            SelectableText(
                "+${request.amountMinor} ${request.currency} → ${request.status}",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (request.reason.isNotBlank()) SelectableText(request.reason, style = MaterialTheme.typography.bodySmall)
            error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
            if (canManage && request.status == "REQUESTED") {
                OutlinedTextField(
                    value = approverId, onValueChange = { approverId = it; error = null },
                    label = { SelectableText("承認者の Activity ID (親)") }, modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (approverId.isBlank()) {
                            error = "承認者を入力してください。"
                            return@TextButton
                        }
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                ApiClient.decideHierarchyBudgetRequest(request.id, approverId.trim(), true)
                                onChanged()
                            } catch (e: Exception) {
                                error = loadErrorMessage(e)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { SelectableText("承認する") }
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (approverId.isBlank()) {
                            error = "承認者を入力してください。"
                            return@TextButton
                        }
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                ApiClient.decideHierarchyBudgetRequest(request.id, approverId.trim(), false)
                                onChanged()
                            } catch (e: Exception) {
                                error = loadErrorMessage(e)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { SelectableText("却下する") }
            }
        }
    }
}

@Composable
private fun BudgetCreateForm(activityId: String, onCreated: () -> Unit) {
    val scope = rememberCoroutineScope()
    var limit by remember(activityId) { mutableStateOf("") }
    var currency by remember(activityId) { mutableStateOf("JPY") }
    var period by remember(activityId) { mutableStateOf("MONTHLY") }
    var policy by remember(activityId) { mutableStateOf("HARD_LIMIT") }
    var busy by remember(activityId) { mutableStateOf(false) }
    var error by remember(activityId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = limit, onValueChange = { limit = it; error = null },
            label = { SelectableText("上限 (最小通貨単位)") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = currency, onValueChange = { currency = it; error = null },
            label = { SelectableText("通貨") }, modifier = Modifier.fillMaxWidth(),
        )
        OptionDropdown("期間", BUDGET_PERIODS, period) { period = it }
        OptionDropdown("Policy", BUDGET_POLICIES.toList(), policy) { policy = it }
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy,
            onClick = {
                val value = limit.trim().toLongOrNull()
                if (value == null || value < 0 || currency.isBlank()) {
                    error = "上限を整数で、通貨を入力してください。"
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        ApiClient.createHierarchyBudget(activityId, value, currency.trim(), period, listOf(policy))
                        limit = ""
                        onCreated()
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText("作成する") }
    }
}

@Composable
private fun AllocationCreateForm(activityId: String, onCreated: () -> Unit) {
    val scope = rememberCoroutineScope()
    var childId by remember(activityId) { mutableStateOf("") }
    var amount by remember(activityId) { mutableStateOf("") }
    var currency by remember(activityId) { mutableStateOf("JPY") }
    var period by remember(activityId) { mutableStateOf("MONTHLY") }
    var busy by remember(activityId) { mutableStateOf(false) }
    var error by remember(activityId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = childId, onValueChange = { childId = it; error = null },
            label = { SelectableText("子の Activity ID") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = amount, onValueChange = { amount = it; error = null },
            label = { SelectableText("金額 (最小通貨単位)") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = currency, onValueChange = { currency = it; error = null },
            label = { SelectableText("通貨") }, modifier = Modifier.fillMaxWidth(),
        )
        OptionDropdown("期間", BUDGET_PERIODS, period) { period = it }
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy,
            onClick = {
                val value = amount.trim().toLongOrNull()
                if (childId.isBlank() || value == null || value < 0 || currency.isBlank()) {
                    error = "子・金額・通貨を入力してください。"
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        ApiClient.createHierarchyAllocation(activityId, childId.trim(), value, currency.trim(), period)
                        childId = ""
                        amount = ""
                        onCreated()
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText("割り当てる") }
    }
}

@Composable
private fun ReservationCreateForm(activityId: String, onCreated: () -> Unit) {
    val scope = rememberCoroutineScope()
    var executorKind by remember(activityId) { mutableStateOf("ORDER") }
    var executorId by remember(activityId) { mutableStateOf("") }
    var estimated by remember(activityId) { mutableStateOf("") }
    var currency by remember(activityId) { mutableStateOf("JPY") }
    var expiresAt by remember(activityId) { mutableStateOf("") }
    var busy by remember(activityId) { mutableStateOf(false) }
    var error by remember(activityId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OptionDropdown("実行者の種別", listOf("ACTIVITY", "ORDER", "TASK"), executorKind) { executorKind = it }
        OutlinedTextField(
            value = executorId, onValueChange = { executorId = it; error = null },
            label = { SelectableText("実行者の ID") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = estimated, onValueChange = { estimated = it; error = null },
            label = { SelectableText("見積 (最小通貨単位)") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = currency, onValueChange = { currency = it; error = null },
            label = { SelectableText("通貨") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = expiresAt, onValueChange = { expiresAt = it; error = null },
            label = { SelectableText("期限 (ISO-8601)") }, modifier = Modifier.fillMaxWidth(),
        )
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy,
            onClick = {
                val value = estimated.trim().toLongOrNull()
                if (executorId.isBlank() || value == null || value < 0 || currency.isBlank() || expiresAt.isBlank()) {
                    error = "実行者・見積・通貨・期限を入力してください。"
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        ApiClient.createHierarchyReservation(
                            activityId, executorKind, executorId.trim(), value, currency.trim(), expiresAt.trim(),
                        )
                        executorId = ""
                        estimated = ""
                        expiresAt = ""
                        onCreated()
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText("予約する") }
    }
}

@Composable
private fun BudgetRequestCreateForm(activityId: String, onCreated: () -> Unit) {
    val scope = rememberCoroutineScope()
    var budgetId by remember(activityId) { mutableStateOf("") }
    var amount by remember(activityId) { mutableStateOf("") }
    var currency by remember(activityId) { mutableStateOf("JPY") }
    var reason by remember(activityId) { mutableStateOf("") }
    var busy by remember(activityId) { mutableStateOf(false) }
    var error by remember(activityId) { mutableStateOf<String?>(null) }
    HoldAutoRefreshWhileShown()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = budgetId, onValueChange = { budgetId = it; error = null },
            label = { SelectableText("Budget ID") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = amount, onValueChange = { amount = it; error = null },
            label = { SelectableText("金額 (最小通貨単位)") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = currency, onValueChange = { currency = it; error = null },
            label = { SelectableText("通貨") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = reason, onValueChange = { reason = it; error = null },
            label = { SelectableText("理由") }, modifier = Modifier.fillMaxWidth(),
        )
        error?.let { SelectableText("エラー: $it", color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !busy,
            onClick = {
                val value = amount.trim().toLongOrNull()
                if (budgetId.isBlank() || value == null || value < 0 || currency.isBlank() || reason.isBlank()) {
                    error = "Budget・金額・通貨・理由を入力してください。"
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        ApiClient.createHierarchyBudgetRequest(activityId, budgetId.trim(), value, currency.trim(), reason.trim())
                        budgetId = ""
                        amount = ""
                        reason = ""
                        onCreated()
                    } catch (e: Exception) {
                        error = loadErrorMessage(e)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { SelectableText("申請する") }
    }
}

/** Budget モードの割当辺。親→子の割当がある線を強調する。 */
internal fun budgetEdges(overview: ApiHierarchyBudgetOverview, ids: Set<String>): List<GraphEdge> =
    overview.allocations
        .filter { it.parentActivityId in ids && it.childActivityId in ids }
        .map { GraphEdge(it.parentActivityId, it.childActivityId) }

/** Budget モードの使用率。Activity ごとに (消費+予約)/上限 の最大値。 */
internal fun budgetUsage(overview: ApiHierarchyBudgetOverview): Map<String, Float> =
    overview.summaries.groupBy { it.activityId }.mapValues { (_, rows) ->
        rows.filter { it.limitMinor > 0 }.maxOfOrNull { (it.consumedMinor + it.reservedMinor).toFloat() / it.limitMinor } ?: 0f
    }

/** Budget モードの線の太さ。割当額を最大額で正規化する。 */
internal fun budgetEdgeWidths(overview: ApiHierarchyBudgetOverview): Map<Pair<String, String>, Float> {
    val max = overview.allocations.maxOfOrNull { it.amountMinor } ?: return emptyMap()
    if (max <= 0) return emptyMap()
    return overview.allocations.groupBy { it.parentActivityId to it.childActivityId }
        .mapValues { (_, rows) -> rows.sumOf { it.amountMinor }.toFloat() / max }
}

/** Budget モードのノード色。使用率 80% 以上は警告色、50% 以上は強調色、残りは通常色。 */
internal fun budgetNodeColor(
    usage: Float?,
    primary: androidx.compose.ui.graphics.Color,
    dim: androidx.compose.ui.graphics.Color,
    warn: androidx.compose.ui.graphics.Color,
    accent: androidx.compose.ui.graphics.Color,
): androidx.compose.ui.graphics.Color = when {
    usage == null -> dim
    usage >= 0.8f -> warn
    usage >= 0.5f -> accent
    else -> primary
}

/** Budget モードの一覧。Activity ごとの上限・利用可能額と使用率バー。数値はこちらに残す。 */
@Composable
internal fun BudgetOverviewList(overview: Loaded<ApiHierarchyBudgetOverview>, activities: List<ApiHierarchyActivity>) {
    val names = activities.associate { it.id to it.name }
    LoadedView(overview) { o ->
        if (o.summaries.isEmpty()) {
            SelectableText("Budget がありません。")
            return@LoadedView
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            o.summaries.groupBy { it.activityId }.forEach { (activityId, rows) ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SelectableText(names[activityId] ?: activityId, style = MaterialTheme.typography.titleSmall)
                        rows.forEach { s ->
                            val used = (s.consumedMinor + s.reservedMinor).toFloat() / s.limitMinor.coerceAtLeast(1)
                            SelectableText(
                                "${s.period}: ${s.availableMinor} / ${s.limitMinor} ${s.currency} が利用可能",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            LinearProgressIndicator(progress = { used.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}
