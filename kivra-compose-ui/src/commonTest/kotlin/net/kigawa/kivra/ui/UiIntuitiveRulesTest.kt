package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UiIntuitiveRulesTest {
    @Test
    fun hierarchyLabelsAreJapaneseAndKeepUnknownValues() {
        assertEquals("人", activityTypeDisplayLabel("USER"))
        assertEquals("AI", activityTypeDisplayLabel("AI"))
        assertEquals("システム", activityTypeDisplayLabel("SYSTEM"))
        assertEquals("X", activityTypeDisplayLabel("X"))
        assertEquals("有効", activityStatusLabel("ACTIVE"))
        assertEquals("未完了", hierarchyOrderStatusLabel("OPEN"))
        assertEquals("待機中", hierarchyTaskStatusLabel("PENDING"))
        assertEquals("失敗", hierarchyTaskStatusLabel("FAILED"))
        assertEquals("UNKNOWN", hierarchyTaskStatusLabel("UNKNOWN"))
        assertEquals("なし", operationKindLabel("noop"))
        assertEquals("メッセージ駆動", operationKindLabel("Reactive"))
        assertEquals("名前", modificationPathLabel("name"))
        assertEquals("成功で終了", hierarchyRunFinishActionLabel("SUCCEEDED"))
        assertEquals("停止を確認（取消）", hierarchyRunFinishActionLabel("CANCELLED"))
    }

    @Test
    fun planNextStepMatchesThePlanStatus() {
        assertEquals(
            "次にすること: 参加者 (Planner) を招待して計画を始めます。",
            planNextStepText("CREATED", plannerCount = 0, revisionCount = 0),
        )
        assertEquals(
            "次にすること: 計画案 (Revision) を提案します。",
            planNextStepText("PLANNING", plannerCount = 1, revisionCount = 0),
        )
        assertEquals(
            "確定済みです。「適用する」で Project を作成します。",
            planNextStepText("FINALIZED", plannerCount = 1, revisionCount = 1),
        )
        assertNull(planNextStepText("SOMETHING_NEW", null, null))
    }

    @Test
    fun timestampsAreShortenedAndOtherValuesAreKept() {
        assertEquals("2027-01-02 09:34 UTC", shortTimestamp("2027-01-02T09:34:33.513749Z"))
        assertEquals("unknown", shortTimestamp("unknown"))
    }

    @Test
    fun tabLabelsIncludeEntityNames() {
        assertEquals("Activity: Kivra 開発", tabLabelOf(Route.ActivityDetail("a1")) { "Kivra 開発" })
        assertEquals("Order: OIDC 対応", tabLabelOf(Route.HierarchyOrderDetail("a1", "o1")) { "OIDC 対応" })
        assertEquals("Task", tabLabelOf(Route.HierarchyTaskDetail("a1", "o1", "t1")))
        assertEquals("計画: 刷新計画", tabLabelOf(Route.PlanDetail("p1")) { "刷新計画" })
    }

    @Test
    fun permissionHintOnlyShowsWhenWriteIsUnavailable() {
        assertNull(writePermissionHint(true))
        assertEquals("表示のみ: 作成・変更には ORDER_MANAGE 権限が必要です。", writePermissionHint(false))
        assertEquals("「Order を作成」から作成できます。", emptyListHint(true, "Order を作成"))
        assertNull(emptyListHint(false, "Order を作成"))
    }
}
