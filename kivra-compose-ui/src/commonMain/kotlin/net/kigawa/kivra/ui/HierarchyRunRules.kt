package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyRun

/*
 * Phase 5 Execution の純粋ロジック(提案書 §11、docs/design/19 §2)。Hierarchy TaskRun 向け。
 * 既存の ExecutionRules.kt は CLI 経路の Run 監視(旧 UI の EXEC)で、そちらは変えない。
 * Run の中身・ログ・Terminal・Diff の API は未配線。UI は状態の整理と成果物名の扱いだけを持つ。
 * 終端・添付の可否の最終判定はサーバー。Terminal への直接入力は別途介入権限が必要で、UI は出さない。
 */

/** Run の状態の表示名。知らない状態はそのまま出す。 */
fun hierarchyRunStatusLabel(status: String): String = when (status) {
    "RUNNING" -> "実行中"
    "CANCELLING" -> "停止要求中"
    "SUCCEEDED" -> "成功"
    "FAILED" -> "失敗"
    "CANCELLED" -> "取消"
    else -> status
}

/** 停止要求を出せる状態。RUNNING のみ (RUNNING → CANCELLING)。 */
fun canStopHierarchyRun(status: String): Boolean = status == "RUNNING"

/**
 * 停止の確認 (CANCELLED) を出せる状態。CANCELLING のみ
 * (停止要求と停止完了を区別し、確認前に CANCELLED にしない。サーバーと同じ規則)。
 */
fun canConfirmStopHierarchyRun(status: String): Boolean = status == "CANCELLING"

/**
 * 状態ごとの終了の選択肢。RUNNING は成功/失敗、CANCELLING は停止確認 (取消)、
 * それ以外 (終端状態) は空。
 */
fun hierarchyRunFinishOptions(status: String): List<String> = when (status) {
    "RUNNING" -> listOf("SUCCEEDED", "FAILED")
    "CANCELLING" -> listOf("CANCELLED")
    else -> emptyList()
}

/** 状態別の件数。表示順は実行中・停止要求中・成功・失敗・取消、その後に知らない状態(受け取った順)。 */
fun hierarchyRunStatusCounts(runs: List<ApiHierarchyRun>): List<Pair<String, Int>> {
    val byStatus = runs.groupingBy { it.status }.eachCount()
    val known = listOf("RUNNING", "CANCELLING", "SUCCEEDED", "FAILED", "CANCELLED").filter { it in byStatus }
    val unknown = byStatus.keys.filter { it !in known }
    return (known + unknown).map { it to (byStatus[it] ?: 0) }
}

/** 状態の概要。「実行中 1 · 成功 2」の形。空は「Run はありません」。 */
fun hierarchyRunStatusSummary(runs: List<ApiHierarchyRun>): String =
    if (runs.isEmpty()) "Run はありません"
    else hierarchyRunStatusCounts(runs).joinToString(" · ") { (status, n) -> "${hierarchyRunStatusLabel(status)} $n" }

/** 成果物名の検査。空と 256 文字超を弾く(サーバーと同じ基準)。通れば null。 */
fun hierarchyArtifactNameError(name: String): String? = when {
    name.isBlank() -> "入力してください。"
    name.length > 256 -> "256 文字以内で入力してください。"
    else -> null
}
