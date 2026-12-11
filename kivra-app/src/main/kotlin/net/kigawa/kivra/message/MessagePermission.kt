package net.kigawa.kivra.message

import net.kigawa.kivra.core.hierarchy.EntityRef

/** Parent/child lookups needed to decide whether a [Message] may be sent. Implementations supply the data; the permission check does no I/O. */
interface MessageHierarchy {
    /** The Activity that [order] belongs to, or null if unknown. */
    fun activityOf(order: EntityRef.Order): EntityRef.Activity?

    /** The Order that [task] directly belongs to, or null if none. */
    fun parentOrderOf(task: EntityRef.Task): EntityRef.Order?

    /** The Task that [task] is a direct child of, or null if none. */
    fun parentTaskOf(task: EntityRef.Task): EntityRef.Task?
}

/** Returns whether [sender] may send a [net.kigawa.kivra.core.hierarchy.Message] to [recipient], following the send-permission table (基本設計§6.2). Plain logic: no I/O. */
fun canSend(sender: EntityRef, recipient: EntityRef, hierarchy: MessageHierarchy): Boolean =
    when (sender) {
        is EntityRef.Activity -> when (recipient) {
            is EntityRef.Activity -> true
            is EntityRef.Order -> hierarchy.activityOf(recipient) == sender
            is EntityRef.Task -> false
        }
        is EntityRef.Order -> when (recipient) {
            is EntityRef.Activity -> hierarchy.activityOf(sender) == recipient
            is EntityRef.Order -> hierarchy.activityOf(sender)?.let { it == hierarchy.activityOf(recipient) } ?: false
            is EntityRef.Task -> hierarchy.parentOrderOf(recipient) == sender
        }
        is EntityRef.Task -> when (recipient) {
            is EntityRef.Activity -> false
            is EntityRef.Order -> hierarchy.parentOrderOf(sender) == recipient
            is EntityRef.Task ->
                hierarchy.parentTaskOf(sender) == recipient || hierarchy.parentTaskOf(recipient) == sender
        }
    }
