package net.kigawa.kivra.db

import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.hierarchy.OperationAuditEvent
import net.kigawa.kivra.hierarchy.OperationAuditStore
import net.kigawa.kivra.hierarchy.OperationModeGrant
import net.kigawa.kivra.hierarchy.OperationModeGrantStore
import net.kigawa.kivra.hierarchy.UserActivityMemberStore
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/** V87: authenticated user -> USER Activity links. */
class DbUserActivityMemberStore(
    private val database: Database,
    private val clock: Clock = Clock.systemUTC(),
) : UserActivityMemberStore {
    override fun isMember(activityId: ActivityId, ownerKey: String): Boolean = transaction(database) {
        HierarchyUserActivityMembersTable.selectAll()
            .where {
                (HierarchyUserActivityMembersTable.activityId eq activityId.value) and
                    (HierarchyUserActivityMembersTable.ownerKey eq ownerKey)
            }
            .any()
    }

    override fun activityIdsFor(ownerKey: String): List<ActivityId> = transaction(database) {
        HierarchyUserActivityMembersTable.selectAll()
            .where { HierarchyUserActivityMembersTable.ownerKey eq ownerKey }
            .map { ActivityId(it[HierarchyUserActivityMembersTable.activityId]) }
    }

    override fun membersFor(activityId: ActivityId): List<String> = transaction(database) {
        HierarchyUserActivityMembersTable.selectAll()
            .where { HierarchyUserActivityMembersTable.activityId eq activityId.value }
            .orderBy(HierarchyUserActivityMembersTable.ownerKey, SortOrder.ASC)
            .map { it[HierarchyUserActivityMembersTable.ownerKey] }
    }

    override fun add(activityId: ActivityId, ownerKey: String, at: Instant) {
        transaction(database) {
            val exists = HierarchyUserActivityMembersTable.selectAll()
                .where {
                    (HierarchyUserActivityMembersTable.activityId eq activityId.value) and
                        (HierarchyUserActivityMembersTable.ownerKey eq ownerKey)
                }
                .any()
            if (!exists) {
                HierarchyUserActivityMembersTable.insert {
                    it[HierarchyUserActivityMembersTable.activityId] = activityId.value
                    it[HierarchyUserActivityMembersTable.ownerKey] = ownerKey
                    it[createdAt] = at.toUtcLocal()
                }
            }
        }
    }

    override fun remove(activityId: ActivityId, ownerKey: String): Boolean = transaction(database) {
        HierarchyUserActivityMembersTable.deleteWhere {
            (HierarchyUserActivityMembersTable.activityId eq activityId.value) and
                (HierarchyUserActivityMembersTable.ownerKey eq ownerKey)
        } > 0
    }
}

class DbOperationModeGrantStore(
    private val database: Database,
    private val clock: Clock = Clock.systemUTC(),
) : OperationModeGrantStore {
    override fun create(grant: OperationModeGrant) {
        transaction(database) {
            OperationModeGrantsTable.insert {
                it[tokenHash] = grant.tokenHash
                it[principalKey] = grant.principal
                it[issuedAt] = grant.issuedAt.toUtcLocal()
                it[expiresAt] = grant.expiresAt.toUtcLocal()
                it[revokedAt] = grant.revokedAt?.toUtcLocal()
            }
        }
    }

    override fun find(tokenHash: String): OperationModeGrant? = transaction(database) {
        OperationModeGrantsTable.selectAll()
            .where { OperationModeGrantsTable.tokenHash eq tokenHash }
            .firstOrNull()
            ?.let {
                OperationModeGrant(
                    tokenHash = it[OperationModeGrantsTable.tokenHash],
                    principal = it[OperationModeGrantsTable.principalKey],
                    issuedAt = it[OperationModeGrantsTable.issuedAt].toInstantUtc(),
                    expiresAt = it[OperationModeGrantsTable.expiresAt].toInstantUtc(),
                    revokedAt = it[OperationModeGrantsTable.revokedAt]?.toInstantUtc(),
                )
            }
    }

    override fun revoke(tokenHash: String, at: Instant): Boolean = transaction(database) {
        OperationModeGrantsTable.update({
            (OperationModeGrantsTable.tokenHash eq tokenHash) and OperationModeGrantsTable.revokedAt.isNull()
        }) {
            it[revokedAt] = at.toUtcLocal()
        } > 0
    }

    override fun revokeAll(principal: String, at: Instant): Int = transaction(database) {
        OperationModeGrantsTable.update({
            (OperationModeGrantsTable.principalKey eq principal) and OperationModeGrantsTable.revokedAt.isNull()
        }) {
            it[revokedAt] = at.toUtcLocal()
        }
    }
}

class DbOperationAuditStore(
    private val database: Database,
    private val clock: Clock = Clock.systemUTC(),
) : OperationAuditStore {
    override fun append(event: OperationAuditEvent) {
        transaction(database) {
            OperationAuditEventsTable.insert {
                it[occurredAt] = event.occurredAt.toUtcLocal()
                it[actorRef] = event.actorRef
                it[operationMode] = event.mode
                it[actingActivityId] = event.actingActivityId
                it[action] = event.action
                it[target] = event.target
                it[result] = event.result
                it[detail] = event.detail
            }
        }
    }

    override fun all(): List<OperationAuditEvent> = transaction(database) {
        OperationAuditEventsTable.selectAll()
            .orderBy(OperationAuditEventsTable.id, SortOrder.ASC)
            .map {
                OperationAuditEvent(
                    id = it[OperationAuditEventsTable.id],
                    occurredAt = it[OperationAuditEventsTable.occurredAt].toInstantUtc(),
                    actorRef = it[OperationAuditEventsTable.actorRef],
                    mode = it[OperationAuditEventsTable.operationMode],
                    actingActivityId = it[OperationAuditEventsTable.actingActivityId],
                    action = it[OperationAuditEventsTable.action],
                    target = it[OperationAuditEventsTable.target],
                    result = it[OperationAuditEventsTable.result],
                    detail = it[OperationAuditEventsTable.detail],
                )
            }
    }
}

private fun Instant.toUtcLocal(): LocalDateTime = LocalDateTime.ofInstant(this, ZoneOffset.UTC)
private fun LocalDateTime.toInstantUtc(): Instant = toInstant(ZoneOffset.UTC)
