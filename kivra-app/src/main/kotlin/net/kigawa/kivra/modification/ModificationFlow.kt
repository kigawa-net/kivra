package net.kigawa.kivra.modification

/**
 * Returns the approver for [target]: its parent in [parents] when one exists, otherwise [target] itself as the Root.
 * Plain function: no I/O.
 */
fun approverFor(target: String, parents: Map<String, String?>): String = parents[target] ?: target

/**
 * Returns a copy of [request] with status APPLIED when it is APPROVED and [request].expectedRevision equals
 * [currentRevision]. Returns null otherwise, including for REJECTED requests. Plain function: no I/O.
 */
fun applyIfRevisionMatches(request: ModificationRequest, currentRevision: Long): ModificationRequest? =
    if (request.status == ModificationStatus.APPROVED && request.expectedRevision == currentRevision) {
        request.copy(status = ModificationStatus.APPLIED)
    } else {
        null
    }
