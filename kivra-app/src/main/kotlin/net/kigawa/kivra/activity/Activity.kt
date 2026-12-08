package net.kigawa.kivra.activity

/** The kind of an [Activity]. */
enum class ActivityType { USER, AI, SYSTEM }

/** The operation an [Activity] performs. */
data class OperationDefinition(val name: String)

/** A unit of work. [parentId] is null for a root Activity. Plain data: no I/O. */
data class Activity(
    val id: String,
    val parentId: String?,
    val type: ActivityType,
    val name: String,
    val description: String,
    val operation: OperationDefinition?,
    val domainBindPerms: Set<String>,
    val scopedBindPerms: Set<String>,
    val revision: Long,
    val status: String,
)
