package net.kigawa.kivra.core.plan

import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.Money
import net.kigawa.kivra.core.hierarchy.Refusal
import net.kigawa.kivra.core.hierarchy.allowed
import net.kigawa.kivra.core.hierarchy.refused

/**
 * Plan で決定する Project の定義 (全体設計仕様 2026-12-15 §8 Project Definition)。
 *
 * 計画段階では実際の Project / Order / Task を生成しない。確定した [ProjectDefinition] は
 * [PlanRevision] に固定され、適用時に [ProjectRevision] として Project へ写される。
 * ここに置くのは値だけであり、認可・階層検証は [PlanManager] が行う。
 */
data class Requirement(val title: String, val detail: String = "")

/** 計画に参加する Activity の予定。実参加 (Planner) とは別に、実施体制として記録する。 */
data class ParticipantPlan(val activityId: ActivityId, val role: String? = null)

/** マイルストーン。日付は ISO-8601 の文字列として保持し、計画側では解釈しない。 */
data class Milestone(val name: String, val target: String? = null)

data class Risk(val description: String, val mitigation: String? = null)

data class ProjectDefinition(
    val name: String,
    val description: String = "",
    /** 生成・改変後の Project の親。null は Root Project。 */
    val parentProjectId: ProjectId? = null,
    /** Project の親 Activity (確定 UI 仕様: 計画案で親 Activity を指定する)。null は親 Activity なし。 */
    val parentActivityId: ActivityId? = null,
    val requirements: List<Requirement> = emptyList(),
    val architecture: String = "",
    val scope: String = "",
    val strategy: String = "",
    val participants: List<ParticipantPlan> = emptyList(),
    /** 必要予算の見積もり。実予算 (Budget) の確保は適用時に行うかは未確定 (§20)。 */
    val budget: Money? = null,
    val milestones: List<Milestone> = emptyList(),
    val completionCriteria: List<String> = emptyList(),
    val risks: List<Risk> = emptyList(),
) {
    init {
        require(name.isNotBlank()) { "project definition name must not be blank" }
        require(name.length <= MAX_PROJECT_NAME_LENGTH) {
            "project definition name must be at most $MAX_PROJECT_NAME_LENGTH characters"
        }
        require(description.length <= MAX_PROJECT_DESCRIPTION_LENGTH) {
            "project definition description must be at most $MAX_PROJECT_DESCRIPTION_LENGTH characters"
        }
    }
}

/** 既存 `projects.name` (VARCHAR(128)) に合わせる。 */
const val MAX_PROJECT_NAME_LENGTH: Int = 128

/** 既存 `projects.description` (VARCHAR(512)) に合わせる。 */
const val MAX_PROJECT_DESCRIPTION_LENGTH: Int = 512

/**
 * 提案された定義の検証 (§19 Finalization の一部)。空の要素や長すぎる名前を拒否する。
 * 階層 (親の存在・循環) は Project を読める [PlanManager] が別途検証する。
 */
fun validateProjectDefinition(definition: ProjectDefinition): Decision {
    if (definition.name.isBlank()) return refused(Refusal.INVALID_MODIFICATION)
    if (definition.name.length > MAX_PROJECT_NAME_LENGTH) return refused(Refusal.INVALID_MODIFICATION)
    if (definition.description.length > MAX_PROJECT_DESCRIPTION_LENGTH) return refused(Refusal.INVALID_MODIFICATION)
    if (definition.requirements.any { it.title.isBlank() }) return refused(Refusal.INVALID_MODIFICATION)
    if (definition.milestones.any { it.name.isBlank() }) return refused(Refusal.INVALID_MODIFICATION)
    if (definition.completionCriteria.any { it.isBlank() }) return refused(Refusal.INVALID_MODIFICATION)
    if (definition.risks.any { it.description.isBlank() }) return refused(Refusal.INVALID_MODIFICATION)
    return allowed()
}
