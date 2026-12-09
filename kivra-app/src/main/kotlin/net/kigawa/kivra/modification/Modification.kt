package net.kigawa.kivra.modification

/**
 * A request to change [target]. [target], [requester] and [approver] are typed strings such as `"activity:1"`.
 * [expectedRevision] is the revision of [target] the request was made against. Plain data: no I/O.
 */
data class ModificationRequest(
    val id: String,
    val target: String,
    val requester: String,
    val approver: String,
    val expectedRevision: Long,
    val modification: String,
    val reason: String,
    val status: ModificationStatus,
)

enum class ModificationStatus { REQUESTED, APPROVED, REJECTED, APPLIED }
