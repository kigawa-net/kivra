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
    /** P3: 活動予算への参照 (V73)。JSON 配列。null は空と同じ。 */
    val budgetIds = text("budget_ids").nullable()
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

/** V87: 認証ユーザー (owner key) と User Activity の対応。 */
object HierarchyUserActivityMembersTable : Table("hierarchy_user_activity_members") {
    val activityId = varchar("activity_id", 64)
    val ownerKey = varchar("owner_key", 255)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(activityId, ownerKey)
}

/** V87: 特権モードの短期付与 (token hash のみ)。 */
object OperationModeGrantsTable : Table("operation_mode_grants") {
    val tokenHash = char("token_hash", 64)
    val principalKey = varchar("principal_key", 255)
    val issuedAt = datetime("issued_at")
    val expiresAt = datetime("expires_at")
    val revokedAt = datetime("revoked_at").nullable()
    override val primaryKey = PrimaryKey(tokenHash)
}

/** V87: 操作コンテキスト・変更操作の追記専用監査記録。 */
object OperationAuditEventsTable : Table("operation_audit_events") {
    val id = long("id").autoIncrement()
    val occurredAt = datetime("occurred_at")
    val actorRef = char("actor_ref", 12)
    val operationMode = varchar("operation_mode", 16)
    val actingActivityId = varchar("acting_activity_id", 64).nullable()
    val action = varchar("action", 128)
    val target = varchar("target", 255).nullable()
    val result = varchar("result", 32)
    val detail = varchar("detail", 255).nullable()
    override val primaryKey = PrimaryKey(id)
}

/** P2: 現行 order と集約 cycle Task の対応 (V72)。追記のみで、行の付け替えはしない。 */
object HierarchyCycleTaskLinkTable : Table("hierarchy_cycle_task_links") {
    val currentOrderId = varchar("current_order_id", 64)
    val taskId = varchar("task_id", 64)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(currentOrderId)
}

/** P3: Activity ごとの予算設定 (V73)。 */
object HierarchyBudgetsTable : Table("hierarchy_budgets") {
    val id = varchar("id", 64)
    val activityId = varchar("activity_id", 64)
    val limitMinor = long("limit_minor")
    val currency = varchar("currency", 16)
    val period = varchar("period", 16)
    val policy = text("policy")
    val revision = long("revision").default(0)
    val createdAt = datetime("created_at")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(id)
}

/** P3: 予算期間・更新管理 (V73)。1予算に1行。 */
object HierarchyBudgetPeriodsTable : Table("hierarchy_budget_periods") {
    val budgetId = varchar("budget_id", 64)
    val periodStart = datetime("period_start").nullable()
    val periodEnd = datetime("period_end").nullable()
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(budgetId)
}

/** P3: 子 Activity への予算割り当て (V73)。 */
object HierarchyBudgetAllocationsTable : Table("hierarchy_budget_allocations") {
    val id = varchar("id", 64)
    val parentActivityId = varchar("parent_activity_id", 64)
    val childActivityId = varchar("child_activity_id", 64)
    val amountMinor = long("amount_minor")
    val currency = varchar("currency", 16)
    val period = varchar("period", 16)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

/** P3: 実行前の予算予約 (V73)。 */
object HierarchyBudgetReservationsTable : Table("hierarchy_budget_reservations") {
    val id = varchar("id", 64)
    val activityId = varchar("activity_id", 64)
    val executorKind = varchar("executor_kind", 16)
    val executorId = varchar("executor_id", 64)
    val estimatedMinor = long("estimated_minor")
    val currency = varchar("currency", 16)
    val expiresAt = datetime("expires_at")
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

/** P3: 実際のコスト記録 (V73)。追記のみ。 */
object HierarchyCostEntriesTable : Table("hierarchy_cost_entries") {
    val id = varchar("id", 64)
    val activityId = varchar("activity_id", 64)
    val executorKind = varchar("executor_kind", 16)
    val executorId = varchar("executor_id", 64)
    val costType = varchar("cost_type", 16)
    val amountMinor = long("amount_minor")
    val currency = varchar("currency", 16)
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(id)
}

/** P3: 追加予算の申請 (V73)。 */
object HierarchyBudgetRequestsTable : Table("hierarchy_budget_requests") {
    val id = varchar("id", 64)
    val activityId = varchar("activity_id", 64)
    val budgetId = varchar("budget_id", 64)
    val amountMinor = long("amount_minor")
    val currency = varchar("currency", 16)
    val reason = text("reason")
    val status = varchar("status", 16)
    val createdAt = datetime("created_at")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(id)
}

/** P3: 予算変更履歴 (V73)。追記のみ。 */
object HierarchyBudgetRevisionsTable : Table("hierarchy_budget_revisions") {
    val budgetId = varchar("budget_id", 64)
    val seq = long("seq")
    val summary = text("summary")
    val createdAt = datetime("created_at")
    override val primaryKey = PrimaryKey(budgetId, seq)
}
