package net.kigawa.kivra.db

import java.time.Clock
import net.kigawa.kivra.core.hierarchy.EntityRef
import org.jetbrains.exposed.exceptions.ExposedSQLException
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction

/*
 * Caller identity bindings for the hierarchy (V86): which authenticated Task API principal may act as
 * which hierarchy entity. The comms routes read it to enforce the message sender (§6.2) and the
 * modification approver (§8.3); the REST routes manage the bindings. The existence of the entity is
 * validated by the caller (the table is polymorphic and has no FK), and the principal's shape is
 * validated there too (validPrincipal), so this store is a dumb CRUD.
 */

/** Read side the comms routes depend on. */
interface HierarchyPrincipalLookup {
    /**
     * The hierarchy entities [principal] may act as. Null when the lookup fails: callers refuse
     * (fail closed), the same rule as the assignee lookup in the permission service.
     */
    fun entitiesOf(principal: String): Set<EntityRef>?
}

class DbHierarchyPrincipalStore(private val database: Database, private val clock: Clock) : HierarchyPrincipalLookup {
    /** Binds [principal] to [ref]. Idempotent: an existing row is left as it is. */
    fun bind(ref: EntityRef, principal: String): Unit = transaction(database) {
        try {
            HierarchyEntityPrincipalsTable.insert {
                it[entityKind] = entityKindOf(ref)
                it[entityId] = entityIdOf(ref)
                it[HierarchyEntityPrincipalsTable.principal] = principal
                it[createdAt] = utcNow(clock)
            }
        } catch (e: ExposedSQLException) {
            if (!e.isUniqueViolation()) throw e
        }
    }

    /** Removes the binding of [principal] from [ref]. Idempotent: an absent row is fine. */
    fun unbind(ref: EntityRef, principal: String): Unit = transaction(database) {
        HierarchyEntityPrincipalsTable.deleteWhere {
            (HierarchyEntityPrincipalsTable.entityKind eq entityKindOf(ref)) and
                (HierarchyEntityPrincipalsTable.entityId eq entityIdOf(ref)) and
                (HierarchyEntityPrincipalsTable.principal eq principal)
        }
    }

    /** The principals bound to [ref], oldest first. */
    fun principalsOf(ref: EntityRef): List<String> = transaction(database) {
        HierarchyEntityPrincipalsTable.selectAll()
            .where {
                (HierarchyEntityPrincipalsTable.entityKind eq entityKindOf(ref)) and
                    (HierarchyEntityPrincipalsTable.entityId eq entityIdOf(ref))
            }
            .orderBy(HierarchyEntityPrincipalsTable.createdAt)
            .map { it[HierarchyEntityPrincipalsTable.principal] }
    }

    override fun entitiesOf(principal: String): Set<EntityRef> = transaction(database) {
        HierarchyEntityPrincipalsTable.selectAll()
            .where { HierarchyEntityPrincipalsTable.principal eq principal }
            .map { entityRefOf(it[HierarchyEntityPrincipalsTable.entityKind], it[HierarchyEntityPrincipalsTable.entityId]) }
            .toSet()
    }

    private fun entityKindOf(ref: EntityRef): String = when (ref) {
        is EntityRef.Activity -> "ACTIVITY"
        is EntityRef.Order -> "ORDER"
        is EntityRef.Task -> "TASK"
    }

    private fun entityIdOf(ref: EntityRef): String = when (ref) {
        is EntityRef.Activity -> ref.id.value
        is EntityRef.Order -> ref.id.value
        is EntityRef.Task -> ref.id.value
    }

    private fun entityRefOf(kind: String, id: String): EntityRef = when (kind) {
        "ACTIVITY" -> EntityRef.Activity(net.kigawa.kivra.core.hierarchy.ActivityId(id))
        "ORDER" -> EntityRef.Order(net.kigawa.kivra.core.hierarchy.OrderId(id))
        "TASK" -> EntityRef.Task(net.kigawa.kivra.core.hierarchy.TaskId(id))
        else -> error("unknown entity kind in hierarchy_entity_principals: $kind")
    }
}
