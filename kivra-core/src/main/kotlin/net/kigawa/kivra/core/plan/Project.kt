package net.kigawa.kivra.core.plan

import java.time.Instant
import net.kigawa.kivra.core.hierarchy.ActivityId

/** Project の状態 (§14)。Replan は Project 自身の状態ではなく、関連する Plan の存在で表す。 */
enum class ProjectStatus { CREATED, ACTIVE, SUSPENDED, COMPLETED, CANCELLED, ARCHIVED }

/**
 * Plan の変更履歴 (§8, §15)。確定した [ProjectDefinition] を revision ごとに固定する。
 * 議論 (Message) で提案された内容は、この Revision になるまで正式な計画変更ではない。
 */
data class PlanRevision(
    val id: PlanRevisionId,
    val planId: PlanId,
    val revision: Long,
    val definition: ProjectDefinition,
    val rationale: String,
    val createdBy: PlannerId,
    val createdAt: Instant,
) {
    init {
        require(revision >= 1) { "plan revision must be >= 1" }
        require(rationale.length <= 4000) { "rationale must be at most 4000 characters" }
    }
}

/**
 * Project (§9, §15)。確定した Plan によって生成される計画の実現・管理単位である。
 *
 * Plan そのものが Project の親になることはない。親子は [parentId] のみで表す。
 * [currentRevisionId] が null なのは、Plan を経ずに作られた既存の `projects` 行である
 * (基準 Revision を持たない REPLAN として再計画でき、適用で Revision 1 が作られる。docs/design/28)。
 */
data class Project(
    val id: ProjectId,
    val parentId: ProjectId?,
    val currentRevisionId: ProjectRevisionId?,
    val status: ProjectStatus,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** Project の親 Activity (確定 UI 仕様)。null は親 Activity なし。 */
    val parentActivityId: ActivityId? = null,
)

/**
 * Project の変更履歴 (§10, §15)。Plan の確定 Revision と 1:1 で対応付け、
 * 同じ Plan Revision から Project Revision を二重に作らない (Idempotency)。
 */
data class ProjectRevision(
    val id: ProjectRevisionId,
    val projectId: ProjectId,
    val sourcePlanId: PlanId,
    val sourcePlanRevisionId: PlanRevisionId,
    val previousRevisionId: ProjectRevisionId?,
    val revision: Long,
    val definition: ProjectDefinition,
    val createdAt: Instant,
) {
    init {
        require(revision >= 1) { "project revision must be >= 1" }
        val first = revision == 1L
        require(first == (previousRevisionId == null)) {
            "previousRevisionId is set exactly when revision > 1"
        }
    }
}
