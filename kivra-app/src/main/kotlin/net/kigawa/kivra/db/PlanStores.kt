package net.kigawa.kivra.db

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Money
import net.kigawa.kivra.hierarchy.HierarchyChangeHub
import net.kigawa.kivra.core.plan.InvitationStatus
import net.kigawa.kivra.core.plan.JudgementVerdict
import net.kigawa.kivra.core.plan.Milestone
import net.kigawa.kivra.core.plan.ParticipantPlan
import net.kigawa.kivra.core.plan.Plan
import net.kigawa.kivra.core.plan.PlanAgreementRule
import net.kigawa.kivra.core.plan.PlanAuditAction
import net.kigawa.kivra.core.plan.PlanCostId
import net.kigawa.kivra.core.plan.PlanCostStore
import net.kigawa.kivra.core.plan.PlanJudgement
import net.kigawa.kivra.core.plan.PlanJudgementId
import net.kigawa.kivra.core.plan.PlanJudgementStore
import net.kigawa.kivra.core.plan.PlannerCost
import net.kigawa.kivra.core.plan.PlannerMemory
import net.kigawa.kivra.core.plan.PlannerMemoryId
import net.kigawa.kivra.core.plan.PlannerMemoryStore
import net.kigawa.kivra.core.hierarchy.CostType
import net.kigawa.kivra.core.plan.PlanAuditEvent
import net.kigawa.kivra.core.plan.PlanAuditEventId
import net.kigawa.kivra.core.plan.PlanAuditStore
import net.kigawa.kivra.core.plan.PlanId
import net.kigawa.kivra.core.plan.PlanInvitation
import net.kigawa.kivra.core.plan.PlanInvitationId
import net.kigawa.kivra.core.plan.PlanInvitationStore
import net.kigawa.kivra.core.plan.PlanMessage
import net.kigawa.kivra.core.plan.PlanMessageId
import net.kigawa.kivra.core.plan.PlanMessageStore
import net.kigawa.kivra.core.plan.PlanRevision
import net.kigawa.kivra.core.plan.PlanRevisionId
import net.kigawa.kivra.core.plan.PlanRevisionStore
import net.kigawa.kivra.core.plan.PlanStatus
import net.kigawa.kivra.core.plan.PlanStore
import net.kigawa.kivra.core.plan.PlanType
import net.kigawa.kivra.core.plan.Planner
import net.kigawa.kivra.core.plan.PlannerId
import net.kigawa.kivra.core.plan.PlannerStatus
import net.kigawa.kivra.core.plan.PlannerStore
import net.kigawa.kivra.core.plan.Project
import net.kigawa.kivra.core.plan.ProjectDefinition
import net.kigawa.kivra.core.plan.ProjectId
import net.kigawa.kivra.core.plan.ProjectRevision
import net.kigawa.kivra.core.plan.ProjectRevisionId
import net.kigawa.kivra.core.plan.ProjectStatus
import net.kigawa.kivra.core.plan.ProjectStore
import net.kigawa.kivra.core.hierarchy.parseEntityRef
import net.kigawa.kivra.core.plan.Requirement
import net.kigawa.kivra.core.plan.Risk
import org.jetbrains.exposed.exceptions.ExposedSQLException
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/** JSON codec for the definition column. The stored shape is app-internal; the core model stays serialization-free. */
private val planJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** Plan / Project の書き込み後に Hierarchy SSE (`/api/hierarchy/events`) で通知する。 */
private fun <T> writeTransaction(database: Database, body: Transaction.() -> T): T {
    val result = transaction(database) { body() }
    HierarchyChangeHub.publish()
    return result
}

@Serializable
private data class RequirementJson(val title: String, val detail: String = "")

@Serializable
private data class ParticipantJson(val activityId: String, val role: String? = null)

@Serializable
private data class MilestoneJson(val name: String, val target: String? = null)

@Serializable
private data class RiskJson(val description: String, val mitigation: String? = null)

@Serializable
private data class DefinitionJson(
    val name: String,
    val description: String = "",
    val parentProjectId: String? = null,
    val parentActivityId: String? = null,
    val requirements: List<RequirementJson> = emptyList(),
    val architecture: String = "",
    val scope: String = "",
    val strategy: String = "",
    val participants: List<ParticipantJson> = emptyList(),
    val budgetMinor: Long? = null,
    val currency: String = "JPY",
    val milestones: List<MilestoneJson> = emptyList(),
    val completionCriteria: List<String> = emptyList(),
    val risks: List<RiskJson> = emptyList(),
)

private fun ProjectDefinition.toJson(): DefinitionJson = DefinitionJson(
    name = name,
    description = description,
    parentProjectId = parentProjectId?.value,
    parentActivityId = parentActivityId?.value,
    requirements = requirements.map { RequirementJson(it.title, it.detail) },
    architecture = architecture,
    scope = scope,
    strategy = strategy,
    participants = participants.map { ParticipantJson(it.activityId.value, it.role) },
    budgetMinor = budget?.amountMinor,
    currency = budget?.currency ?: "JPY",
    milestones = milestones.map { MilestoneJson(it.name, it.target) },
    completionCriteria = completionCriteria,
    risks = risks.map { RiskJson(it.description, it.mitigation) },
)

private fun DefinitionJson.toModel(): ProjectDefinition = ProjectDefinition(
    name = name,
    description = description,
    parentProjectId = parentProjectId?.let(::ProjectId),
    parentActivityId = parentActivityId?.let(::ActivityId),
    requirements = requirements.map { Requirement(it.title, it.detail) },
    architecture = architecture,
    scope = scope,
    strategy = strategy,
    participants = participants.map { ParticipantPlan(ActivityId(it.activityId), it.role) },
    budget = budgetMinor?.let { Money(it, currency) },
    milestones = milestones.map { Milestone(it.name, it.target) },
    completionCriteria = completionCriteria,
    risks = risks.map { Risk(it.description, it.mitigation) },
)

private fun EntityRef.refKind(): String = when (this) {
    is EntityRef.Activity -> "ACTIVITY"
    is EntityRef.Order -> "ORDER"
    is EntityRef.Task -> "TASK"
}

private fun EntityRef.refId(): String = when (this) {
    is EntityRef.Activity -> id.value
    is EntityRef.Order -> id.value
    is EntityRef.Task -> id.value
}

private fun Instant.toDb(): LocalDateTime =
    LocalDateTime.ofInstant(this, ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)

private fun LocalDateTime.toInstantUtc(): Instant = toInstant(ZoneOffset.UTC)

private fun ResultRow.toPlan(): Plan = Plan(
    id = PlanId(this[PlansTable.id]),
    createdBy = ActivityId(this[PlansTable.createdByActivityId]),
    type = PlanType.valueOf(this[PlansTable.type]),
    targetProjectId = this[PlansTable.targetProjectId]?.let(::ProjectId),
    baseProjectRevisionId = this[PlansTable.baseProjectRevisionId]?.let(::ProjectRevisionId),
    activeRevisionId = this[PlansTable.activeRevisionId]?.let(::PlanRevisionId),
    name = this[PlansTable.name],
    description = this[PlansTable.description],
    status = PlanStatus.valueOf(this[PlansTable.status]),
    agreementRule = PlanAgreementRule.valueOf(this[PlansTable.agreementRule]),
    createdAt = this[PlansTable.createdAt].toInstantUtc(),
    updatedAt = this[PlansTable.updatedAt].toInstantUtc(),
)

private fun ResultRow.toPlanner(): Planner = Planner(
    id = PlannerId(this[PlannersTable.id]),
    planId = PlanId(this[PlannersTable.planId]),
    activityId = ActivityId(this[PlannersTable.activityId]),
    role = this[PlannersTable.role],
    status = PlannerStatus.valueOf(this[PlannersTable.status]),
    joinedAt = this[PlannersTable.joinedAt].toInstantUtc(),
    leftAt = this[PlannersTable.leftAt]?.toInstantUtc(),
)

private fun ResultRow.toInvitation(): PlanInvitation = PlanInvitation(
    id = PlanInvitationId(this[PlanInvitationsTable.id]),
    planId = PlanId(this[PlanInvitationsTable.planId]),
    activityId = ActivityId(this[PlanInvitationsTable.activityId]),
    invitedBy = requireNotNull(
        parseEntityRef(this[PlanInvitationsTable.invitedByKind], this[PlanInvitationsTable.invitedById]),
    ) { "stored invitation has an unknown inviter kind" },
    status = InvitationStatus.valueOf(this[PlanInvitationsTable.status]),
    createdAt = this[PlanInvitationsTable.createdAt].toInstantUtc(),
)

private fun ResultRow.toPlanRevision(): PlanRevision = PlanRevision(
    id = PlanRevisionId(this[PlanRevisionsTable.id]),
    planId = PlanId(this[PlanRevisionsTable.planId]),
    revision = this[PlanRevisionsTable.revision],
    definition = planJson.decodeFromString<DefinitionJson>(this[PlanRevisionsTable.definition]).toModel(),
    rationale = this[PlanRevisionsTable.rationale],
    createdBy = PlannerId(this[PlanRevisionsTable.createdBy]),
    createdAt = this[PlanRevisionsTable.createdAt].toInstantUtc(),
)

/**
 * The V84 columns are read by raw SQL. `ProjectsTable` stays the V38 shape so that the existing repositories and
 * the partial-schema migration tests keep working; only this store needs the plan columns.
 */
private fun java.sql.ResultSet.toProject(): Project = Project(
    id = ProjectId(getString("project_id")),
    parentId = getString("parent_id")?.let(::ProjectId),
    currentRevisionId = getString("current_revision_id")?.let(::ProjectRevisionId),
    status = ProjectStatus.valueOf(getString("status")),
    createdAt = getObject("created_at", LocalDateTime::class.java).toInstantUtc(),
    updatedAt = getObject("updated_at", LocalDateTime::class.java).toInstantUtc(),
    parentActivityId = getString("parent_activity_id")?.let(::ActivityId),
)

private val PROJECT_COLUMNS = "project_id, parent_id, current_revision_id, status, parent_activity_id, created_at, updated_at"

private fun ResultRow.toProjectRevision(): ProjectRevision = ProjectRevision(
    id = ProjectRevisionId(this[ProjectRevisionsTable.id]),
    projectId = ProjectId(this[ProjectRevisionsTable.projectId]),
    sourcePlanId = PlanId(this[ProjectRevisionsTable.sourcePlanId]),
    sourcePlanRevisionId = PlanRevisionId(this[ProjectRevisionsTable.sourcePlanRevisionId]),
    previousRevisionId = this[ProjectRevisionsTable.previousRevisionId]?.let(::ProjectRevisionId),
    revision = this[ProjectRevisionsTable.revision],
    definition = planJson.decodeFromString<DefinitionJson>(this[ProjectRevisionsTable.definition]).toModel(),
    createdAt = this[ProjectRevisionsTable.createdAt].toInstantUtc(),
)

class DbPlanStore(private val database: Database) : PlanStore {
    override fun get(id: PlanId): Plan? = transaction(database) {
        PlansTable.selectAll().where { PlansTable.id eq id.value }.firstOrNull()?.toPlan()
    }

    override fun all(): List<Plan> = transaction(database) {
        PlansTable.selectAll().orderBy(PlansTable.createdAt).map { it.toPlan() }
    }

    override fun createdBy(activityId: ActivityId): List<Plan> = transaction(database) {
        PlansTable.selectAll().where { PlansTable.createdByActivityId eq activityId.value }
            .orderBy(PlansTable.createdAt).map { it.toPlan() }
    }

    override fun put(plan: Plan): Unit = writeTransaction(database) {
        val updated = PlansTable.update({ PlansTable.id eq plan.id.value }) {
            it[createdByActivityId] = plan.createdBy.value
            it[type] = plan.type.name
            it[targetProjectId] = plan.targetProjectId?.value
            it[baseProjectRevisionId] = plan.baseProjectRevisionId?.value
            it[activeRevisionId] = plan.activeRevisionId?.value
            it[name] = plan.name
            it[description] = plan.description
            it[status] = plan.status.name
            it[agreementRule] = plan.agreementRule.name
            it[updatedAt] = plan.updatedAt.toDb()
        }
        if (updated == 0) {
            PlansTable.insert {
                it[id] = plan.id.value
                it[createdByActivityId] = plan.createdBy.value
                it[type] = plan.type.name
                it[targetProjectId] = plan.targetProjectId?.value
                it[baseProjectRevisionId] = plan.baseProjectRevisionId?.value
                it[activeRevisionId] = plan.activeRevisionId?.value
                it[name] = plan.name
                it[description] = plan.description
                it[status] = plan.status.name
                it[agreementRule] = plan.agreementRule.name
                it[createdAt] = plan.createdAt.toDb()
                it[updatedAt] = plan.updatedAt.toDb()
            }
        }
    }
}

class DbPlannerStore(private val database: Database) : PlannerStore {
    override fun get(id: PlannerId): Planner? = transaction(database) {
        PlannersTable.selectAll().where { PlannersTable.id eq id.value }.firstOrNull()?.toPlanner()
    }

    override fun ofPlan(planId: PlanId): List<Planner> = transaction(database) {
        PlannersTable.selectAll().where { PlannersTable.planId eq planId.value }
            .orderBy(PlannersTable.joinedAt).map { it.toPlanner() }
    }

    override fun put(planner: Planner): Unit = writeTransaction(database) {
        val updated = PlannersTable.update({ PlannersTable.id eq planner.id.value }) {
            it[planId] = planner.planId.value
            it[activityId] = planner.activityId.value
            it[role] = planner.role
            it[status] = planner.status.name
            it[leftAt] = planner.leftAt?.toDb()
        }
        if (updated == 0) {
            PlannersTable.insert {
                it[id] = planner.id.value
                it[planId] = planner.planId.value
                it[activityId] = planner.activityId.value
                it[role] = planner.role
                it[status] = planner.status.name
                it[joinedAt] = planner.joinedAt.toDb()
                it[leftAt] = planner.leftAt?.toDb()
            }
        }
    }
}

class DbPlanInvitationStore(private val database: Database) : PlanInvitationStore {
    override fun get(id: PlanInvitationId): PlanInvitation? = transaction(database) {
        PlanInvitationsTable.selectAll().where { PlanInvitationsTable.id eq id.value }
            .firstOrNull()?.toInvitation()
    }

    override fun ofPlan(planId: PlanId): List<PlanInvitation> = transaction(database) {
        PlanInvitationsTable.selectAll().where { PlanInvitationsTable.planId eq planId.value }
            .orderBy(
                PlanInvitationsTable.createdAt to SortOrder.ASC,
                PlanInvitationsTable.id to SortOrder.ASC,
            ).map { it.toInvitation() }
    }

    override fun ofActivity(activityId: ActivityId): List<PlanInvitation> = transaction(database) {
        PlanInvitationsTable.selectAll().where { PlanInvitationsTable.activityId eq activityId.value }
            .orderBy(
                PlanInvitationsTable.createdAt to SortOrder.ASC,
                PlanInvitationsTable.id to SortOrder.ASC,
            ).map { it.toInvitation() }
    }

    override fun put(invitation: PlanInvitation): Unit = writeTransaction(database) {
        val updated = PlanInvitationsTable.update({ PlanInvitationsTable.id eq invitation.id.value }) {
            it[planId] = invitation.planId.value
            it[activityId] = invitation.activityId.value
            it[invitedByKind] = invitation.invitedBy.refKind()
            it[invitedById] = invitation.invitedBy.refId()
            it[status] = invitation.status.name
        }
        if (updated == 0) {
            PlanInvitationsTable.insert {
                it[id] = invitation.id.value
                it[planId] = invitation.planId.value
                it[activityId] = invitation.activityId.value
                it[invitedByKind] = invitation.invitedBy.refKind()
                it[invitedById] = invitation.invitedBy.refId()
                it[status] = invitation.status.name
                it[createdAt] = invitation.createdAt.toDb()
            }
        }
    }
}

class DbPlanRevisionStore(private val database: Database) : PlanRevisionStore {
    override fun get(id: PlanRevisionId): PlanRevision? = transaction(database) {
        PlanRevisionsTable.selectAll().where { PlanRevisionsTable.id eq id.value }
            .firstOrNull()?.toPlanRevision()
    }

    override fun ofPlan(planId: PlanId): List<PlanRevision> = transaction(database) {
        PlanRevisionsTable.selectAll().where { PlanRevisionsTable.planId eq planId.value }
            .orderBy(PlanRevisionsTable.revision).map { it.toPlanRevision() }
    }

    override fun put(revision: PlanRevision): Unit = writeTransaction(database) {
        val updated = PlanRevisionsTable.update({ PlanRevisionsTable.id eq revision.id.value }) {
            it[planId] = revision.planId.value
            it[PlanRevisionsTable.revision] = revision.revision
            it[definition] = planJson.encodeToString(revision.definition.toJson())
            it[rationale] = revision.rationale
            it[createdBy] = revision.createdBy.value
        }
        if (updated == 0) {
            PlanRevisionsTable.insert {
                it[id] = revision.id.value
                it[planId] = revision.planId.value
                it[PlanRevisionsTable.revision] = revision.revision
                it[definition] = planJson.encodeToString(revision.definition.toJson())
                it[rationale] = revision.rationale
                it[createdBy] = revision.createdBy.value
                it[createdAt] = revision.createdAt.toDb()
            }
        }
    }
}

class DbPlanMessageStore(private val database: Database) : PlanMessageStore {
    override fun ofPlan(planId: PlanId): List<PlanMessage> = transaction(database) {
        PlanMessagesTable.selectAll().where { PlanMessagesTable.planId eq planId.value }
            .orderBy(
                PlanMessagesTable.createdAt to SortOrder.ASC,
                PlanMessagesTable.id to SortOrder.ASC,
            )
            .map { row ->
                PlanMessage(
                    id = PlanMessageId(row[PlanMessagesTable.id]),
                    planId = PlanId(row[PlanMessagesTable.planId]),
                    senderPlannerId = PlannerId(row[PlanMessagesTable.senderPlannerId]),
                    recipientPlannerId = row[PlanMessagesTable.recipientPlannerId]?.let(::PlannerId),
                    content = row[PlanMessagesTable.content],
                    createdAt = row[PlanMessagesTable.createdAt].toInstantUtc(),
                )
            }
    }

    override fun put(message: PlanMessage): Unit = writeTransaction(database) {
        PlanMessagesTable.insert {
            it[id] = message.id.value
            it[planId] = message.planId.value
            it[senderPlannerId] = message.senderPlannerId.value
            it[recipientPlannerId] = message.recipientPlannerId?.value
            it[content] = message.content
            it[createdAt] = message.createdAt.toDb()
        }
    }
}

private fun ResultRow.toPlanAuditEvent(): PlanAuditEvent = PlanAuditEvent(
    id = PlanAuditEventId(this[PlanAuditEventsTable.id]),
    planId = this[PlanAuditEventsTable.planId]?.let(::PlanId),
    projectId = this[PlanAuditEventsTable.projectId]?.let(::ProjectId),
    action = PlanAuditAction.valueOf(this[PlanAuditEventsTable.action]),
    reason = this[PlanAuditEventsTable.reason],
    detail = this[PlanAuditEventsTable.detail],
    actorActivityId = this[PlanAuditEventsTable.actorActivityId],
    occurredAt = this[PlanAuditEventsTable.occurredAt].toInstantUtc(),
)

private fun ResultRow.toPlannerCost(): PlannerCost = PlannerCost(
    id = PlanCostId(this[PlannerCostsTable.id]),
    planId = PlanId(this[PlannerCostsTable.planId]),
    plannerId = PlannerId(this[PlannerCostsTable.plannerId]),
    activityId = ActivityId(this[PlannerCostsTable.activityId]),
    amount = Money(this[PlannerCostsTable.amountMinor], this[PlannerCostsTable.currency]),
    costType = CostType.valueOf(this[PlannerCostsTable.costType]),
    note = this[PlannerCostsTable.note],
    createdAt = this[PlannerCostsTable.createdAt].toInstantUtc(),
)

private fun ResultRow.toPlannerMemory(): PlannerMemory = PlannerMemory(
    id = PlannerMemoryId(this[PlannerMemoriesTable.id]),
    planId = PlanId(this[PlannerMemoriesTable.planId]),
    plannerId = PlannerId(this[PlannerMemoriesTable.plannerId]),
    content = this[PlannerMemoriesTable.content],
    createdAt = this[PlannerMemoriesTable.createdAt].toInstantUtc(),
)

private fun ResultRow.toPlanJudgement(): PlanJudgement = PlanJudgement(
    id = PlanJudgementId(this[PlanJudgementsTable.id]),
    planId = PlanId(this[PlanJudgementsTable.planId]),
    revisionId = PlanRevisionId(this[PlanJudgementsTable.revisionId]),
    plannerId = PlannerId(this[PlanJudgementsTable.plannerId]),
    verdict = JudgementVerdict.valueOf(this[PlanJudgementsTable.verdict]),
    comment = this[PlanJudgementsTable.comment],
    createdAt = this[PlanJudgementsTable.createdAt].toInstantUtc(),
)

/** Planner の判断の DB Store (V91)。追記専用で、書き換え・削除は実装しない (docs/design/27-plan-judgement.md)。 */
class DbPlanJudgementStore(private val database: Database) : PlanJudgementStore {
    override fun ofRevision(planId: PlanId, revisionId: PlanRevisionId): List<PlanJudgement> = transaction(database) {
        PlanJudgementsTable.selectAll().where {
            (PlanJudgementsTable.planId eq planId.value) and (PlanJudgementsTable.revisionId eq revisionId.value)
        }.orderBy(
            PlanJudgementsTable.createdAt to SortOrder.ASC,
            PlanJudgementsTable.id to SortOrder.ASC,
        ).map { it.toPlanJudgement() }
    }

    override fun ofPlan(planId: PlanId): List<PlanJudgement> = transaction(database) {
        PlanJudgementsTable.selectAll().where { PlanJudgementsTable.planId eq planId.value }
            .orderBy(
                PlanJudgementsTable.createdAt to SortOrder.ASC,
                PlanJudgementsTable.id to SortOrder.ASC,
            ).map { it.toPlanJudgement() }
    }

    override fun put(judgement: PlanJudgement): Unit = writeTransaction(database) {
        PlanJudgementsTable.insert {
            it[id] = judgement.id.value
            it[planId] = judgement.planId.value
            it[revisionId] = judgement.revisionId.value
            it[plannerId] = judgement.plannerId.value
            it[verdict] = judgement.verdict.name
            it[comment] = judgement.comment
            it[createdAt] = judgement.createdAt.toDb()
        }
    }
}

/** 作業メモの DB Store (V90)。追記専用で、書き換え・削除は実装しない (docs/design/26-plan-context-memory.md)。 */
class DbPlannerMemoryStore(private val database: Database) : PlannerMemoryStore {
    override fun ofPlan(planId: PlanId): List<PlannerMemory> = transaction(database) {
        PlannerMemoriesTable.selectAll().where { PlannerMemoriesTable.planId eq planId.value }
            .orderBy(
                PlannerMemoriesTable.createdAt to SortOrder.ASC,
                PlannerMemoriesTable.id to SortOrder.ASC,
            ).map { it.toPlannerMemory() }
    }

    override fun ofPlanner(planId: PlanId, plannerId: PlannerId): List<PlannerMemory> = transaction(database) {
        PlannerMemoriesTable.selectAll().where {
            (PlannerMemoriesTable.planId eq planId.value) and (PlannerMemoriesTable.plannerId eq plannerId.value)
        }.orderBy(
            PlannerMemoriesTable.createdAt to SortOrder.ASC,
            PlannerMemoriesTable.id to SortOrder.ASC,
        ).map { it.toPlannerMemory() }
    }

    override fun put(memory: PlannerMemory): Unit = writeTransaction(database) {
        PlannerMemoriesTable.insert {
            it[id] = memory.id.value
            it[planId] = memory.planId.value
            it[plannerId] = memory.plannerId.value
            it[content] = memory.content
            it[createdAt] = memory.createdAt.toDb()
        }
    }
}

/** 計画策定費用の DB Store (V89)。追記専用で、書き換え・削除は実装しない (docs/design/25-plan-cost.md)。 */
class DbPlanCostStore(private val database: Database) : PlanCostStore {
    override fun ofPlan(planId: PlanId): List<PlannerCost> = transaction(database) {
        PlannerCostsTable.selectAll().where { PlannerCostsTable.planId eq planId.value }
            .orderBy(
                PlannerCostsTable.createdAt to SortOrder.ASC,
                PlannerCostsTable.id to SortOrder.ASC,
            ).map { it.toPlannerCost() }
    }

    override fun put(cost: PlannerCost): Unit = writeTransaction(database) {
        PlannerCostsTable.insert {
            it[id] = cost.id.value
            it[planId] = cost.planId.value
            it[plannerId] = cost.plannerId.value
            it[activityId] = cost.activityId.value
            it[amountMinor] = cost.amount.amountMinor
            it[currency] = cost.amount.currency
            it[costType] = cost.costType.name
            it[note] = cost.note
            it[createdAt] = cost.createdAt.toDb()
        }
    }
}

/** 監査ログの DB Store (V88)。追記専用で、書き換え・削除は実装しない (docs/design/24-plan-audit.md)。 */
class DbPlanAuditStore(private val database: Database) : PlanAuditStore {
    override fun ofPlan(planId: PlanId): List<PlanAuditEvent> = transaction(database) {
        PlanAuditEventsTable.selectAll().where { PlanAuditEventsTable.planId eq planId.value }
            .orderBy(
                PlanAuditEventsTable.occurredAt to SortOrder.ASC,
                PlanAuditEventsTable.id to SortOrder.ASC,
            ).map { it.toPlanAuditEvent() }
    }

    override fun ofProject(projectId: ProjectId): List<PlanAuditEvent> = transaction(database) {
        PlanAuditEventsTable.selectAll().where { PlanAuditEventsTable.projectId eq projectId.value }
            .orderBy(
                PlanAuditEventsTable.occurredAt to SortOrder.ASC,
                PlanAuditEventsTable.id to SortOrder.ASC,
            ).map { it.toPlanAuditEvent() }
    }

    override fun put(event: PlanAuditEvent): Unit = writeTransaction(database) {
        PlanAuditEventsTable.insert {
            it[id] = event.id.value
            it[planId] = event.planId?.value
            it[projectId] = event.projectId?.value
            it[action] = event.action.name
            it[reason] = event.reason
            it[detail] = event.detail
            it[actorActivityId] = event.actorActivityId
            it[occurredAt] = event.occurredAt.toDb()
        }
    }
}

class DbProjectStore(private val database: Database) : ProjectStore {
    override fun get(id: ProjectId): Project? = transaction(database) {
        execQuery(
            "SELECT $PROJECT_COLUMNS FROM projects WHERE project_id = ?",
            id.value,
        ) { it.toProject() }.firstOrNull()
    }

    override fun all(): List<Project> = transaction(database) {
        execQuery("SELECT $PROJECT_COLUMNS FROM projects ORDER BY created_at") { it.toProject() }
    }

    override fun childrenOf(parentId: ProjectId): List<Project> = transaction(database) {
        execQuery(
            "SELECT $PROJECT_COLUMNS FROM projects WHERE parent_id = ? ORDER BY created_at",
            parentId.value,
        ) { it.toProject() }
    }

    override fun revisionsOf(projectId: ProjectId): List<ProjectRevision> = transaction(database) {
        ProjectRevisionsTable.selectAll().where { ProjectRevisionsTable.projectId eq projectId.value }
            .orderBy(ProjectRevisionsTable.revision).map { it.toProjectRevision() }
    }

    override fun revision(id: ProjectRevisionId): ProjectRevision? = transaction(database) {
        ProjectRevisionsTable.selectAll().where { ProjectRevisionsTable.id eq id.value }
            .firstOrNull()?.toProjectRevision()
    }

    override fun revisionBySourcePlanRevision(planRevisionId: PlanRevisionId): ProjectRevision? = transaction(database) {
        ProjectRevisionsTable.selectAll().where { ProjectRevisionsTable.sourcePlanRevisionId eq planRevisionId.value }
            .firstOrNull()?.toProjectRevision()
    }

    override fun putWithRevision(project: Project, revision: ProjectRevision): Boolean = try {
        writeTransaction(database) {
            // The project row goes first: project_revisions.project_id has an FK to it. The reverse pointer
            // (projects.current_revision_id) has no FK, so both rows can be written in one transaction.
            val updated = execUpdate(
                """
                UPDATE projects SET parent_id = ?, parent_activity_id = ?, current_revision_id = ?, status = ?, name = ?, description = ?, updated_at = ?
                WHERE project_id = ?
                """.trimIndent(),
                project.parentId?.value,
                project.parentActivityId?.value,
                project.currentRevisionId?.value,
                project.status.name,
                revision.definition.name,
                revision.definition.description,
                project.updatedAt.toDb(),
                project.id.value,
            )
            if (updated == 0) {
                execUpdate(
                    """
                    INSERT INTO projects (project_id, parent_id, parent_activity_id, current_revision_id, status, name, description, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    project.id.value,
                    project.parentId?.value,
                    project.parentActivityId?.value,
                    project.currentRevisionId?.value,
                    project.status.name,
                    revision.definition.name,
                    revision.definition.description,
                    project.createdAt.toDb(),
                    project.updatedAt.toDb(),
                )
            }
            ProjectRevisionsTable.insert {
                it[id] = revision.id.value
                it[projectId] = revision.projectId.value
                it[sourcePlanId] = revision.sourcePlanId.value
                it[sourcePlanRevisionId] = revision.sourcePlanRevisionId.value
                it[previousRevisionId] = revision.previousRevisionId?.value
                it[ProjectRevisionsTable.revision] = revision.revision
                it[definition] = planJson.encodeToString(revision.definition.toJson())
                it[createdAt] = revision.createdAt.toDb()
            }
        }
        true
    } catch (e: ExposedSQLException) {
        if (e.isUniqueViolation()) false else throw e
    }

    override fun put(project: Project): Unit = writeTransaction(database) {
        execUpdate(
            """
            UPDATE projects SET parent_id = ?, parent_activity_id = ?, current_revision_id = ?, status = ?, updated_at = ?
            WHERE project_id = ?
            """.trimIndent(),
            project.parentId?.value,
            project.parentActivityId?.value,
            project.currentRevisionId?.value,
            project.status.name,
            project.updatedAt.toDb(),
            project.id.value,
        )
    }
}
