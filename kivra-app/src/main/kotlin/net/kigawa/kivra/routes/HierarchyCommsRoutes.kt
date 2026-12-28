package net.kigawa.kivra.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.hierarchy.ActivityStore
import net.kigawa.kivra.core.hierarchy.ConversationId
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Message
import net.kigawa.kivra.core.hierarchy.MessageId
import net.kigawa.kivra.core.hierarchy.MessageService
import net.kigawa.kivra.core.hierarchy.MessageType
import net.kigawa.kivra.core.hierarchy.Modification
import net.kigawa.kivra.core.hierarchy.ModificationApplier
import net.kigawa.kivra.core.hierarchy.ModificationKind
import net.kigawa.kivra.core.hierarchy.ModificationManager
import net.kigawa.kivra.core.hierarchy.ModificationRequestId
import net.kigawa.kivra.core.hierarchy.OperationController
import net.kigawa.kivra.core.hierarchy.OrderStore
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.TaskStore
import net.kigawa.kivra.core.hierarchy.parseEntityRef
import net.kigawa.kivra.hierarchy.HierarchyReactiveTrigger
import net.kigawa.kivra.core.hierarchy.resolveRequestApprover

/**
 * Hierarchy の通信・改変 API (基本設計仕様 §6 §8)。
 *
 * Task API と同じ条件 (KIVRA_AUTH_MODE 設定時) で登録する。読み取りは READ、
 * 送信・申請・決定・適用は ORDER_MANAGE。Message の送信可否 (§6.2) と改変の
 * 承認者 (§8.3) はサーバ側で親子・所属関係から解決する。要求者は対象自身
 * (自己改変) とする。適用は承認済み・Revision 一致の UPDATE・DELETE・CREATE_CHILD
 * ([ModificationApplier] の閉じたパス集合と親種別ごとの子定義スキーマ)。
 */
@Serializable
data class EntityRefJson(val kind: String, val id: String)

@Serializable
data class SendMessageRequest(
    val sender: EntityRefJson,
    val recipient: EntityRefJson,
    val type: String,
    val content: String,
    val conversationId: String? = null,
    val replyToId: String? = null,
)

@Serializable
data class MessageJson(
    val id: String,
    val sender: EntityRefJson,
    val recipient: EntityRefJson,
    val type: String,
    val content: String,
    val conversationId: String,
    val replyToId: String? = null,
    val createdAt: String,
)

@Serializable
data class CreateModificationRequest(
    val targetKind: String,
    val targetId: String,
    val expectedRevision: Long,
    val modificationKind: String? = null,
    val targetPath: String? = null,
    val newValue: String? = null,
    val reason: String,
)

@Serializable
data class ModificationJson(
    val id: String,
    val target: EntityRefJson,
    val requester: EntityRefJson,
    val approver: EntityRefJson,
    val expectedRevision: Long,
    val status: String,
    val modificationKind: String = "UPDATE",
    val targetPath: String = "",
    val newValue: String = "",
    val reason: String = "",
)

@Serializable
data class DecideModificationRequest(val approverKind: String, val approverId: String, val approved: Boolean)

@Serializable
data class HierarchyModificationRevisionJson(val seq: Long, val fromStatus: String, val toStatus: String, val at: String)

@Serializable
data class HierarchyAckResponse(val id: String, val status: String)

@Serializable
data class ApplyModificationResponse(val id: String)

@Serializable
private data class HierarchyCommsError(val error: String)

internal fun Route.configureHierarchyCommsRoutes(
    activities: ActivityStore,
    orders: OrderStore,
    tasks: TaskStore,
    messages: MessageService,
    modifications: ModificationManager,
    applier: ModificationApplier,
    identity: TaskApiIdentity,
    guard: PermissionGuard = offPermissionGuard(),
    /** reactive Activity への到着 push。未配線 (既定) では送信のみ行う。 */
    controller: OperationController = OperationController(),
    operations: OperationContextService? = null,
) {
    val reactive = HierarchyReactiveTrigger(activities, controller)
    post("/api/hierarchy/messages") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_message_send")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val body = runCatching { call.receive<SendMessageRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid body"))
            return@post
        }
        val sender = parseEntityRef(body.sender.kind, body.sender.id)
        val recipient = parseEntityRef(body.recipient.kind, body.recipient.id)
        if (sender == null || recipient == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid entity"))
            return@post
        }
        if (!call.scopeAllows(operations, operation) { it.allowsEntity(sender) && it.allowsEntity(recipient) }) return@post
        val type = try {
            MessageType.valueOf(body.type)
        } catch (_: IllegalArgumentException) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid type"))
            return@post
        }
        val content = validatedText(body.content, HIERARCHY_TEXT_MAX)
        if (content == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid content"))
            return@post
        }
        val conversationId = body.conversationId?.let {
            if (!HIERARCHY_ID_SHAPE.matches(it)) {
                call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid conversation_id"))
                return@post
            }
            ConversationId(it)
        } ?: ConversationId(UUID.randomUUID().toString())
        val replyToId = body.replyToId?.let {
            if (!HIERARCHY_ID_SHAPE.matches(it)) {
                call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid reply_to_id"))
                return@post
            }
            MessageId(it)
        }
        val message = Message(
            id = MessageId(UUID.randomUUID().toString()),
            sender = sender,
            recipient = recipient,
            type = type,
            content = content,
            conversationId = conversationId,
            replyToId = replyToId,
            createdAt = Instant.now(),
        )
        when (val decision = messages.sendResolved(message, activities, orders, tasks, privileged = operation.mode == OperationMode.PRIVILEGED)) {
            is Decision.Allowed -> {
                reactive.onSent(message)
                call.respond(HttpStatusCode.Created, HierarchyCreateResponse(message.id.value))
            }
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyCommsError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/messages") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_message_list")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val recipientKind = call.request.queryParameters["recipientKind"]
        val recipientId = call.request.queryParameters["recipientId"]
        val conversationId = call.request.queryParameters["conversationId"]
        val rows = when {
            recipientKind != null || recipientId != null -> {
                val recipient = if (recipientKind != null && recipientId != null) parseEntityRef(recipientKind, recipientId) else null
                if (recipient == null) {
                    call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid recipient"))
                    return@get
                }
                messages.forRecipient(recipient)
            }
            conversationId != null -> {
                if (!HIERARCHY_ID_SHAPE.matches(conversationId)) {
                    call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid conversationId"))
                    return@get
                }
                messages.conversation(ConversationId(conversationId))
            }
            else -> {
                call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("recipient or conversationId is required"))
                return@get
            }
        }
        val scopedRows = call.operationScopeOrNull(operations, operation)?.let { s -> rows.filter { s.allowsMessageRead(it.sender, it.recipient) } } ?: rows
        call.respond(HttpStatusCode.OK, scopedRows.take(50).map { it.toJson() })
    }

    post("/api/hierarchy/messages/{id}/acknowledge") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_message_acknowledge")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid id"))
            return@post
        }
        val scopedMessage = messages.get(MessageId(id))
        if (!call.scopeAllows(operations, operation) { scopedMessage == null || it.allowsMessageRead(scopedMessage.sender, scopedMessage.recipient) }) return@post
        when (val decision = messages.acknowledge(MessageId(id))) {
            is Decision.Allowed -> {
                val status = messages.deliveryOf(MessageId(id))?.status?.name.orEmpty()
                call.respond(HttpStatusCode.OK, HierarchyAckResponse(id, status))
            }
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyCommsError(decision.reason.name.lowercase()))
        }
    }

    get("/api/hierarchy/messages/pending") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_message_pending")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val recipientKind = call.request.queryParameters["recipientKind"]
        val recipientId = call.request.queryParameters["recipientId"]
        val recipient = if (recipientKind != null && recipientId != null) parseEntityRef(recipientKind, recipientId) else null
        if (recipient == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid recipient"))
            return@get
        }
        if (!call.scopeAllows(operations, operation) { it.allowsEntity(recipient) }) return@get
        call.respond(HttpStatusCode.OK, messages.pendingFor(recipient).take(50).map { it.toJson() })
    }

    post("/api/hierarchy/messages/{id}/redeliver") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_message_redeliver")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid id"))
            return@post
        }
        val scopedMessage = messages.get(MessageId(id))
        if (!call.scopeAllows(operations, operation) { scopedMessage == null || it.allowsMessageRead(scopedMessage.sender, scopedMessage.recipient) }) return@post
        when (val decision = messages.redeliver(MessageId(id))) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, HierarchyAckResponse(id, "QUEUED"))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyCommsError(decision.reason.name.lowercase()))
        }
    }

    post("/api/hierarchy/modifications") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_modification_request")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val body = runCatching { call.receive<CreateModificationRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid body"))
            return@post
        }
        val target = parseEntityRef(body.targetKind, body.targetId)
        if (target == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid target"))
            return@post
        }
        if (!call.scopeAllows(operations, operation) { it.allowsEntity(target) }) return@post
        if (body.expectedRevision < 0) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid expected_revision"))
            return@post
        }
        val kind = body.modificationKind?.let {
            try {
                ModificationKind.valueOf(it)
            } catch (_: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid modification_kind"))
                return@post
            }
        } ?: ModificationKind.UPDATE
        val targetPath = body.targetPath?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.targetPath != null && targetPath == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid target_path"))
            return@post
        }
        val newValue = body.newValue?.let { validatedText(it, HIERARCHY_TEXT_MAX) }
        if (body.newValue != null && newValue == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid new_value"))
            return@post
        }
        val reason = validatedText(body.reason, HIERARCHY_TEXT_MAX)
        if (reason == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid reason"))
            return@post
        }
        val approver = resolveRequestApprover(target, activities, orders, tasks)
        if (approver == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("no approver for this target"))
            return@post
        }
        val request = modifications.request(
            target = target,
            requester = target,
            approver = approver,
            expectedRevision = body.expectedRevision,
            modification = Modification(kind, targetPath.orEmpty(), newValue.orEmpty()),
            reason = reason,
        )
        call.respond(HttpStatusCode.Created, request.toJson())
    }

    get("/api/hierarchy/modifications") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_modification_list")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val targetKind = call.request.queryParameters["targetKind"]
        val targetId = call.request.queryParameters["targetId"]
        if ((targetKind == null) != (targetId == null)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("targetKind and targetId are required together"))
            return@get
        }
        val rows = if (targetKind != null && targetId != null) {
            val target = parseEntityRef(targetKind, targetId)
            if (target == null) {
                call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid target"))
                return@get
            }
            modifications.byTarget(target)
        } else {
            modifications.all()
        }
        val scopedRows = call.operationScopeOrNull(operations, operation)?.let { s -> rows.filter { s.allowsEntity(it.target) } } ?: rows
        call.respond(HttpStatusCode.OK, scopedRows.map { it.toJson() })
    }

    get("/api/hierarchy/modifications/{id}") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_modification_get")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid id"))
            return@get
        }
        val scopedMod = modifications.get(ModificationRequestId(id))
        if (!call.scopeAllows(operations, operation) { scopedMod == null || it.allowsEntity(scopedMod.target) }) return@get
        val found = modifications.get(ModificationRequestId(id))
        if (found == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyCommsError("modification not found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, found.toJson())
    }

    get("/api/hierarchy/modifications/{id}/revisions") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@get
        }
        if (!guard.permits(principal, Permission.READ, "hierarchy_modification_revisions")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@get
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@get
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid id"))
            return@get
        }
        val scopedMod = modifications.get(ModificationRequestId(id))
        if (!call.scopeAllows(operations, operation) { scopedMod == null || it.allowsEntity(scopedMod.target) }) return@get
        if (modifications.get(ModificationRequestId(id)) == null) {
            call.respond(HttpStatusCode.NotFound, HierarchyCommsError("modification not found"))
            return@get
        }
        call.respond(
            HttpStatusCode.OK,
            modifications.historyOf(ModificationRequestId(id)).map {
                HierarchyModificationRevisionJson(it.seq, it.fromStatus.name, it.toStatus.name, it.at.toString())
            },
        )
    }

    post("/api/hierarchy/modifications/{id}/decide") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_modification_decide")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid id"))
            return@post
        }
        val scopedMod = modifications.get(ModificationRequestId(id))
        if (!call.scopeAllows(operations, operation) { scopedMod == null || it.allowsEntity(scopedMod.target) }) return@post
        val body = runCatching { call.receive<DecideModificationRequest>() }.getOrNull()
        if (body == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid body"))
            return@post
        }
        val approver = parseEntityRef(body.approverKind, body.approverId)
        if (approver == null) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid approver"))
            return@post
        }
        // 通常モードでは対象だけでなく承認者も選択中 User Activity の配下でなければならない。
        // これが無いと、選択中 User Activity 自身の改変を親 (範囲外) を名乗って承認できてしまう。
        // 特権モードだけが承認者一致・範囲を管理操作として上書きできる。
        if (operation.mode == OperationMode.NORMAL &&
            !call.scopeAllows(operations, operation) { it.allowsEntity(approver) }
        ) return@post
        when (val decision = modifications.decide(ModificationRequestId(id), approver, body.approved, privileged = operation.mode == OperationMode.PRIVILEGED)) {
            is Decision.Allowed -> {
                val updated = modifications.get(ModificationRequestId(id))!!
                call.respond(HttpStatusCode.OK, updated.toJson())
            }
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyCommsError(decision.reason.name.lowercase()))
        }
    }

    post("/api/hierarchy/modifications/{id}/apply") {
        val principal = identity.principal(call.request.headers)
        if (principal == null) {
            call.respond(HttpStatusCode.Unauthorized, HierarchyCommsError("unauthorized"))
            return@post
        }
        if (!guard.permits(principal, Permission.ORDER_MANAGE, "hierarchy_modification_apply")) {
            call.respond(HttpStatusCode.Forbidden, HierarchyCommsError("forbidden"))
            return@post
        }
        val operation = call.resolveOperation(principal, guard, operations) ?: return@post
        val id = call.pathParam("id").orEmpty()
        if (!HIERARCHY_ID_SHAPE.matches(id)) {
            call.respond(HttpStatusCode.BadRequest, HierarchyCommsError("invalid id"))
            return@post
        }
        val scopedMod = modifications.get(ModificationRequestId(id))
        if (!call.scopeAllows(operations, operation) { scopedMod == null || it.allowsEntity(scopedMod.target) }) return@post
        when (val decision = applier.apply(ModificationRequestId(id))) {
            is Decision.Allowed -> call.respond(HttpStatusCode.OK, ApplyModificationResponse(id))
            is Decision.Refused -> call.respond(decision.httpStatus(), HierarchyCommsError(decision.reason.name.lowercase()))
        }
    }
}

private fun Decision.Refused.httpStatus(): HttpStatusCode = when (reason) {
    Refusal.NOT_FOUND -> HttpStatusCode.NotFound
    Refusal.WRONG_STATUS, Refusal.REVISION_MISMATCH -> HttpStatusCode.Conflict
    Refusal.NOT_APPROVER -> HttpStatusCode.Forbidden
    else -> HttpStatusCode.BadRequest
}

private fun EntityRef.toJson() = when (this) {
    is EntityRef.Activity -> EntityRefJson("ACTIVITY", id.value)
    is EntityRef.Order -> EntityRefJson("ORDER", id.value)
    is EntityRef.Task -> EntityRefJson("TASK", id.value)
}

private fun Message.toJson() = MessageJson(
    id = id.value,
    sender = sender.toJson(),
    recipient = recipient.toJson(),
    type = type.name,
    content = content,
    conversationId = conversationId.value,
    replyToId = replyToId?.value,
    createdAt = createdAt.toString(),
)

private fun net.kigawa.kivra.core.hierarchy.ModificationRequest.toJson() = ModificationJson(
    id = id.value,
    target = target.toJson(),
    requester = requester.toJson(),
    approver = approver.toJson(),
    expectedRevision = expectedRevision,
    status = status.name,
    modificationKind = modification.kind.name,
    targetPath = modification.targetPath,
    newValue = modification.newValue,
    reason = reason,
)
