package net.kigawa.kivra.ui.screens

import kotlinx.coroutines.CancellationException
import net.kigawa.kivra.ui.UNASSIGNED_PROJECT_ID
import net.kigawa.kivra.ui.api.ApiClient
import net.kigawa.kivra.ui.api.ApiException
import net.kigawa.kivra.ui.api.ApiProjectBudget
import net.kigawa.kivra.ui.api.ApiRun
import net.kigawa.kivra.ui.attentionRunCountOf
import net.kigawa.kivra.ui.isUnassigned
import net.kigawa.kivra.ui.runningCountOf
import net.kigawa.kivra.ui.waitingMergeCountOf

/**
 * プロジェクトの要約(ホームとプロジェクト一覧に出す件数)。null は読めなかったこと(0 件とは区別して出す)。
 * Run の件数と予算はダッシュボード(`/api/projects/{id}/dashboard`)。
 * 旧 order / 承認の集計は P4c で退役した API を呼んでいたため削除した (docs/design/21 §4.1)。
 */
internal data class ProjectSummary(
    val running: Long?,
    val attention: Long?,
    val budget: ApiProjectBudget?,
    /** マージ待ち PR の件数(状態 PULL_REQUEST)。人がレビュー・マージするのを待っている。 */
    val waitingMerge: Long? = null,
    /** 未分類だけ: 読めた Run の数。0 のときは一覧で薄く出す。読めなければ null。 */
    val unassignedRows: Int? = null,
)

/**
 * 1 件のプロジェクトの要約。読めない項目だけ null にして、他は出す(一部の失敗で全体を落とさない)。
 * 未分類は、ダッシュボードが無いので一覧([ApiClient.getRunsIn])から数える。件数は読んだ範囲(最大 100 件)。
 */
internal suspend fun loadProjectSummary(projectId: String): ProjectSummary {
    if (isUnassigned(projectId)) return loadUnassignedSummary()
    val dashboard = try {
        loadProjectDashboard(projectId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    return ProjectSummary(
        running = dashboard?.let { runningCountOf(it.tasks.byState) },
        attention = dashboard?.let { attentionRunCountOf(it.tasks.byState) },
        budget = dashboard?.budget,
        waitingMerge = dashboard?.let { waitingMergeCountOf(it.tasks.byState) },
    )
}

/** 未分類の要約。Run は運用者なら全員分、そうでなければ自分の分(403 のとき)。 */
private suspend fun loadUnassignedSummary(): ProjectSummary {
    val runs: List<ApiRun>? = try {
        try {
            ApiClient.getRunsIn(UNASSIGNED_PROJECT_ID, "all")
        } catch (e: ApiException) {
            if (e.status == 403) ApiClient.getRunsIn(UNASSIGNED_PROJECT_ID, "mine") else throw e
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    val byState = runs?.groupingBy { it.state }?.eachCount()?.mapValues { it.value.toLong() }
    return ProjectSummary(
        running = byState?.let { runningCountOf(it) },
        attention = byState?.let { attentionRunCountOf(it) },
        budget = null,
        waitingMerge = byState?.let { waitingMergeCountOf(it) },
        unassignedRows = runs?.size,
    )
}
