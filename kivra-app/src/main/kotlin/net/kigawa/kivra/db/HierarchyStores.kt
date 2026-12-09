package net.kigawa.kivra.db

import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityStore
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.Artifact
import net.kigawa.kivra.core.hierarchy.ArtifactId
import net.kigawa.kivra.core.hierarchy.ArtifactStore
import net.kigawa.kivra.core.hierarchy.BindAssignment
import net.kigawa.kivra.core.hierarchy.BindingId
import net.kigawa.kivra.core.hierarchy.BindingStore
import net.kigawa.kivra.core.hierarchy.ConversationId
import net.kigawa.kivra.core.hierarchy.DeliveryStatus
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.ExecPerm
import net.kigawa.kivra.core.hierarchy.Message
import net.kigawa.kivra.core.hierarchy.MessageDelivery
import net.kigawa.kivra.core.hierarchy.MessageDeliveryStore
import net.kigawa.kivra.core.hierarchy.MessageId
import net.kigawa.kivra.core.hierarchy.MessageStore
import net.kigawa.kivra.core.hierarchy.MessageType
import net.kigawa.kivra.core.hierarchy.Modification
import net.kigawa.kivra.core.hierarchy.ModificationKind
import net.kigawa.kivra.core.hierarchy.ModificationRequest
import net.kigawa.kivra.core.hierarchy.ModificationRequestId
import net.kigawa.kivra.core.hierarchy.ModificationRevision
import net.kigawa.kivra.core.hierarchy.ModificationRevisionStore
import net.kigawa.kivra.core.hierarchy.ModificationStatus
import net.kigawa.kivra.core.hierarchy.ModificationStore
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.Order
import net.kigawa.kivra.core.hierarchy.OrderDependency
import net.kigawa.kivra.core.hierarchy.OrderDependencyStore
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.OrderStatus
import net.kigawa.kivra.core.hierarchy.OrderStore
import net.kigawa.kivra.core.hierarchy.PermissionBinding
import net.kigawa.kivra.core.hierarchy.ResourceRef
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.hierarchy.Task
import net.kigawa.kivra.core.hierarchy.TaskDependency
import net.kigawa.kivra.core.hierarchy.TaskDependencyStore
import net.kigawa.kivra.core.hierarchy.TaskId
import net.kigawa.kivra.core.hierarchy.TaskRun
import net.kigawa.kivra.core.hierarchy.TaskRunId
import net.kigawa.kivra.core.hierarchy.TaskRunStatus
import net.kigawa.kivra.core.hierarchy.TaskRunStore
import net.kigawa.kivra.core.hierarchy.TaskStatus
import net.kigawa.kivra.core.hierarchy.TaskStore
import org.jetbrains.exposed.exceptions.ExposedSQLException
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/*
 * Durable hierarchy stores (V68). Each class implements the kivra-core Store contract
 * with the same semantics as the in-memory implementations: `put` is an upsert that
 * persists the row as given (revision handling stays in the Managers), reads return
 * null for missing rows. Writes use the app clock truncated to DATETIME(6) precision.
 */

@Serializable
private data class ExecPermJson(
    val resource: String,
    val actions: Set<String>,
    val constraints: Set<String> = emptySet(),
)

private val hierarchyJson = Json { ignoreUnknownKeys = true }

private fun ExecPerm.toJson() = ExecPermJson(resource.value, actions, constraints)
private fun ExecPermJson.toModel() = ExecPerm(ResourceRef(resource), actions, constraints)

private fun Set<DomainBindPerm>.toDomainJson(): String =
    hierarchyJson.encodeToString(map { it.permissions.map { p -> p.toJson() } })

private fun Set<ScopedBindPerm>.toScopedJson(): String =
    hierarchyJson.encodeToString(map { it.permissions.map { p -> p.toJson() } })

private fun domainBindsFromJson(raw: String): Set<DomainBindPerm> =
    hierarchyJson.decodeFromString<List<List<ExecPermJson>>>(raw)
        .map { DomainBindPerm(it.map { p -> p.toModel() }.toSet()) }.toSet()

private fun scopedBindsFromJson(raw: String): Set<ScopedBindPerm> =
    hierarchyJson.decodeFromString<List<List<ExecPermJson>>>(raw)
        .map { ScopedBindPerm(it.map { p -> p.toModel() }.toSet()) }.toSet()

private fun Set<ExecPerm>.toJson(): String =
    hierarchyJson.encodeToString(map { it.toJson() })

private fun execPermsFromJson(raw: String): Set<ExecPerm> =
    hierarchyJson.decodeFromString<List<ExecPermJson>>(raw).map { it.toModel() }.toSet()

private fun entityKind(ref: EntityRef): String = when (ref) {
    is EntityRef.Activity -> "ACTIVITY"
    is EntityRef.Order -> "ORDER"
    is EntityRef.Task -> "TASK"
}

private fun entityId(ref: EntityRef): String = when (ref) {
    is EntityRef.Activity -> ref.id.value
    is EntityRef.Order -> ref.id.value
    is EntityRef.Task -> ref.id.value
}

private fun entityRef(kind: String, id: String): EntityRef = when (kind) {
    "ACTIVITY" -> EntityRef.Activity(ActivityId(id))
    "ORDER" -> EntityRef.Order(OrderId(id))
    "TASK" -> EntityRef.Task(TaskId(id))
    else -> error("unknown entity kind: $kind")
}

private fun ResultRow.toActivity() = Activity(
    id = ActivityId(this[HierarchyActivitiesTable.id]),
    parentId = this[HierarchyActivitiesTable.parentId]?.let { ActivityId(it) },
    type = ActivityType.valueOf(this[HierarchyActivitiesTable.type]),
    name = this[HierarchyActivitiesTable.name],
    description = this[HierarchyActivitiesTable.description],
    operation = OperationDefinition(
        kind = this[HierarchyActivitiesTable.operationKind],
        config = hierarchyJson.decodeFromString(this[HierarchyActivitiesTable.operationConfig]),
    ),
    domainBindPerms = domainBindsFromJson(this[HierarchyActivitiesTable.domainBinds]),
    scopedBindPerms = scopedBindsFromJson(this[HierarchyActivitiesTable.scopedBinds]),
    revision = this[HierarchyActivitiesTable.revision],
    status = ActivityStatus.valueOf(this[HierarchyActivitiesTable.status]),
    projectId = this[HierarchyActivitiesTable.projectId],
)

private fun ResultRow.toOrder() = Order(
    id = OrderId(this[HierarchyOrdersTable.id]),
    activityId = ActivityId(this[HierarchyOrdersTable.activityId]),
    parentId = this[HierarchyOrdersTable.parentId]?.let { OrderId(it) },
    title = this[HierarchyOrdersTable.title],
    description = this[HierarchyOrdersTable.description],
    acceptanceCriteria = hierarchyJson.decodeFromString(this[HierarchyOrdersTable.acceptanceCriteria]),
    domainBindPerms = domainBindsFromJson(this[HierarchyOrdersTable.domainBinds]),
    scopedBindPerms = scopedBindsFromJson(this[HierarchyOrdersTable.scopedBinds]),
    revision = this[HierarchyOrdersTable.revision],
    status = OrderStatus.valueOf(this[HierarchyOrdersTable.status]),
)

private fun ResultRow.toTask() = Task(
    id = TaskId(this[HierarchyTasksTable.id]),
    orderId = OrderId(this[HierarchyTasksTable.orderId]),
    parentId = this[HierarchyTasksTable.parentId]?.let { TaskId(it) },
    title = this[HierarchyTasksTable.title],
    description = this[HierarchyTasksTable.description],
    execPerms = execPermsFromJson(this[HierarchyTasksTable.execPerms]),
    revision = this[HierarchyTasksTable.revision],
    status = TaskStatus.valueOf(this[HierarchyTasksTable.status]),
)

private fun ResultRow.toTaskRun() = TaskRun(
    id = TaskRunId(this[HierarchyTaskRunsTable.id]),
    taskId = TaskId(this[HierarchyTaskRunsTable.taskId]),
    status = TaskRunStatus.valueOf(this[HierarchyTaskRunsTable.status]),
    createdAt = this[HierarchyTaskRunsTable.createdAt].toInstant(ZoneOffset.UTC),
)

private fun ResultRow.toArtifact() = Artifact(
    id = ArtifactId(this[HierarchyArtifactsTable.id]),
    taskRunId = TaskRunId(this[HierarchyArtifactsTable.taskRunId]),
    name = this[HierarchyArtifactsTable.name],
    createdAt = this[HierarchyArtifactsTable.createdAt].toInstant(ZoneOffset.UTC),
)

private fun ResultRow.toMessage() = Message(
    id = MessageId(this[HierarchyMessagesTable.id]),
    sender = entityRef(this[HierarchyMessagesTable.senderKind], this[HierarchyMessagesTable.senderId]),
    recipient = entityRef(this[HierarchyMessagesTable.recipientKind], this[HierarchyMessagesTable.recipientId]),
    type = MessageType.valueOf(this[HierarchyMessagesTable.type]),
    content = this[HierarchyMessagesTable.content],
    conversationId = ConversationId(this[HierarchyMessagesTable.conversationId]),
    replyToId = this[HierarchyMessagesTable.replyToId]?.let { MessageId(it) },
    createdAt = this[HierarchyMessagesTable.createdAt].toInstant(ZoneOffset.UTC),
)

private fun ResultRow.toModificationRequest() = ModificationRequest(
    id = ModificationRequestId(this[HierarchyModificationRequestsTable.id]),
    target = entityRef(this[HierarchyModificationRequestsTable.targetKind], this[HierarchyModificationRequestsTable.targetId]),
    requester = entityRef(this[HierarchyModificationRequestsTable.requesterKind], this[HierarchyModificationRequestsTable.requesterId]),
    approver = entityRef(this[HierarchyModificationRequestsTable.approverKind], this[HierarchyModificationRequestsTable.approverId]),
    expectedRevision = this[HierarchyModificationRequestsTable.expectedRevision],
    modification = Modification(
        kind = ModificationKind.valueOf(this[HierarchyModificationRequestsTable.modificationKind]),
        targetPath = this[HierarchyModificationRequestsTable.targetPath],
        newValue = this[HierarchyModificationRequestsTable.newValue],
    ),
    reason = this[HierarchyModificationRequestsTable.reason],
    status = ModificationStatus.valueOf(this[HierarchyModificationRequestsTable.status]),
)

class DbActivityStore(private val database: Database, private val clock: Clock) : ActivityStore {
    override fun get(id: ActivityId): Activity? = transaction(database) {
        HierarchyActivitiesTable.selectAll().where { HierarchyActivitiesTable.id eq id.value }
            .firstOrNull()?.toActivity()
    }

    override fun findRoot(): Activity? = transaction(database) {
        HierarchyActivitiesTable.selectAll().where { HierarchyActivitiesTable.parentId.isNull() }
            .firstOrNull()?.toActivity()
    }

    override fun childrenOf(parentId: ActivityId): List<Activity> = transaction(database) {
        HierarchyActivitiesTable.selectAll().where { HierarchyActivitiesTable.parentId eq parentId.value }
            .map { it.toActivity() }
    }

    override fun all(): List<Activity> = transaction(database) {
        HierarchyActivitiesTable.selectAll().map { it.toActivity() }
    }

    override fun ofProject(projectId: String): List<Activity> = transaction(database) {
        HierarchyActivitiesTable.selectAll().where { HierarchyActivitiesTable.projectId eq projectId }
            .map { it.toActivity() }
    }

    override fun put(activity: Activity): Unit = transaction(database) {
        val now = utcNow(clock)
        val updated = HierarchyActivitiesTable.update({ HierarchyActivitiesTable.id eq activity.id.value }) {
            it[parentId] = activity.parentId?.value
            it[type] = activity.type.name
            it[name] = activity.name
            it[description] = activity.description
            it[operationKind] = activity.operation.kind
            it[operationConfig] = hierarchyJson.encodeToString(activity.operation.config)
            it[domainBinds] = activity.domainBindPerms.toDomainJson()
            it[scopedBinds] = activity.scopedBindPerms.toScopedJson()
            it[revision] = activity.revision
            it[status] = activity.status.name
            it[projectId] = activity.projectId
            it[updatedAt] = now
        }
        if (updated == 0) {
            HierarchyActivitiesTable.insert {
                it[id] = activity.id.value
                it[parentId] = activity.parentId?.value
                it[type] = activity.type.name
                it[name] = activity.name
                it[description] = activity.description
                it[operationKind] = activity.operation.kind
                it[operationConfig] = hierarchyJson.encodeToString(activity.operation.config)
                it[domainBinds] = activity.domainBindPerms.toDomainJson()
                it[scopedBinds] = activity.scopedBindPerms.toScopedJson()
                it[revision] = activity.revision
                it[status] = activity.status.name
                it[projectId] = activity.projectId
                it[createdAt] = now
                it[updatedAt] = now
            }
        }
    }

    override fun remove(id: ActivityId): Boolean = transaction(database) {
        HierarchyActivitiesTable.deleteWhere { HierarchyActivitiesTable.id eq id.value } > 0
    }
}

class DbOrderStore(private val database: Database, private val clock: Clock) : OrderStore {
    override fun get(id: OrderId): Order? = transaction(database) {
        HierarchyOrdersTable.selectAll().where { HierarchyOrdersTable.id eq id.value }
            .firstOrNull()?.toOrder()
    }

    override fun childrenOf(parentId: OrderId): List<Order> = transaction(database) {
        HierarchyOrdersTable.selectAll().where { HierarchyOrdersTable.parentId eq parentId.value }
            .map { it.toOrder() }
    }

    override fun ofActivity(activityId: ActivityId): List<Order> = transaction(database) {
        HierarchyOrdersTable.selectAll().where { HierarchyOrdersTable.activityId eq activityId.value }
            .map { it.toOrder() }
    }

    override fun all(): List<Order> = transaction(database) {
        HierarchyOrdersTable.selectAll().map { it.toOrder() }
    }

    override fun topLevelsOf(activityId: ActivityId): List<Order> = transaction(database) {
        HierarchyOrdersTable.selectAll()
            .where { (HierarchyOrdersTable.activityId eq activityId.value) and HierarchyOrdersTable.parentId.isNull() }
            .map { it.toOrder() }
    }

    override fun put(order: Order): Unit = transaction(database) {
        val now = utcNow(clock)
        val updated = HierarchyOrdersTable.update({ HierarchyOrdersTable.id eq order.id.value }) {
            it[activityId] = order.activityId.value
            it[parentId] = order.parentId?.value
            it[title] = order.title
            it[description] = order.description
            it[acceptanceCriteria] = hierarchyJson.encodeToString(order.acceptanceCriteria)
            it[domainBinds] = order.domainBindPerms.toDomainJson()
            it[scopedBinds] = order.scopedBindPerms.toScopedJson()
            it[revision] = order.revision
            it[status] = order.status.name
            it[updatedAt] = now
        }
        if (updated == 0) {
            HierarchyOrdersTable.insert {
                it[id] = order.id.value
                it[activityId] = order.activityId.value
                it[parentId] = order.parentId?.value
                it[title] = order.title
                it[description] = order.description
                it[acceptanceCriteria] = hierarchyJson.encodeToString(order.acceptanceCriteria)
                it[domainBinds] = order.domainBindPerms.toDomainJson()
                it[scopedBinds] = order.scopedBindPerms.toScopedJson()
                it[revision] = order.revision
                it[status] = order.status.name
                it[createdAt] = now
                it[updatedAt] = now
            }
        }
    }

    override fun remove(id: OrderId): Boolean = transaction(database) {
        HierarchyOrdersTable.deleteWhere { HierarchyOrdersTable.id eq id.value } > 0
    }
}

class DbTaskStore(private val database: Database, private val clock: Clock) : TaskStore {
    override fun get(id: TaskId): Task? = transaction(database) {
        HierarchyTasksTable.selectAll().where { HierarchyTasksTable.id eq id.value }
            .firstOrNull()?.toTask()
    }

    override fun childrenOf(parentId: TaskId): List<Task> = transaction(database) {
        HierarchyTasksTable.selectAll().where { HierarchyTasksTable.parentId eq parentId.value }
            .map { it.toTask() }
    }

    override fun ofOrder(orderId: OrderId): List<Task> = transaction(database) {
        HierarchyTasksTable.selectAll().where { HierarchyTasksTable.orderId eq orderId.value }
            .map { it.toTask() }
    }

    override fun all(): List<Task> = transaction(database) {
        HierarchyTasksTable.selectAll().map { it.toTask() }
    }

    override fun put(task: Task): Unit = transaction(database) {
        val now = utcNow(clock)
        val updated = HierarchyTasksTable.update({ HierarchyTasksTable.id eq task.id.value }) {
            it[orderId] = task.orderId.value
            it[parentId] = task.parentId?.value
            it[title] = task.title
            it[description] = task.description
            it[execPerms] = task.execPerms.toJson()
            it[revision] = task.revision
            it[status] = task.status.name
            it[updatedAt] = now
        }
        if (updated == 0) {
            HierarchyTasksTable.insert {
                it[id] = task.id.value
                it[orderId] = task.orderId.value
                it[parentId] = task.parentId?.value
                it[title] = task.title
                it[description] = task.description
                it[execPerms] = task.execPerms.toJson()
                it[revision] = task.revision
                it[status] = task.status.name
                it[createdAt] = now
                it[updatedAt] = now
            }
        }
    }

    override fun remove(id: TaskId): Boolean = transaction(database) {
        HierarchyTasksTable.deleteWhere { HierarchyTasksTable.id eq id.value } > 0
    }
}

class DbMessageStore(private val database: Database, private val clock: Clock) : MessageStore {
    override fun put(message: Message): Unit = transaction(database) {
        HierarchyMessagesTable.insert {
            it[id] = message.id.value
            it[senderKind] = entityKind(message.sender)
            it[senderId] = entityId(message.sender)
            it[recipientKind] = entityKind(message.recipient)
            it[recipientId] = entityId(message.recipient)
            it[type] = message.type.name
            it[content] = message.content
            it[conversationId] = message.conversationId.value
            it[replyToId] = message.replyToId?.value
            it[createdAt] = LocalDateTime.ofInstant(message.createdAt, ZoneOffset.UTC)
        }
    }

    override fun forRecipient(recipient: EntityRef): List<Message> = transaction(database) {
        HierarchyMessagesTable.selectAll()
            .where {
                (HierarchyMessagesTable.recipientKind eq entityKind(recipient)) and
                    (HierarchyMessagesTable.recipientId eq entityId(recipient))
            }
            .map { it.toMessage() }
    }

    override fun conversation(id: ConversationId): List<Message> = transaction(database) {
        HierarchyMessagesTable.selectAll().where { HierarchyMessagesTable.conversationId eq id.value }
            .map { it.toMessage() }
    }
}

class DbModificationStore(private val database: Database, private val clock: Clock) : ModificationStore {
    override fun get(id: ModificationRequestId): ModificationRequest? = transaction(database) {
        HierarchyModificationRequestsTable.selectAll()
            .where { HierarchyModificationRequestsTable.id eq id.value }
            .firstOrNull()?.toModificationRequest()
    }

    override fun byTarget(target: EntityRef): List<ModificationRequest> = transaction(database) {
        HierarchyModificationRequestsTable.selectAll()
            .where {
                (HierarchyModificationRequestsTable.targetKind eq entityKind(target)) and
                    (HierarchyModificationRequestsTable.targetId eq entityId(target))
            }
            .map { it.toModificationRequest() }
    }

    override fun all(): List<ModificationRequest> = transaction(database) {
        HierarchyModificationRequestsTable.selectAll().map { it.toModificationRequest() }
    }

    override fun put(request: ModificationRequest): Unit = transaction(database) {
        val now = utcNow(clock)
        val updated = HierarchyModificationRequestsTable.update({ HierarchyModificationRequestsTable.id eq request.id.value }) {
            it[status] = request.status.name
            it[updatedAt] = now
        }
        if (updated == 0) {
            HierarchyModificationRequestsTable.insert {
                it[id] = request.id.value
                it[targetKind] = entityKind(request.target)
                it[targetId] = entityId(request.target)
                it[requesterKind] = entityKind(request.requester)
                it[requesterId] = entityId(request.requester)
                it[approverKind] = entityKind(request.approver)
                it[approverId] = entityId(request.approver)
                it[expectedRevision] = request.expectedRevision
                it[modificationKind] = request.modification.kind.name
                it[targetPath] = request.modification.targetPath
                it[newValue] = request.modification.newValue
                it[reason] = request.reason
                it[status] = request.status.name
                it[createdAt] = now
                it[updatedAt] = now
            }
        }
    }
}

private fun ResultRow.toPermissionBinding() = PermissionBinding(
    id = BindingId(this[HierarchyPermissionBindingsTable.id]),
    granter = entityRef(this[HierarchyPermissionBindingsTable.granterKind], this[HierarchyPermissionBindingsTable.granterId]),
    target = entityRef(this[HierarchyPermissionBindingsTable.targetKind], this[HierarchyPermissionBindingsTable.targetId]),
    assignment = BindAssignment.valueOf(this[HierarchyPermissionBindingsTable.assignment]),
    perms = execPermsFromJson(this[HierarchyPermissionBindingsTable.execPerms]),
)

class DbBindingStore(private val database: Database, private val clock: Clock) : BindingStore {    override fun record(binding: PermissionBinding): PermissionBinding = transaction(database) {
        val id = HierarchyPermissionBindingsTable.insert {
            it[granterKind] = entityKind(binding.granter)
            it[granterId] = entityId(binding.granter)
            it[targetKind] = entityKind(binding.target)
            it[targetId] = entityId(binding.target)
            it[assignment] = binding.assignment.name
            it[execPerms] = binding.perms.toJson()
            it[createdAt] = utcNow(clock)
        } get HierarchyPermissionBindingsTable.id
        binding.copy(id = BindingId(id))
    }

    override fun remove(id: BindingId): Boolean = transaction(database) {
        HierarchyPermissionBindingsTable.deleteWhere { HierarchyPermissionBindingsTable.id eq id.value } > 0
    }

    override fun get(id: BindingId): PermissionBinding? = transaction(database) {
        HierarchyPermissionBindingsTable.selectAll()
            .where { HierarchyPermissionBindingsTable.id eq id.value }
            .firstOrNull()?.toPermissionBinding()
    }

    override fun byTarget(target: EntityRef): List<PermissionBinding> = transaction(database) {
        HierarchyPermissionBindingsTable.selectAll()
            .where {
                (HierarchyPermissionBindingsTable.targetKind eq entityKind(target)) and
                    (HierarchyPermissionBindingsTable.targetId eq entityId(target))
            }
            .map { it.toPermissionBinding() }
    }

    override fun grantedBy(granter: EntityRef): List<PermissionBinding> = transaction(database) {
        HierarchyPermissionBindingsTable.selectAll()
            .where {
                (HierarchyPermissionBindingsTable.granterKind eq entityKind(granter)) and
                    (HierarchyPermissionBindingsTable.granterId eq entityId(granter))
            }
            .map { it.toPermissionBinding() }
    }
}

class DbTaskRunStore(private val database: Database, private val clock: Clock) : TaskRunStore {
    override fun get(id: TaskRunId): TaskRun? = transaction(database) {
        HierarchyTaskRunsTable.selectAll().where { HierarchyTaskRunsTable.id eq id.value }
            .firstOrNull()?.toTaskRun()
    }

    override fun byTask(taskId: TaskId): List<TaskRun> = transaction(database) {
        HierarchyTaskRunsTable.selectAll().where { HierarchyTaskRunsTable.taskId eq taskId.value }
            .map { it.toTaskRun() }
    }

    override fun put(run: TaskRun): Unit = transaction(database) {
        val now = utcNow(clock)
        val updated = HierarchyTaskRunsTable.update({ HierarchyTaskRunsTable.id eq run.id.value }) {
            it[status] = run.status.name
            it[updatedAt] = now
        }
        if (updated == 0) {
            HierarchyTaskRunsTable.insert {
                it[id] = run.id.value
                it[taskId] = run.taskId.value
                it[status] = run.status.name
                it[createdAt] = LocalDateTime.ofInstant(run.createdAt, ZoneOffset.UTC)
                it[updatedAt] = now
            }
        }
    }
}

class DbArtifactStore(private val database: Database) : ArtifactStore {
    override fun get(id: ArtifactId): Artifact? = transaction(database) {
        HierarchyArtifactsTable.selectAll().where { HierarchyArtifactsTable.id eq id.value }
            .firstOrNull()?.toArtifact()
    }

    override fun byRun(taskRunId: TaskRunId): List<Artifact> = transaction(database) {
        HierarchyArtifactsTable.selectAll().where { HierarchyArtifactsTable.taskRunId eq taskRunId.value }
            .map { it.toArtifact() }
    }

    override fun put(artifact: Artifact): Unit = transaction(database) {
        val updated = HierarchyArtifactsTable.update({ HierarchyArtifactsTable.id eq artifact.id.value }) {
            it[name] = artifact.name
        }
        if (updated == 0) {
            HierarchyArtifactsTable.insert {
                it[id] = artifact.id.value
                it[taskRunId] = artifact.taskRunId.value
                it[name] = artifact.name
                it[createdAt] = LocalDateTime.ofInstant(artifact.createdAt, ZoneOffset.UTC)
            }
        }
    }
}

class DbOrderDependencyStore(private val database: Database, private val clock: Clock) : OrderDependencyStore {
    override fun add(dependency: OrderDependency): Boolean = transaction(database) {
        try {
            HierarchyOrderDependenciesTable.insert {
                it[orderId] = dependency.orderId.value
                it[dependsOnId] = dependency.dependsOnId.value
                it[createdAt] = utcNow(clock)
            }
            true
        } catch (e: ExposedSQLException) {
            if (e.isUniqueViolation()) false else throw e
        }
    }

    override fun remove(orderId: OrderId, dependsOnId: OrderId): Boolean = transaction(database) {
        HierarchyOrderDependenciesTable.deleteWhere {
            (HierarchyOrderDependenciesTable.orderId eq orderId.value) and
                (HierarchyOrderDependenciesTable.dependsOnId eq dependsOnId.value)
        } > 0
    }

    override fun dependenciesOf(orderId: OrderId): List<OrderId> = transaction(database) {
        HierarchyOrderDependenciesTable.selectAll()
            .where { HierarchyOrderDependenciesTable.orderId eq orderId.value }
            .map { OrderId(it[HierarchyOrderDependenciesTable.dependsOnId]) }
    }

    override fun dependentsOf(orderId: OrderId): List<OrderId> = transaction(database) {
        HierarchyOrderDependenciesTable.selectAll()
            .where { HierarchyOrderDependenciesTable.dependsOnId eq orderId.value }
            .map { OrderId(it[HierarchyOrderDependenciesTable.orderId]) }
    }
}

class DbTaskDependencyStore(private val database: Database, private val clock: Clock) : TaskDependencyStore {
    override fun add(dependency: TaskDependency): Boolean = transaction(database) {
        try {
            HierarchyTaskDependenciesTable.insert {
                it[taskId] = dependency.taskId.value
                it[dependsOnId] = dependency.dependsOnId.value
                it[createdAt] = utcNow(clock)
            }
            true
        } catch (e: ExposedSQLException) {
            if (e.isUniqueViolation()) false else throw e
        }
    }

    override fun remove(taskId: TaskId, dependsOnId: TaskId): Boolean = transaction(database) {
        HierarchyTaskDependenciesTable.deleteWhere {
            (HierarchyTaskDependenciesTable.taskId eq taskId.value) and
                (HierarchyTaskDependenciesTable.dependsOnId eq dependsOnId.value)
        } > 0
    }

    override fun dependenciesOf(taskId: TaskId): List<TaskId> = transaction(database) {
        HierarchyTaskDependenciesTable.selectAll()
            .where { HierarchyTaskDependenciesTable.taskId eq taskId.value }
            .map { TaskId(it[HierarchyTaskDependenciesTable.dependsOnId]) }
    }

    override fun dependentsOf(taskId: TaskId): List<TaskId> = transaction(database) {
        HierarchyTaskDependenciesTable.selectAll()
            .where { HierarchyTaskDependenciesTable.dependsOnId eq taskId.value }
            .map { TaskId(it[HierarchyTaskDependenciesTable.taskId]) }
    }
}

class DbMessageDeliveryStore(private val database: Database, private val clock: Clock) : MessageDeliveryStore {
    override fun get(messageId: MessageId): MessageDelivery? = transaction(database) {
        HierarchyMessageDeliveriesTable.selectAll()
            .where { HierarchyMessageDeliveriesTable.messageId eq messageId.value }
            .firstOrNull()?.toMessageDelivery()
    }

    override fun byRecipient(recipient: EntityRef): List<MessageDelivery> = transaction(database) {
        HierarchyMessageDeliveriesTable.selectAll()
            .where {
                (HierarchyMessageDeliveriesTable.recipientKind eq entityKind(recipient)) and
                    (HierarchyMessageDeliveriesTable.recipientId eq entityId(recipient))
            }
            .map { it.toMessageDelivery() }
    }

    override fun put(delivery: MessageDelivery): Unit = transaction(database) {
        val now = utcNow(clock)
        val updated = HierarchyMessageDeliveriesTable.update({ HierarchyMessageDeliveriesTable.messageId eq delivery.messageId.value }) {
            it[recipientKind] = entityKind(delivery.recipient)
            it[recipientId] = entityId(delivery.recipient)
            it[status] = delivery.status.name
            it[updatedAt] = now
        }
        if (updated == 0) {
            HierarchyMessageDeliveriesTable.insert {
                it[messageId] = delivery.messageId.value
                it[recipientKind] = entityKind(delivery.recipient)
                it[recipientId] = entityId(delivery.recipient)
                it[status] = delivery.status.name
                it[createdAt] = now
                it[updatedAt] = now
            }
        }
    }

    private fun ResultRow.toMessageDelivery() = MessageDelivery(
        messageId = MessageId(this[HierarchyMessageDeliveriesTable.messageId]),
        recipient = entityRef(this[HierarchyMessageDeliveriesTable.recipientKind], this[HierarchyMessageDeliveriesTable.recipientId]),
        status = DeliveryStatus.valueOf(this[HierarchyMessageDeliveriesTable.status]),
        updatedAt = this[HierarchyMessageDeliveriesTable.updatedAt].toInstant(ZoneOffset.UTC),
    )
}

class DbModificationRevisionStore(private val database: Database, private val clock: Clock) : ModificationRevisionStore {
    override fun of(requestId: ModificationRequestId): List<ModificationRevision> = transaction(database) {
        HierarchyModificationRevisionsTable.selectAll()
            .where { HierarchyModificationRevisionsTable.requestId eq requestId.value }
            .orderBy(HierarchyModificationRevisionsTable.seq)
            .map {
                ModificationRevision(
                    requestId = ModificationRequestId(it[HierarchyModificationRevisionsTable.requestId]),
                    seq = it[HierarchyModificationRevisionsTable.seq],
                    fromStatus = ModificationStatus.valueOf(it[HierarchyModificationRevisionsTable.fromStatus]),
                    toStatus = ModificationStatus.valueOf(it[HierarchyModificationRevisionsTable.toStatus]),
                    at = it[HierarchyModificationRevisionsTable.createdAt].toInstant(ZoneOffset.UTC),
                )
            }
    }

    override fun append(
        requestId: ModificationRequestId,
        fromStatus: ModificationStatus,
        toStatus: ModificationStatus,
        at: Instant,
    ): ModificationRevision = transaction(database) {
        val seq = (HierarchyModificationRevisionsTable.selectAll()
            .where { HierarchyModificationRevisionsTable.requestId eq requestId.value }
            .maxOfOrNull { it[HierarchyModificationRevisionsTable.seq] } ?: -1) + 1
        HierarchyModificationRevisionsTable.insert {
            it[HierarchyModificationRevisionsTable.requestId] = requestId.value
            it[HierarchyModificationRevisionsTable.seq] = seq
            it[HierarchyModificationRevisionsTable.fromStatus] = fromStatus.name
            it[HierarchyModificationRevisionsTable.toStatus] = toStatus.name
            it[createdAt] = LocalDateTime.ofInstant(at, ZoneOffset.UTC)
        }
        ModificationRevision(requestId, seq, fromStatus, toStatus, at)
    }
}
