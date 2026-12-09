package net.kigawa.kivra.core.hierarchy

import java.time.Instant

/**
 * 基本設計仕様 §6 Message。
 *
 * 管理権限と通信権限は独立 (§6 冒頭): 送信できることは改変できることを意味しない。
 * 配送可否は [Rules.canSendMessage] で検証する。Message 自体に改変・承認権限は無い (§6.3)。
 */
sealed interface EntityRef {
    data class Activity(val id: ActivityId) : EntityRef
    data class Order(val id: OrderId) : EntityRef
    data class Task(val id: TaskId) : EntityRef
}

/** 用途 (§6.3): 情報共有、質問、応答、作業依頼、提案、報告、通知。 */
enum class MessageType {
    INFO_SHARE, QUESTION, RESPONSE, REQUEST, PROPOSAL, REPORT, NOTIFY,
}

/** kind 文字列 ("ACTIVITY" / "ORDER" / "TASK") と id から参照を復元する。未知の kind・空 id は null。 */
fun parseEntityRef(kind: String, id: String): EntityRef? {
    if (id.isBlank()) return null
    return when (kind) {
        "ACTIVITY" -> EntityRef.Activity(ActivityId(id))
        "ORDER" -> EntityRef.Order(OrderId(id))
        "TASK" -> EntityRef.Task(TaskId(id))
        else -> null
    }
}

data class Message(
    val id: MessageId,
    val sender: EntityRef,
    val recipient: EntityRef,
    val type: MessageType,
    val content: String,
    val conversationId: ConversationId,
    val replyToId: MessageId?,
    val createdAt: Instant,
) {
    init { require(content.isNotBlank()) { "message content must not be blank" } }
}
