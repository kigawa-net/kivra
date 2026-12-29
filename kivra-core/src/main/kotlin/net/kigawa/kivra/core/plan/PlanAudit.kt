package net.kigawa.kivra.core.plan

import java.time.Instant

/**
 * 監査ログの出来事 (docs/design/24-plan-audit.md, 仕様 §19 Audit)。
 *
 * Plan / Project の操作を追記専用で残す。特に Project の生成・改変の理由 (rationale) を
 * 操作と結び付けて記録する。監査ログは書き換え・削除の API を持たない。
 */
enum class PlanAuditAction {
    /** 計画の作成。reason は作成時の説明。 */
    PLAN_CREATED,
    /** Revision の提案。reason は rationale。 */
    REVISION_PROPOSED,
    /** 評価フェーズへ。reason は対象 Revision の rationale。 */
    REVIEW_OPENED,
    /** 確定。reason は確定した Revision の rationale。 */
    PLAN_FINALIZED,
    /** 適用による Project の生成。reason は確定 Revision の rationale。 */
    PROJECT_CREATED,
    /** 適用 (REPLAN) による Project の改変。reason は確定 Revision の rationale。 */
    PROJECT_REVISED,
    /** 適用の試行が拒否された。reason は確定 Revision の rationale、detail は拒否コード。 */
    APPLY_FAILED,
    /** Plan の状態変更。reason は入力した理由 (省略可)。 */
    PLAN_STATUS_CHANGED,
    /** Project の状態変更。reason は入力した理由 (省略可)。 */
    PROJECT_STATUS_CHANGED,
}

/**
 * 監査イベント 1 件。[planId] は Plan に紐づく操作だけ、[projectId] は Project に紐づく操作だけ入る
 * (Project の状態変更は Plan を持たないので [planId] は null)。
 * [actorActivityId] は通常モードの操作主体 (User Activity)。特権モード・LEGACY・未指定は null
 * (User Activity を偽装しない。docs/design/23)。
 */
data class PlanAuditEvent(
    val id: PlanAuditEventId,
    val planId: PlanId?,
    val projectId: ProjectId?,
    val action: PlanAuditAction,
    val reason: String,
    val detail: String?,
    val actorActivityId: String?,
    val occurredAt: Instant,
) {
    init {
        require(reason.length <= MAX_AUDIT_REASON_LENGTH) {
            "audit reason must be at most $MAX_AUDIT_REASON_LENGTH characters"
        }
        require(detail == null || detail.length <= MAX_AUDIT_DETAIL_LENGTH) {
            "audit detail must be at most $MAX_AUDIT_DETAIL_LENGTH characters"
        }
    }
}

/** rationale と同じ上限 (4000)。 */
const val MAX_AUDIT_REASON_LENGTH: Int = 4000

/** 補足 (Revision 番号・状態遷移・拒否コード) の上限。 */
const val MAX_AUDIT_DETAIL_LENGTH: Int = 500
