package net.kigawa.kivra.core.plan

import java.time.Instant
import net.kigawa.kivra.core.hierarchy.Refusal

/** Planner の作業メモの ID (docs/design/26-plan-context-memory.md)。 */
@JvmInline value class PlannerMemoryId(val value: String) {
    init { require(value.isNotBlank()) { "planner memory id must not be blank" } }
}

/**
 * Planner の作業メモ (Memory、docs/design/26-plan-context-memory.md、仕様 §6.2 Memory)。
 *
 * 計画中に Planner が残す覚え書き。追記専用で、編集・削除は無い (§7.2 履歴保持と同じ)。
 * 読めるのは Plan の可視範囲 (参加者)、書けるのはその Planner 自身の意思 (Planner と 1:1 の操作)。
 * 書ける状態は議論と同じ ([canDiscuss] と [canSpeakInDiscussion])、確定後は読み取りだけ。
 */
data class PlannerMemory(
    val id: PlannerMemoryId,
    val planId: PlanId,
    val plannerId: PlannerId,
    val content: String,
    val createdAt: Instant,
) {
    init {
        require(content.isNotBlank()) { "planner memory content must not be blank" }
        require(content.length <= MAX_PLANNER_MEMORY_LENGTH) {
            "planner memory content must be at most $MAX_PLANNER_MEMORY_LENGTH characters"
        }
    }
}

/** 作業メモ 1 件の上限。 */
const val MAX_PLANNER_MEMORY_LENGTH: Int = 2000

/** 作業メモの書き込みの結果。ID はサーバー側で採番するため、成功時だけ値を返す。 */
sealed interface PlanMemoryResult {
    data class Created(val memory: PlannerMemory) : PlanMemoryResult
    data class Refused(val reason: Refusal) : PlanMemoryResult
}

/**
 * Planner が計画を判断するための文脈 (Context、docs/design/26-plan-context-memory.md、仕様 §6.2 Context)。
 *
 * 永続化せず、読むたびに現在の状態から合成する読み取りビューである。
 * 含むもの: Plan の現在の状態、この Planner、参加者、Active Revision (Definition と rationale)、
 * 対象 Project (REPLAN のとき)、Plan の議論、この Planner の作業メモ。
 */
data class PlannerContext(
    val plan: Plan,
    val planner: Planner,
    val planners: List<Planner>,
    val activeRevision: PlanRevision?,
    val targetProject: Project?,
    val messages: List<PlanMessage>,
    val memories: List<PlannerMemory>,
)
