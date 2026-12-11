package net.kigawa.kivra.core.hierarchy

/**
 * §8 の改変フローの純粋関数。main の `modification.ModificationFlow` を、このブランチの型付き
 * [ModificationRequest] で使えるように移したもの(ADR 0036 A-2c)。
 */

/** [target] の承認者: [parents] の親、無ければ [target] 自身(Root)。 */
fun approverFor(target: String, parents: Map<String, String?>): String = parents[target] ?: target

/**
 * [request] が APPROVED で、かつ [request] の expectedRevision が [currentRevision] と一致するとき、
 * status を APPLIED にした写しを返す。それ以外(REJECTED を含む)は null。
 */
fun applyIfRevisionMatches(request: ModificationRequest, currentRevision: Long): ModificationRequest? =
    if (request.status == ModificationStatus.APPROVED && request.expectedRevision == currentRevision) {
        request.copy(status = ModificationStatus.APPLIED)
    } else {
        null
    }
