package net.kigawa.kivra.message

/** A reference to the entity that sends or receives a [Message]. Plain data: no I/O. */
sealed interface EntityRef {
    val id: String

    data class Activity(override val id: String) : EntityRef

    data class Order(override val id: String) : EntityRef

    data class Task(override val id: String) : EntityRef
}
