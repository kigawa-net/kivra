package net.kigawa.kivra.db

import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.javatime.datetime

/** Exposed mirrors of V68 hierarchy_* tables. The migration is the source of truth for DDL. */

object HierarchyActivitiesTable : Table("hierarchy_activities") {
    val id = varchar("id", 64)
    val parentId = varchar("parent_id", 64).nullable()
    val type = varchar("type", 16)
    val name = varchar("name", 256)
    val description = text("description")
    val operationKind = varchar("operation_kind", 128)
    val operationConfig = text("operation_config")
    val domainBinds = text("domain_binds")
    val scopedBinds = text("scoped_binds")
    val revision = long("revision").default(0)
    val status = varchar("status", 32)
    /** 所属プロジェクト (ULID)。null は無所属。V70 で追加。 */
    val projectId = varchar("project_id", 26).nullable()
    val createdAt = datetime("created_at")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(id)
}

object HierarchyOrdersTable : Table("hierarchy_orders") {
    val id = varchar("id", 64)
    val activityId = varchar("activity_id", 64)
    val parentId = varchar("parent_id", 64).nullable()
    val title = varchar("title", 256)
    val description = text("description")
    val acceptanceCriteria = text("acceptance_criteria")
    val domainBinds = text("domain_binds")
    val scopedBinds = text("scoped_binds")
    val revision = long("revision").default(0)
    val status = varchar("status", 32)
    val createdAt = datetime("created_at")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(id)
}

object HierarchyTasksTable : Table("hierarchy_tasks") {
    val id = varchar("id", 64)
    val orderId = varchar("order_id", 64)
    val parentId = varchar("parent_id", 64).nullable()
    val title = varchar("title", 256)
    val description = text("description")
    val execPerms = text("exec_perms")
    val revision = long("revision").default(0)
    val status = varchar("status", 32)
    val createdAt = datetime("created_at")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(id)
}

object HierarchyTaskRunsTable : Table("hierarchy_task_runs") {
    val id = varchar("id", 64)
    val taskId = varchar("task_id", 64)
    val status = varchar("status", 32)
    val createdAt = datetime("created_at")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(id)
}

object HierarchyArtifactsTable : Table("hierarchy_artifacts") {
    val id = varchar("id", 64)
    val taskRunId = varchar("task_run_id", 64)
    val name = varchar("name", 256)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

object HierarchyMessagesTable : Table("hierarchy_messages") {
    val id = varchar("id", 64)
    val senderKind = varchar("sender_kind", 16)
    val senderId = varchar("sender_id", 64)
    val recipientKind = varchar("recipient_kind", 16)
    val recipientId = varchar("recipient_id", 64)
    val type = varchar("type", 32)
    val content = text("content")
    val conversationId = varchar("conversation_id", 64)
    val replyToId = varchar("reply_to_id", 64).nullable()
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

object HierarchyModificationRequestsTable : Table("hierarchy_modification_requests") {
    val id = varchar("id", 64)
    val targetKind = varchar("target_kind", 16)
    val targetId = varchar("target_id", 64)
    val requesterKind = varchar("requester_kind", 16)
    val requesterId = varchar("requester_id", 64)
    val approverKind = varchar("approver_kind", 16)
    val approverId = varchar("approver_id", 64)
    val expectedRevision = long("expected_revision")
    val modificationKind = varchar("modification_kind", 32)
    val targetPath = text("target_path")
    val newValue = text("new_value")
    val reason = text("reason")
    val status = varchar("status", 32)
    val createdAt = datetime("created_at")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(id)
}

/**
 * Assignment records (§7.6: 権限の割り当て元を記録する). Written when a Bind assignment
 * is granted; revocation of the source is enforced by the PermissionManager (post-MVP).
 */
object HierarchyPermissionBindingsTable : Table("hierarchy_permission_bindings") {
    val id = long("id").autoIncrement()
    val granterKind = varchar("granter_kind", 16)
    val granterId = varchar("granter_id", 64)
    val targetKind = varchar("target_kind", 16)
    val targetId = varchar("target_id", 64)
    val assignment = varchar("assignment", 64)
    val execPerms = text("exec_perms")
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

/** Order-to-order dependencies, separate from the parent-child hierarchy (V69, §5.1). */
object HierarchyOrderDependenciesTable : Table("hierarchy_order_dependencies") {
    val orderId = varchar("order_id", 64)
    val dependsOnId = varchar("depends_on_id", 64)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(orderId, dependsOnId)
}

/** Task-to-task dependencies, separate from the parent-child hierarchy (V69, §5.1). */
object HierarchyTaskDependenciesTable : Table("hierarchy_task_dependencies") {
    val taskId = varchar("task_id", 64)
    val dependsOnId = varchar("depends_on_id", 64)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(taskId, dependsOnId)
}

/** Async delivery state of a message (V69, §6.3). One row per sent message. */
object HierarchyMessageDeliveriesTable : Table("hierarchy_message_deliveries") {
    val messageId = varchar("message_id", 64)
    val recipientKind = varchar("recipient_kind", 16)
    val recipientId = varchar("recipient_id", 64)
    val status = varchar("status", 32)
    val createdAt = datetime("created_at")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(messageId)
}

/** Decision history of a modification request (V69, §8). Appended on decide and apply. */
object HierarchyModificationRevisionsTable : Table("hierarchy_modification_revisions") {
    val requestId = varchar("request_id", 64)
    val seq = long("seq")
    val fromStatus = varchar("from_status", 32)
    val toStatus = varchar("to_status", 32)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(requestId, seq)
}
