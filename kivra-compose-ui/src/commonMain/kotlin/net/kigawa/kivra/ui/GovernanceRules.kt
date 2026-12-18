package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyPerm

/*
 * Phase 4 Governance の純粋ロジック(提案書 §9 §10、docs/design/19 §4.4 §4.5)。
 * 権限の付与・承認の可否の最終判定はサーバー。UI は表示の整理だけを持つ。
 * 割当の新規作成 API は無いため、割当表は表示と失効だけを扱う。
 */

/** 権限の割当の概要。「Domain 2 · Scoped 1 · Exec 0」の形。 */
fun bindSummaryText(domain: Int, scoped: Int, exec: Int): String =
    "Domain $domain · Scoped $scoped · Exec $exec"

/** 権限マトリクスの 1 行。同じ resource の Domain と Scoped の actions を並べる。 */
data class PermMatrixRow(val resource: String, val domainActions: List<String>, val scopedActions: List<String>)

/**
 * Domain Bind と Scoped Bind を resource ごとにまとめる。resource 名の順。
 * どちらか片方にしか無い resource も行になる(空の一方は「—」と表示する)。
 */
fun permMatrixRows(domain: List<ApiHierarchyPerm>, scoped: List<ApiHierarchyPerm>): List<PermMatrixRow> {
    val domainByResource = domain.associate { it.resource to it.actions }
    val scopedByResource = scoped.associate { it.resource to it.actions }
    return (domainByResource.keys + scopedByResource.keys).sorted().map { resource ->
        PermMatrixRow(
            resource = resource,
            domainActions = domainByResource[resource] ?: emptyList(),
            scopedActions = scopedByResource[resource] ?: emptyList(),
        )
    }
}

/** actions の表示。空は「—」。 */
fun permActionsText(actions: List<String>): String = if (actions.isEmpty()) "—" else actions.joinToString(", ")

/**
 * 改変要求の revision の一致表示。期待 revision と現在の revision を比べる。
 * 現在値が読めていないときは「取得できません」。最終判定はサーバーが行う。
 */
fun revisionConsistencyText(expected: Long, current: Long?): String = when {
    current == null -> "取得できません"
    expected == current -> "一致"
    else -> "不一致（競合の可能性）"
}

/** 改変の差分の行。対象パス・現在値・新値。現在値が読めていないときは「取得できません」。 */
fun modificationDiffRows(targetPath: String, currentValue: String?, newValue: String): List<OverviewRow> = listOf(
    OverviewRow("対象パス", targetPath.ifBlank { "—" }),
    OverviewRow("現在値", currentValue ?: "取得できません"),
    OverviewRow("新値", newValue.ifBlank { "—" }),
)
