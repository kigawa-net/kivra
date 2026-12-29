package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyEntityRef
import net.kigawa.kivra.ui.api.ApiHierarchyModification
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
 * 要求された 1 権限が、付与元の権限集合のいずれかに包含されるか。
 * core の `covers` と同じ条件 (同一 resource、actions 部分集合、付与側制約 ⊆ 要求側制約)。
 * 表示用の判定であり、付与の最終判定はサーバー。
 */
fun permCovers(granted: List<ApiHierarchyPerm>, requested: ApiHierarchyPerm): Boolean =
    granted.any { g ->
        g.resource == requested.resource &&
            requested.actions.all { it in g.actions } &&
            g.constraints.all { it in requested.constraints }
    }

/** 要求した権限 1 行の、付与元によるカバー判定。 */
data class PermCoverageRow(val requested: ApiHierarchyPerm, val covered: Boolean)

/** 要求した各行が付与元の権限でカバーされるか (範囲の表示用)。 */
fun permCoverageRows(granted: List<ApiHierarchyPerm>, requested: List<ApiHierarchyPerm>): List<PermCoverageRow> =
    requested.map { PermCoverageRow(it, permCovers(granted, it)) }

/**
 * 割当種別ごとに、付与元のどちらの権限集合が範囲の基準になるか (core `checkBindAssignment` と同じ)。
 * Domain = 自身の管理領域、Scoped = 子への引き継ぎ範囲。
 */
fun grantSourceKind(assignment: String): String = when (assignment) {
    "ACTIVITY_TO_OWN_ORDER_DOMAIN", "ORDER_TO_OWN_TASK_EXEC" -> "Domain"
    "ACTIVITY_TO_CHILD_DOMAIN", "ACTIVITY_TO_CHILD_SCOPED",
    "ACTIVITY_TO_OWN_ORDER_SCOPED",
    "ORDER_TO_CHILD_DOMAIN", "ORDER_TO_CHILD_SCOPED",
    -> "Scoped"
    else -> "—"
}

/** 割当種別に対応する付与元の保有権限 (Domain または Scoped)。 */
fun grantSourcePerms(
    assignment: String,
    domain: List<ApiHierarchyPerm>,
    scoped: List<ApiHierarchyPerm>,
): List<ApiHierarchyPerm> = when (grantSourceKind(assignment)) {
    "Domain" -> domain
    "Scoped" -> scoped
    else -> emptyList()
}

/**
 * 親が保持しているが、この対象がまだ持っていない権限 (「親から未割当」の表示用)。
 * 対象が親の権限を部分的にしか持たない場合も、その親側の行を未割当として出す。
 */
fun unassignedParentPerms(
    parentSource: List<ApiHierarchyPerm>,
    held: List<ApiHierarchyPerm>,
): List<ApiHierarchyPerm> =
    parentSource.filter { source -> !permCovers(held, source) }.distinct()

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

/** 改変の申請者と対象が同じか (自己改変)。Root 以外は親の承認が要る (確定 UI 仕様)。 */
fun isSelfModification(m: ApiHierarchyModification): Boolean =
    m.requester.kind == m.target.kind && m.requester.id == m.target.id

/** 自己改変と親による子改変を区別する表示 (確定 UI 仕様)。 */
fun modificationOriginLabel(m: ApiHierarchyModification): String =
    if (isSelfModification(m)) "自己改変 (親の承認)" else "子からの改変 (親が承認)"

/** 申請者・承認者・対象の表示。自己改変と子改変の混同を防ぐ。 */
fun modificationActorsText(m: ApiHierarchyModification): String {
    fun ref(r: ApiHierarchyEntityRef) = "${r.kind}/${r.id}"
    return "申請者 ${ref(m.requester)} · 承認者 ${ref(m.approver)} · 対象 ${ref(m.target)}"
}
