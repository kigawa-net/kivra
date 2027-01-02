package net.kigawa.kivra.db

import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.javatime.datetime

/** Exposed mirrors of V84 plan_* / project_revisions tables. The migration is the source of truth for DDL. */

object PlansTable : Table("plans") {
    val id = varchar("id", 64)
    val createdByActivityId = varchar("created_by_activity_id", 64)
    val type = varchar("type", 16)
    val targetProjectId = char("target_project_id", 26).nullable()
    val baseProjectRevisionId = varchar("base_project_revision_id", 64).nullable()
    val activeRevisionId = varchar("active_revision_id", 64).nullable()
    val name = varchar("name", 256)
    val description = text("description")
    val status = varchar("status", 32)
    /** 合意形成ルール (V93、docs/design/29-agreement-rule.md)。RECORD_ONLY / UNANIMOUS / MAJORITY。 */
    val agreementRule = varchar("agreement_rule", 16)
    val createdAt = datetime("created_at")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(id)
}

object PlannersTable : Table("planners") {
    val id = varchar("id", 64)
    val planId = varchar("plan_id", 64)
    val activityId = varchar("activity_id", 64)
    val role = varchar("role", 128).nullable()
    val status = varchar("status", 32)
    val joinedAt = datetime("joined_at")
    val leftAt = datetime("left_at").nullable()
    override val primaryKey = PrimaryKey(id)
}

object PlanInvitationsTable : Table("plan_invitations") {
    val id = varchar("id", 64)
    val planId = varchar("plan_id", 64)
    val activityId = varchar("activity_id", 64)
    val invitedByKind = varchar("invited_by_kind", 16)
    val invitedById = varchar("invited_by_id", 64)
    val status = varchar("status", 32)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

object PlanRevisionsTable : Table("plan_revisions") {
    val id = varchar("id", 64)
    val planId = varchar("plan_id", 64)
    val revision = long("revision")
    val definition = text("definition")
    val rationale = text("rationale")
    val createdBy = varchar("created_by", 64)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

object PlanMessagesTable : Table("plan_messages") {
    val id = varchar("id", 64)
    val planId = varchar("plan_id", 64)
    val senderPlannerId = varchar("sender_planner_id", 64)
    val recipientPlannerId = varchar("recipient_planner_id", 64).nullable()
    val content = text("content")
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

object PlanJudgementsTable : Table("plan_judgements") {
    val id = varchar("id", 64)
    val planId = varchar("plan_id", 64)
    val revisionId = varchar("revision_id", 64)
    val plannerId = varchar("planner_id", 64)
    val verdict = varchar("verdict", 16)
    val comment = text("comment")
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

object PlannerMemoriesTable : Table("planner_memories") {
    val id = varchar("id", 64)
    val planId = varchar("plan_id", 64)
    val plannerId = varchar("planner_id", 64)
    val content = text("content")
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

object PlannerCostsTable : Table("planner_costs") {
    val id = varchar("id", 64)
    val planId = varchar("plan_id", 64)
    val plannerId = varchar("planner_id", 64)
    val activityId = varchar("activity_id", 64)
    val amountMinor = long("amount_minor")
    val currency = varchar("currency", 16)
    val costType = varchar("cost_type", 32)
    val note = varchar("note", 500)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

object PlanAuditEventsTable : Table("plan_audit_events") {
    val id = varchar("id", 64)
    val planId = varchar("plan_id", 64).nullable()
    val projectId = char("project_id", 26).nullable()
    val action = varchar("action", 32)
    val reason = text("reason")
    val detail = varchar("detail", 500).nullable()
    val actorActivityId = varchar("actor_activity_id", 64).nullable()
    val occurredAt = datetime("occurred_at")
    override val primaryKey = PrimaryKey(id)
}

object ProjectRevisionsTable : Table("project_revisions") {
    val id = varchar("id", 64)
    val projectId = char("project_id", 26)
    val sourcePlanId = varchar("source_plan_id", 64)
    val sourcePlanRevisionId = varchar("source_plan_revision_id", 64)
    val previousRevisionId = varchar("previous_revision_id", 64).nullable()
    val revision = long("revision")
    val definition = text("definition")
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}
