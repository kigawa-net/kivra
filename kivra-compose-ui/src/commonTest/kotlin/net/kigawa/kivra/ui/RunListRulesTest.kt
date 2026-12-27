package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiRun
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RunListRulesTest {

    private fun run(
        state: String,
        reasonCode: String? = null,
        createdAt: String = "2026-12-01T00:00:00Z",
        updatedAt: String = "2026-12-01T00:00:00Z",
    ): ApiRun = ApiRun(
        runId = "run-1",
        taskId = "task-1",
        title = "題名",
        state = state,
        mode = "SELF_DEV",
        executed = true,
        effect = "なし",
        reasonCode = reasonCode,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    @Test
    fun terminalStatesAreCompletedFailedCancelledOnly() {
        for (state in listOf("COMPLETED", "FAILED", "CANCELLED")) {
            assertTrue(runIsTerminal(state), state)
        }
        for (state in listOf("DEVELOPING", "PATCH_READY", "PULL_REQUEST", "UNKNOWN", "CREATED", "")) {
            assertFalse(runIsTerminal(state), state)
        }
    }

    @Test
    fun durationFormatsSecondsMinutesHoursDays() {
        val from = parseInstantMillis("2026-12-01T00:00:00Z")!!
        assertEquals("", durationText(from, from))
        assertEquals("", durationText(from, from - 1))
        assertEquals("45秒", durationText(from, from + 45_000))
        assertEquals("23分", durationText(from, from + 23 * 60_000))
        assertEquals("8時間3分", durationText(from, from + 8 * 3_600_000 + 3 * 60_000))
        assertEquals("8時間", durationText(from, from + 8 * 3_600_000))
        assertEquals("3日5時間", durationText(from, from + 3 * 86_400_000 + 5 * 3_600_000))
        assertEquals("1日", durationText(from, from + 86_400_000))
    }

    @Test
    fun activeRunShowsElapsedTimeFromNow() {
        val created = "2026-12-01T00:00:00Z"
        val now = parseInstantMillis(created)!! + 8 * 3_600_000
        assertEquals("経過時間: 8時間", runDurationText("DEVELOPING", created, null, now))
        // UNKNOWN は終端ではないので、解放待ちの占有時間も経過時間で出す
        assertEquals(
            "経過時間: 23分",
            runDurationText("UNKNOWN", created, null, parseInstantMillis(created)!! + 23 * 60_000),
        )
        // 時計のずれで未来の作成時刻のときは出さない
        assertEquals("", runDurationText("DEVELOPING", created, null, parseInstantMillis(created)!! - 1))
    }

    @Test
    fun terminalRunShowsDurationBetweenCreatedAndUpdated() {
        val created = "2026-12-01T00:00:00Z"
        val updated = "2026-12-01T08:03:00Z"
        assertEquals("所要時間: 8時間3分", runDurationText("COMPLETED", created, updated, 0))
        assertEquals("所要時間: 8時間3分", runDurationText("FAILED", created, updated, 0))
        assertEquals("所要時間: 8時間3分", runDurationText("CANCELLED", created, updated, 0))
    }

    @Test
    fun unreadableTimesHideTheDurationRow() {
        assertEquals("", runDurationText("COMPLETED", null, "2026-12-01T08:00:00Z", 0))
        assertEquals("", runDurationText("COMPLETED", "not-a-time", "2026-12-01T08:00:00Z", 0))
        assertEquals("", runDurationText("DEVELOPING", null, null, 123))
        // 終端なのに更新が作成以前(データ不備)のときも出さない
        assertEquals(
            "",
            runDurationText("FAILED", "2026-12-02T00:00:00Z", "2026-12-01T00:00:00Z", 0),
        )
    }

    @Test
    fun filtersSplitActiveWaitingMergeEndedNotOkAndCompleted() {
        assertTrue(runMatchesFilter("DEVELOPING", RunListFilter.ACTIVE))
        assertTrue(runMatchesFilter("UNKNOWN", RunListFilter.ACTIVE))
        assertTrue(runMatchesFilter("NEW_STATE", RunListFilter.ACTIVE))
        assertTrue(runMatchesFilter("PULL_REQUEST", RunListFilter.ACTIVE))
        assertTrue(runMatchesFilter("PULL_REQUEST", RunListFilter.WAITING_MERGE))
        assertFalse(runMatchesFilter("DEVELOPING", RunListFilter.WAITING_MERGE))
        assertFalse(runMatchesFilter("FAILED", RunListFilter.WAITING_MERGE))
        assertTrue(runMatchesFilter("FAILED", RunListFilter.ENDED_NOT_OK))
        assertTrue(runMatchesFilter("CANCELLED", RunListFilter.ENDED_NOT_OK))
        assertTrue(runMatchesFilter("COMPLETED", RunListFilter.COMPLETED_ONLY))
        for (state in listOf("CREATED", "DEVELOPING", "UNKNOWN", "PULL_REQUEST", "FAILED", "CANCELLED", "COMPLETED", "")) {
            assertTrue(runMatchesFilter(state, RunListFilter.ALL), state)
        }
        assertFalse(runMatchesFilter("DEVELOPING", RunListFilter.ENDED_NOT_OK))
        assertFalse(runMatchesFilter("FAILED", RunListFilter.ACTIVE))
    }

    @Test
    fun filterCountsCoverEveryFilter() {
        val runs = listOf(
            run("COMPLETED"),
            run("FAILED"),
            run("FAILED"),
            run("CANCELLED"),
            run("DEVELOPING"),
            run("PULL_REQUEST"),
            run("UNKNOWN"),
        )
        val counts = runFilterCounts(runs)
        assertEquals(RunListFilter.entries.size, counts.size)
        assertEquals(7, counts[RunListFilter.ALL])
        assertEquals(3, counts[RunListFilter.ACTIVE])
        assertEquals(1, counts[RunListFilter.WAITING_MERGE])
        assertEquals(3, counts[RunListFilter.ENDED_NOT_OK])
        assertEquals(1, counts[RunListFilter.COMPLETED_ONLY])
        val empty = runFilterCounts(emptyList())
        for (filter in RunListFilter.entries) {
            assertEquals(0, empty[filter], "$filter は空の一覧で 0")
        }
    }

    @Test
    fun waitNoticeFiresOnlyForPullRequestWaiting24HoursOrMore() {
        val created = "2026-12-01T00:00:00Z"
        val createdMs = parseInstantMillis(created)!!
        val horizon = createdMs + PULL_REQUEST_STALE_MS
        assertEquals("", runWaitNotice("PULL_REQUEST", created, horizon - 1))
        assertEquals("24 時間以上、レビュー・マージ待ちです", runWaitNotice("PULL_REQUEST", created, horizon))
        // 他の状態では出さない(完了まで長い Run でも)
        assertEquals("", runWaitNotice("COMPLETED", created, horizon + 100 * 3_600_000L))
        // 時刻が読めないときは出さない
        assertEquals("", runWaitNotice("PULL_REQUEST", null, horizon))
        assertEquals("", runWaitNotice("PULL_REQUEST", "bad", horizon))
    }

    @Test
    fun waitNoticeFiresForDeveloping15MinutesOrMoreOnly() {
        val created = "2026-12-01T00:00:00Z"
        val createdMs = parseInstantMillis(created)!!
        val horizon = createdMs + DEVELOPING_STALE_MS
        assertEquals("", runWaitNotice("DEVELOPING", created, horizon - 1))
        assertEquals("15 分以上、実装が終わりません（通常は 2 分程度）", runWaitNotice("DEVELOPING", created, horizon))
        // 成功時の平均は 2 分なので 5 分では出さない
        assertEquals("", runWaitNotice("DEVELOPING", created, createdMs + 5 * 60_000L))
        // DEVELOPING 以外では出さない(PR 待ちは 24 時間のしきい値のまま: 16 分では出さない)
        assertEquals("", runWaitNotice("PULL_REQUEST", created, createdMs + 16 * 60_000L))
        assertEquals("", runWaitNotice("PATCH_READY", created, horizon + 3_600_000L))
    }

    @Test
    fun waitingMergeIsSortedOldestFirstAndOtherFiltersKeepOrder() {
        val newer = run("PULL_REQUEST", createdAt = "2026-12-03T00:00:00Z")
        val oldest = run("PULL_REQUEST", createdAt = "2026-12-01T00:00:00Z")
        val bad = run("PULL_REQUEST", createdAt = "not-a-time")
        val middle = run("PULL_REQUEST", createdAt = "2026-12-02T00:00:00Z")
        val input = listOf(newer, oldest, bad, middle)
        assertEquals(
            listOf("2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z", "2026-12-03T00:00:00Z", "not-a-time"),
            sortedRunsForFilter(input, RunListFilter.WAITING_MERGE).map { it.createdAt },
        )
        // 他の絞り込みは元の順のまま
        assertEquals(input, sortedRunsForFilter(input, RunListFilter.ALL))
        assertEquals(input, sortedRunsForFilter(input, RunListFilter.ENDED_NOT_OK))
        val failedNew = run("FAILED", createdAt = "2026-12-05T00:00:00Z")
        val failedOld = run("FAILED", createdAt = "2026-12-01T00:00:00Z")
        assertEquals(
            listOf(failedNew, failedOld),
            sortedRunsForFilter(listOf(failedNew, failedOld), RunListFilter.ENDED_NOT_OK),
        )
    }

    @Test
    fun failureSummaryOrdersByCountAndKeepsTopThree() {
        val runs = listOf(
            run("FAILED", "CODING_CLI_NONZERO"),
            run("FAILED", "CODING_CLI_NONZERO"),
            run("FAILED", "CODING_CLI_NONZERO"),
            run("FAILED", "CODING_BAD_OUTPUT"),
            run("FAILED", "CODING_BAD_OUTPUT"),
            run("FAILED", "CODING_EMPTY_PATCH"),
            run("FAILED", "POLICY_REJECTED"),
            run("COMPLETED"),
            run("CANCELLED", "PR_ABANDONED"),
        )
        assertEquals(
            "失敗 7 件の理由: CLI が異常終了した 3、CLI の出力を読めなかった、または変更が拒否された 2、" +
                "変更がポリシーに通らなかった 1、ほか 1 種",
            failureReasonSummary(runs),
        )
    }

    @Test
    fun failureSummaryHandlesMissingReasonsAndEmptyLists() {
        assertNull(failureReasonSummary(emptyList()))
        assertNull(failureReasonSummary(listOf(run("COMPLETED"), run("CANCELLED", "PR_ABANDONED"))))
        assertEquals(
            "失敗 2 件の理由: 理由の記録なし 2",
            failureReasonSummary(listOf(run("FAILED"), run("FAILED", null))),
        )
    }

    @Test
    fun resubmitContentIsForFailedOrCancelledSelfDevRunsInAProjectOnly() {
        val failed = run("FAILED", createdAt = "2026-12-01T00:00:00Z").copy(
            mode = "SELF_DEV",
            projectId = "01M60ZK1HCMFPQNC4ZZNVZNVZ5",
            taskBody = "本文",
        )
        assertEquals(RunResubmit("題名", "本文"), runResubmitContent(failed))
        // CANCELLED(解放)も再投入できる。本文が無い Run は空の本文で再投入する。
        assertEquals(
            RunResubmit("題名", ""),
            runResubmitContent(failed.copy(state = "CANCELLED", taskBody = null)),
        )
        // 終端でも完了した Run は対象外
        assertNull(runResubmitContent(failed.copy(state = "COMPLETED")))
        // 実行中も対象外
        assertNull(runResubmitContent(failed.copy(state = "DEVELOPING")))
        assertNull(runResubmitContent(failed.copy(state = "UNKNOWN")))
        // シミュレーションは自己開発ではないので対象外
        assertNull(runResubmitContent(failed.copy(mode = "SIMULATED")))
        // プロジェクトが無い・未分類は投入先が無いので対象外
        assertNull(runResubmitContent(failed.copy(projectId = null)))
        assertNull(runResubmitContent(failed.copy(projectId = UNASSIGNED_PROJECT_ID)))
        // 空の題名は検査を通らない
        assertNull(runResubmitContent(failed.copy(title = "   ")))
    }

    @Test
    fun failureSummaryIsStableWhenCountsTie() {
        val runs = listOf(
            run("FAILED", "ZZZ_UNKNOWN"),
            run("FAILED", "AAA_UNKNOWN"),
        )
        assertEquals(
            "失敗 2 件の理由: AAA_UNKNOWN 1、ZZZ_UNKNOWN 1",
            failureReasonSummary(runs),
        )
    }
}
