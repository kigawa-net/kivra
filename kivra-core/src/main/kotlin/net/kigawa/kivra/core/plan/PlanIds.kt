package net.kigawa.kivra.core.plan

import net.kigawa.kivra.core.hierarchy.HIERARCHY_PROJECT_ID_SHAPE

/**
 * Plan / Planner / Project の ID (Kivra 全体設計仕様 2026-12-15 §15)。
 *
 * `Plan` は Activity / Project の階層に属さない独立した計画空間であり、
 * [PlanId] はその空間の識別子である。作成者や対象 Project への参照は
 * 親子関係ではないので、ここには親 ID を持たない。
 */
@JvmInline value class PlanId(val value: String) {
    init { require(value.isNotBlank()) { "plan id must not be blank" } }
}

@JvmInline value class PlannerId(val value: String) {
    init { require(value.isNotBlank()) { "planner id must not be blank" } }
}

@JvmInline value class PlanInvitationId(val value: String) {
    init { require(value.isNotBlank()) { "plan invitation id must not be blank" } }
}

@JvmInline value class PlanRevisionId(val value: String) {
    init { require(value.isNotBlank()) { "plan revision id must not be blank" } }
}

/** Planner の計画策定費用の ID (docs/design/25-plan-cost.md)。 */
@JvmInline value class PlanCostId(val value: String) {
    init { require(value.isNotBlank()) { "plan cost id must not be blank" } }
}

/** 監査イベントの ID (docs/design/24-plan-audit.md)。 */
@JvmInline value class PlanAuditEventId(val value: String) {
    init { require(value.isNotBlank()) { "plan audit event id must not be blank" } }
}

/**
 * Project の ID。既存の `projects` 表 (CHAR(26) ULID) と同じ形に合わせる。
 * Activity の `projectId` と同じ識別子空間である。
 */
@JvmInline value class ProjectId(val value: String) {
    init { require(HIERARCHY_PROJECT_ID_SHAPE.matches(value)) { "project id must be a ULID" } }
}

@JvmInline value class ProjectRevisionId(val value: String) {
    init { require(value.isNotBlank()) { "project revision id must not be blank" } }
}
