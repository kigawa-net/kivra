package net.kigawa.kivra.message

import java.time.Instant

/** The kind of a [Message]. */
enum class MessageType { REQUEST, RESPONSE, NOTIFICATION }

/** A message exchanged between two [EntityRef]s. [replyToId] is null when the message is not a reply. Plain data: no I/O. */
data class Message(
    val id: String,
    val sender: EntityRef,
    val recipient: EntityRef,
    val type: MessageType,
    val content: String,
    val conversationId: String,
    val replyToId: String?,
    val createdAt: Instant,
)
