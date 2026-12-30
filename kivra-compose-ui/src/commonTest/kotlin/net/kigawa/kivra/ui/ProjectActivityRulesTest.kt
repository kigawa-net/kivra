package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiProjectActivity
import kotlin.test.Test
import kotlin.test.assertEquals

class ProjectActivityRulesTest {

    @Test
    fun anAutoMergeJudgementUsesItsOwnReasonLabels() {
        val event = ApiProjectActivity(
            runId = "01ARZ3NDEKTSV4RRFFQ69G5FAV",
            occurredAt = "2026-12-11T00:20:16Z",
            action = "AUTO_MERGE_JUDGED",
            result = "REFUSE",
            reasonCode = "NOT_AUTO_APPROVED",
        )
        assertEquals(
            "Run 01ARZ3NDEKTSV4RRFFQ69G5FAV  2026-12-11T00:20:16Z  自動マージの判定（自動承認のタスクでない（NOT_AUTO_APPROVED））  [対象外]",
            projectActivityText(event),
        )
    }

    @Test
    fun aStateTransitionKeepsTheTransitionReasonLabels() {
        val event = ApiProjectActivity(
            runId = "01ARZ3NDEKTSV4RRFFQ69G5FAV",
            occurredAt = "2026-12-11T00:20:16Z",
            action = "RUN_TRANSITION",
            result = "OK",
            toState = "FAILED",
            reasonCode = "CODING_CLI_NONZERO",
        )
        assertEquals(
            "Run 01ARZ3NDEKTSV4RRFFQ69G5FAV  2026-12-11T00:20:16Z  状態の変更 → FAILED（CLI が異常終了した（終了コードが 0 以外、または結果が失敗）（CODING_CLI_NONZERO））  [成功]",
            projectActivityText(event),
        )
    }
}
