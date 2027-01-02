package net.kigawa.kivra.core.plan

import java.time.Instant
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.EntityRef

/** Plan の種類 (§5.2)。CREATE は Project を作成し、REPLAN は既存 Project を改変する。 */
enum class PlanType { CREATE, REPLAN }

/** Plan のライフサイクル (§14)。未確定事項ではなく設計案だが、遷移は [checkPlanStatusTransition] で固定する。 */
enum class PlanStatus {
    CREATED,
    INVITING,
    PLANNING,
    REVIEWING,
    FINALIZED,
    APPLYING,
    APPLIED,
    APPLY_FAILED,
    SUSPENDED,
    CANCELLED,
    ARCHIVED,
}

/** Planner の状態 (§14)。LEFT / REMOVED は終端。 */
enum class PlannerStatus { ACTIVE, THINKING, WAITING, SUSPENDED, LEFT, REMOVED }

/** 招待の状態。PENDING からのみ応答でき、応答後は不変。 */
enum class InvitationStatus { PENDING, ACCEPTED, DECLINED, REVOKED }

/**
 * Plan (§5, §15)。親を持たない独立した計画空間である。
 *
 * [createdBy] と [targetProjectId] は参照関係であり、親子関係ではない。
 * 作成者は Plan の所有者ではなく、Planner として参加するかも独立して管理する。
 *
 * REPLAN の [baseProjectRevisionId] は対象 Project の作成時点の現在 Revision と一致する。対象が Revision を
 * 持たない (Plan を経ていない既存行) ときは null で、適用で Revision 1 を作る (docs/design/28-first-replan.md)。
 */
data class Plan(
    val id: PlanId,
    val createdBy: ActivityId,
    val type: PlanType,
    val targetProjectId: ProjectId?,
    val baseProjectRevisionId: ProjectRevisionId?,
    val activeRevisionId: PlanRevisionId?,
    val name: String,
    val description: String,
    val status: PlanStatus,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** 合意形成ルール (docs/design/29-agreement-rule.md)。既定は記録のみ (従来の確定条件のまま)。 */
    val agreementRule: PlanAgreementRule = PlanAgreementRule.RECORD_ONLY,
) {
    init {
        require(name.isNotBlank()) { "plan name must not be blank" }
        require(name.length <= 256) { "plan name must be at most 256 characters" }
        when (type) {
            PlanType.CREATE -> {
                require(targetProjectId == null) { "a CREATE plan must not have a target project" }
                require(baseProjectRevisionId == null) { "a CREATE plan must not have a base revision" }
            }
            PlanType.REPLAN -> {
                require(targetProjectId != null) { "a REPLAN plan must have a target project" }
                // baseProjectRevisionId が null は、Revision を持たない既存 Project の初回 Replan (docs/design/28)。
                // 一致は PlanManager が対象 Project の現在 Revision と突き合わせて検査する。
            }
        }
    }
}

/**
 * Planner (§6, §15)。特定の Plan に参加する Activity の意思決定インスタンスである。
 *
 * 同じ Activity が複数の Plan に参加しても、Plan ごとに独立した Planner を持つ。
 * 離脱しても対応 Activity や別 Plan の Planner には影響しない。
 */
data class Planner(
    val id: PlannerId,
    val planId: PlanId,
    val activityId: ActivityId,
    val role: String?,
    val status: PlannerStatus,
    val joinedAt: Instant,
    val leftAt: Instant?,
) {
    init {
        require(role == null || role.length <= 128) { "planner role must be at most 128 characters" }
        require((status == PlannerStatus.LEFT || status == PlannerStatus.REMOVED) == (leftAt != null)) {
            "leftAt is set exactly when the planner has left or was removed"
        }
    }
}

/** 招待 (§7.1, §15)。承諾されると Planner が生成される。 */
data class PlanInvitation(
    val id: PlanInvitationId,
    val planId: PlanId,
    val activityId: ActivityId,
    val invitedBy: EntityRef,
    val status: InvitationStatus,
    val createdAt: Instant,
)
