package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiRunEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RunEventRulesTest {

    private var seq = 0L
    private fun event(
        action: String,
        result: String = "OK",
        occurredAt: String = "2026-12-01T00:00:00Z",
        reasonCode: String? = null,
    ): ApiRunEvent =
        ApiRunEvent(seq = seq++, occurredAt = occurredAt, action = action, result = result, reasonCode = reasonCode)

    @Test
    fun withoutAutoMergeJudgementsEveryEventIsKeptAsIs() {
        val events = listOf(event("RUN_CREATED"), event("RUN_TRANSITION"), event("RUN_PR_BOUND"))
        val timeline = runTimeline(events)
        assertEquals(3, timeline.size)
        assertEquals(events, timeline.map { assertIs<RunTimelineEntry.Event>(it).event })
    }

    @Test
    fun aSingleJudgementStaysASingleEvent() {
        val events = listOf(event("RUN_CREATED"), event("AUTO_MERGE_JUDGED", "REFUSE"), event("RUN_TRANSITION"))
        val timeline = runTimeline(events)
        assertEquals(3, timeline.size)
        assertEquals(events, timeline.map { assertIs<RunTimelineEntry.Event>(it).event })
    }

    @Test
    fun repeatedJudgementsCollapseIntoOneSummaryAtTheLastJudgement() {
        val events = listOf(
            event("RUN_CREATED", occurredAt = "2026-12-11T00:14:48Z"),
            event("AUTO_MERGE_JUDGED", "REFUSE", occurredAt = "2026-12-11T00:20:16Z"),
            event("PR_AI_REVIEW", "POSTED", occurredAt = "2026-12-11T00:23:21Z"),
            event("AUTO_MERGE_JUDGED", "REFUSE", occurredAt = "2026-12-11T01:58:13Z"),
            event("AUTO_MERGE_JUDGED", "HOLD", occurredAt = "2026-12-11T16:13:09Z"),
            event("AUTO_MERGE_JUDGED", "REFUSE", occurredAt = "2026-12-12T14:31:11Z"),
            event("RUN_TRANSITION", occurredAt = "2026-12-18T02:07:37Z"),
        )
        val timeline = runTimeline(events)
        assertEquals(4, timeline.size)
        assertIs<RunTimelineEntry.Event>(timeline[0])
        assertIs<RunTimelineEntry.Event>(timeline[1])
        assertEquals("PR_AI_REVIEW", (timeline[1] as RunTimelineEntry.Event).event.action)
        val summary = assertIs<RunTimelineEntry.AutoMergeJudgements>(timeline[2])
        assertEquals(4, summary.count)
        assertEquals("2026-12-11T00:20:16Z", summary.firstAt)
        assertEquals("2026-12-12T14:31:11Z", summary.lastAt)
        // 回数の多い順、同数は結果コードの順
        assertEquals(listOf("REFUSE" to 3, "HOLD" to 1), summary.results)
        assertEquals(emptyList(), summary.reasons)
        assertEquals("RUN_TRANSITION", (timeline[3] as RunTimelineEntry.Event).event.action)
    }

    @Test
    fun summaryWithTiedResultsIsStable() {
        val events = listOf(
            event("AUTO_MERGE_JUDGED", "HOLD"),
            event("AUTO_MERGE_JUDGED", "ELIGIBLE"),
        )
        val summary = assertIs<RunTimelineEntry.AutoMergeJudgements>(runTimeline(events).single())
        assertEquals(listOf("ELIGIBLE" to 1, "HOLD" to 1), summary.results)
        assertEquals(emptyList(), summary.reasons)
    }

    @Test
    fun summaryCountsJudgementReasonsByFrequencyAndSkipsBlankOnes() {
        val events = listOf(
            event("AUTO_MERGE_JUDGED", "REFUSE", reasonCode = "PR_NOT_OPEN"),
            event("AUTO_MERGE_JUDGED", "HOLD", reasonCode = "CHECK_PENDING"),
            event("AUTO_MERGE_JUDGED", "REFUSE", reasonCode = "PR_NOT_OPEN"),
            event("AUTO_MERGE_JUDGED", "ELIGIBLE"),
            event("AUTO_MERGE_JUDGED", "HOLD", reasonCode = "CHECK_PENDING"),
            event("AUTO_MERGE_JUDGED", "HOLD", reasonCode = "DAILY_LIMIT"),
        )
        val summary = assertIs<RunTimelineEntry.AutoMergeJudgements>(runTimeline(events).single())
        assertEquals(6, summary.count)
        // 回数の多い順、同数はコードの順。理由の無い判定は含まない。
        assertEquals(listOf("CHECK_PENDING" to 2, "PR_NOT_OPEN" to 2, "DAILY_LIMIT" to 1), summary.reasons)
    }

    @Test
    fun reasonBreakdownShowsTopThreeAndTheRest() {
        val reasons = listOf("CHECK_PENDING" to 61, "PR_NOT_OPEN" to 56, "NOT_AUTO_APPROVED" to 53, "DAILY_LIMIT" to 10)
        assertEquals("チェックの実行待ち 61 回・PR が開いていない 56 回・自動承認のタスクでない 53 回 ほか 1 種", autoMergeReasonsText(reasons))
        assertEquals("PR が開いていない 1 回", autoMergeReasonsText(listOf("PR_NOT_OPEN" to 1)))
        assertEquals("", autoMergeReasonsText(emptyList()))
    }

    @Test
    fun emptyEventsGiveAnEmptyTimeline() {
        assertEquals(emptyList(), runTimeline(emptyList()))
    }
}
