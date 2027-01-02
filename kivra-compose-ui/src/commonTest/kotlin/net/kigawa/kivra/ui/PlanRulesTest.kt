package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiPlan
import net.kigawa.kivra.ui.api.ApiPlanInvitation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** docs/design/21 §2.3 の状態ごとの出し分けが、サーバの遷移表 (PlanRules.kt) と対であること。 */
class PlanRulesTest {
    @Test
    fun actionsFollowTheServerTransitionTable() {
        // CREATED / INVITING: まだ Planner がいない。招待と終端だけ。
        assertEquals(listOf(PlanAction.INVITE, PlanAction.CANCEL, PlanAction.ARCHIVE), planActions("CREATED"))
        assertEquals(listOf(PlanAction.INVITE, PlanAction.CANCEL, PlanAction.ARCHIVE), planActions("INVITING"))
        // PLANNING: 提案の入口と評価へ。確定は出さない。
        assertEquals(
            listOf(PlanAction.INVITE, PlanAction.OPEN_REVIEW, PlanAction.SUSPEND, PlanAction.CANCEL, PlanAction.ARCHIVE),
            planActions("PLANNING"),
        )
        // REVIEWING: 確定の対象。招待もできる (§7.2)。
        assertEquals(
            listOf(
                PlanAction.INVITE, PlanAction.FINALIZE, PlanAction.BACK_TO_PLANNING,
                PlanAction.SUSPEND, PlanAction.CANCEL,
            ),
            planActions("REVIEWING"),
        )
        // SUSPENDED: どちらへ戻すかを選ぶ。招待・提案は出さない。
        assertEquals(
            listOf(PlanAction.BACK_TO_PLANNING, PlanAction.RESUME_REVIEWING, PlanAction.CANCEL, PlanAction.ARCHIVE),
            planActions("SUSPENDED"),
        )
        assertFalse(PlanAction.INVITE in planActions("SUSPENDED"))
        // FINALIZED 以降は適用だけ (内容は変わらない)。
        assertEquals(listOf(PlanAction.APPLY, PlanAction.ARCHIVE), planActions("FINALIZED"))
        assertEquals(emptyList(), planActions("APPLYING"))
        assertEquals(listOf(PlanAction.APPLY, PlanAction.CANCEL, PlanAction.ARCHIVE), planActions("APPLY_FAILED"))
        assertEquals(listOf(PlanAction.ARCHIVE), planActions("APPLIED"))
        assertEquals(listOf(PlanAction.ARCHIVE), planActions("CANCELLED"))
        assertEquals(emptyList(), planActions("ARCHIVED"))
        // 知らない状態は読み取りだけ (サーバが先に状態を増やした時も安全側)。
        assertEquals(emptyList(), planActions("SOMETHING_NEW"))
    }

    @Test
    fun invitationAndRevisionGatesMatchTheServer() {
        for (status in listOf("CREATED", "INVITING", "PLANNING", "REVIEWING")) {
            assertTrue(canInvitePlan(status), status)
        }
        for (status in listOf("SUSPENDED", "FINALIZED", "APPLYING", "APPLIED", "CANCELLED", "ARCHIVED")) {
            assertFalse(canInvitePlan(status), status)
        }
        assertTrue(canProposeRevision("PLANNING"))
        assertTrue(canProposeRevision("REVIEWING"))
        for (status in listOf("CREATED", "INVITING", "SUSPENDED", "FINALIZED", "APPLYING", "APPLIED", "ARCHIVED")) {
            assertFalse(canProposeRevision(status), status)
        }
    }

    @Test
    fun discussionGatesMatchTheServer() {
        // 議論は計画中のみ (SUSPENDED 中も)。確定以降は読み取りだけ (docs/design/22)。
        for (status in listOf("INVITING", "PLANNING", "REVIEWING", "SUSPENDED")) {
            assertTrue(canDiscuss(status), status)
        }
        for (status in listOf("CREATED", "FINALIZED", "APPLYING", "APPLIED", "APPLY_FAILED", "CANCELLED", "ARCHIVED")) {
            assertFalse(canDiscuss(status), status)
        }
        // SUSPENDED の Planner も発言はできるが、提案はできない。
        for (status in listOf("ACTIVE", "THINKING", "WAITING", "SUSPENDED")) {
            assertTrue(canSpeakInDiscussion(status), status)
        }
        for (status in listOf("LEFT", "REMOVED")) {
            assertFalse(canSpeakInDiscussion(status), status)
            assertFalse(canProposeRevision(status), status)
        }
    }

    @Test
    fun labelsCoverEveryKnownStatus() {
        val statuses = listOf(
            "CREATED", "INVITING", "PLANNING", "REVIEWING", "FINALIZED",
            "APPLYING", "APPLIED", "APPLY_FAILED", "SUSPENDED", "CANCELLED", "ARCHIVED",
        )
        for (status in statuses) {
            assertTrue(planStatusLabel(status) != status, "no label for $status")
        }
        // 不明な状態はそのまま出す (サーバが先に増やした状態の表示で壊さない)。
        assertEquals("NEW_STATUS", planStatusLabel("NEW_STATUS"))
        for (action in PlanAction.entries) {
            assertTrue(planActionLabel(action).isNotBlank(), "no label for $action")
        }
        for (status in listOf("ACTIVE", "THINKING", "WAITING", "SUSPENDED", "LEFT", "REMOVED")) {
            assertTrue(plannerStatusLabel(status) != status, "no label for $status")
        }
        for (status in listOf("PENDING", "ACCEPTED", "DECLINED", "REVOKED")) {
            assertTrue(invitationStatusLabel(status) != status, "no label for $status")
        }
    }

    @Test
    fun replanNotesExplainAProjectWithoutARevision() {
        // Revision を持たない Project は基準なしで再計画できる (docs/design/28)。エラー扱いにしない。
        assertTrue(replanBaseNote(null).contains("Revision 1"), replanBaseNote(null))
        assertEquals("基準 Revision: 01ABCDEFGHJK…", replanBaseNote("01ABCDEFGHJKMNPQRSTVWXYZ012345"))
        assertTrue(replanTargetNote("p1", null).contains("Revision 1"), replanTargetNote("p1", null))
        assertTrue(replanTargetNote("p1", null).contains("対象 Project p1"))
        assertEquals(
            "対象 Project p1 を、基準 Revision r1 から改変します。適用に失敗しても既存の Revision は変わりません。",
            replanTargetNote("p1", "r1"),
        )
    }

    @Test
    fun agreementRuleRulesMatchTheServer() {
        // 合意形成ルール (docs/design/29)。判定はサーバの agreementSatisfied と同じ。
        assertEquals("記録のみ", agreementRuleLabel("RECORD_ONLY"))
        assertEquals("全会一致", agreementRuleLabel("UNANIMOUS"))
        assertEquals("多数決", agreementRuleLabel("MAJORITY"))
        assertEquals("OTHER", agreementRuleLabel("OTHER"))
        assertTrue(agreementRuleNote("UNANIMOUS").isNotEmpty())
        assertTrue(agreementRuleNote("MAJORITY").isNotEmpty())
        assertTrue(agreementRuleNote("RECORD_ONLY").isNotEmpty())
        assertTrue(agreementRuleSatisfied("RECORD_ONLY", 0, 2, 1))
        assertTrue(agreementRuleSatisfied("UNANIMOUS", 2, 0, 0))
        assertFalse(agreementRuleSatisfied("UNANIMOUS", 1, 0, 1))
        assertFalse(agreementRuleSatisfied("UNANIMOUS", 1, 1, 0))
        assertFalse(agreementRuleSatisfied("UNANIMOUS", 0, 0, 0))
        assertTrue(agreementRuleSatisfied("MAJORITY", 2, 1, 0))
        assertTrue(agreementRuleSatisfied("MAJORITY", 1, 0, 1))
        assertFalse(agreementRuleSatisfied("MAJORITY", 1, 1, 0))
        assertTrue(agreementRuleSatisfied("OTHER", 0, 3, 0))
    }

    @Test
    fun judgementRulesMatchTheServer() {
        // 判断は提案と同じ ACTIVE 系の Planner だけ (SUSPENDED / LEFT / REMOVED は不可)。
        for (status in listOf("ACTIVE", "THINKING", "WAITING")) assertTrue(canJudgeAsPlanner(status), status)
        for (status in listOf("SUSPENDED", "LEFT", "REMOVED")) assertFalse(canJudgeAsPlanner(status), status)
        assertEquals("賛同", judgementVerdictLabel("APPROVE"))
        assertEquals("反対", judgementVerdictLabel("REJECT"))
        assertEquals("OTHER", judgementVerdictLabel("OTHER"))
    }

    @Test
    fun formatPlanCostTotalsShowsCurrenciesOrUnrecorded() {
        assertEquals("未記録", formatPlanCostTotals(emptyList()))
        assertEquals(
            "1200 JPY, 300 USD",
            formatPlanCostTotals(
                listOf(
                    net.kigawa.kivra.ui.api.ApiPlanCostTotal("JPY", 1200, 2),
                    net.kigawa.kivra.ui.api.ApiPlanCostTotal("USD", 300, 1),
                ),
            ),
        )
    }

    @Test
    fun planAuditActionLabelCoversEveryAction() {
        for (action in listOf(
            "PLAN_CREATED", "REVISION_PROPOSED", "REVIEW_OPENED", "PLAN_FINALIZED",
            "PROJECT_CREATED", "PROJECT_REVISED", "APPLY_FAILED",
            "PLAN_STATUS_CHANGED", "PROJECT_STATUS_CHANGED",
        )) {
            assertTrue(planAuditActionLabel(action) != action, "no label for $action")
        }
        // 未知の操作はそのまま返す。
        assertEquals("FUTURE_ACTION", planAuditActionLabel("FUTURE_ACTION"))
    }

    @Test
    fun projectStatusTargetsFollowTheTransitionTable() {
        assertEquals(listOf("ACTIVE", "CANCELLED", "ARCHIVED"), projectStatusTargets("CREATED"))
        assertEquals(listOf("SUSPENDED", "COMPLETED", "CANCELLED"), projectStatusTargets("ACTIVE"))
        assertEquals(listOf("ACTIVE", "CANCELLED"), projectStatusTargets("SUSPENDED"))
        assertEquals(listOf("ARCHIVED"), projectStatusTargets("COMPLETED"))
        assertEquals(listOf("ARCHIVED"), projectStatusTargets("CANCELLED"))
        // 終端と未知の状態は移せる先が無い。
        assertEquals(emptyList(), projectStatusTargets("ARCHIVED"))
        assertEquals(emptyList(), projectStatusTargets("NOPE"))
    }

    @Test
    fun projectStatusLabelCoversTheSixStates() {
        for (status in listOf("CREATED", "ACTIVE", "SUSPENDED", "COMPLETED", "CANCELLED", "ARCHIVED")) {
            assertTrue(projectStatusLabel(status) != status, "no label for $status")
        }
    }

    @Test
    fun pendingInvitationsForUnlistedPlansAreShownIndependently() {
        fun plan(id: String) = ApiPlan(id = id, createdBy = "a1", type = "CREATE", name = id, status = "INVITING")
        fun inv(id: String, planId: String, status: String = "PENDING") =
            ApiPlanInvitation(id = id, planId = planId, activityId = "a1", status = status)
        val plans = listOf(plan("p1"))
        val invitations = listOf(
            inv("i1", "p1"), // 既に Plan 行があるので重複表示しない。
            inv("i2", "p2"),
            inv("i3", "p2"), // 同じ Plan への重複は 1 件。
            inv("i4", "p3", status = "ACCEPTED"),
        )
        assertEquals(listOf("i2"), unlistedPendingInvitations(invitations, plans).map { it.id })
    }
}
