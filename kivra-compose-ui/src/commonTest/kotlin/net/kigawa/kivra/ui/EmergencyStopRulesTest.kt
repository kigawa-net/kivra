package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiMe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmergencyStopRulesTest {

    // サーバーの ROLE_PERMISSIONS(auth/Permissions.kt)と同じ組み立ての抜粋(PermissionRulesTest と同じ)。
    private val viewer = listOf("READ")
    private val approver = listOf("READ", "STOP_REQUEST", "STOP_DECIDE")
    private val operator = listOf("READ", "READ_TEXT", "ORDER_MANAGE", "STOP_REQUEST", "GOAL_WRITE", "SPEND_START")

    private fun enforced(permissions: List<String>) = CallerPermissions.of(ApiMe("enforce", "OPERATOR", permissions))

    // ---- 自律運転の判定と表示 ----

    @Test
    fun onlyAnEnabledAnswerShowsTheAutopilot() {
        assertEquals(AutopilotAvailability.ENABLED, autopilotAvailabilityOf(true))
        assertEquals(AutopilotAvailability.HIDDEN, autopilotAvailabilityOf(false))
        // 取得失敗・形が違う応答(null)も隠す。
        assertEquals(AutopilotAvailability.HIDDEN, autopilotAvailabilityOf(null))
    }

    @Test
    fun theAutomationItemIsOnlyInTheNavWhenEnabled() {
        assertTrue(navVisibleForAutopilot(NavDestination.Autopilot, AutopilotAvailability.ENABLED))
        assertFalse(navVisibleForAutopilot(NavDestination.Autopilot, AutopilotAvailability.HIDDEN))
        assertFalse(navVisibleForAutopilot(NavDestination.Autopilot, AutopilotAvailability.LOADING))
        // 他の項目は自律運転の有無で隠さない。
        assertTrue(navVisibleForAutopilot(NavDestination.Tasks, AutopilotAvailability.HIDDEN))
    }

    @Test
    fun autopilotRouteStillParsesAndIsNotInTheSidebar() {
        assertEquals(Route.Page(NavDestination.Autopilot), parseRoute("#/autopilot"))
        assertEquals("#/autopilot", Route.Page(NavDestination.Autopilot).toHash())
        assertTrue(sidebarSections().flatMap { it.items }.none { it.dest == NavDestination.Autopilot })
    }

    @Test
    fun overallStateShowsPauseOrTheRunCount() {
        assertEquals("全体: 稼働中（今日の Run 2 / 5 件）", autopilotOverallText(paused = false, runsToday = 2, maxRunsPerDay = 5))
        assertTrue(autopilotOverallText(paused = true, runsToday = 2, maxRunsPerDay = 5).contains("一時停止中"))
        assertEquals("自動マージ: 一時停止していません", autoMergeText(false))
        assertTrue(autoMergeText(true).contains("一時停止中"))
    }

    @Test
    fun postMergeTextNamesTheReasonAndTheShortShaOnlyWhenMainIsRed() {
        assertNull(postMergeText(watching = 0, redLast24h = 0, lastReasonCode = null, lastMergeSha = null))
        assertEquals("main の CI: 監視中 2 件", postMergeText(2, 0, null, null))
        val red = postMergeText(1, 1, "MAIN_CI_RED", "abcdef1234567890")
        assertTrue(red != null && red.contains("MAIN_CI_RED") && red.contains("abcdef1") && red.contains("停止中"))
    }

    @Test
    fun waitingTextNamesTheFirstReasonThatNeedsAPerson() {
        assertNull(waitingText(0, 0, 0, 0, 0))
        assertTrue(waitingText(3, 0, 0, 0, 0)!!.contains("依存タスクの完了待ち 3"))
        assertTrue(waitingText(3, 1, 2, 0, 0)!!.contains("依存タスクが失敗 1"))
        assertTrue(waitingText(0, 0, 2, 0, 0)!!.contains("注文が有効でない"))
        assertTrue(waitingText(0, 0, 0, 1, 0)!!.contains("実行中タスク"))
        assertTrue(waitingText(0, 0, 0, 0, 4)!!.contains("拒否されたタスク 4"))
    }

    @Test
    fun waitingTaskLineNamesTheReasonInJapanese() {
        assertEquals("task-1 — 依存タスクが失敗(再投入か見送り)", waitingTaskLine("task-1", "DEPENDENCY_FAILED"))
        assertEquals("task-2 — 注文が有効でない", waitingTaskLine("task-2", "ORDER_HELD"))
        assertEquals("task-3 — UNKNOWN_CODE", waitingTaskLine("task-3", "UNKNOWN_CODE"))
        assertEquals(
            "task-4 — 依存タスクが失敗(再投入か見送り): dep-9",
            waitingTaskLine("task-4", "DEPENDENCY_FAILED", "dep-9"),
        )
    }

    @Test
    fun theRequeueButtonOnlyAppearsForAKnownFailedDependency() {
        assertTrue(canRequeueDependency("DEPENDENCY_FAILED", "task-9"))
        assertFalse(canRequeueDependency("DEPENDENCY_FAILED", null))
        assertFalse(canRequeueDependency("DEPENDENCY_FAILED", "  "))
        assertFalse(canRequeueDependency("DEPENDENCY_PENDING", "task-9"))
        assertFalse(canRequeueDependency("ORDER_HELD", "task-9"))
    }

    @Test
    fun citationsTextIsSilentUntilSomethingWasCited() {
        assertNull(citationsText(0, 0, 0, 0))
        assertEquals(
            "記憶の引用(7日): 3 Run / 引用 7 件(提供 5・不明 2)",
            citationsText(3, 7, 5, 2),
        )
    }

    @Test
    fun toggleLabelSaysWhatItWillDo() {
        assertEquals("自律運転を一時停止", autopilotToggleLabel(paused = false))
        assertEquals("自律運転を再開", autopilotToggleLabel(paused = true))
    }

    @Test
    fun breakerTextShowsTheFailureCount() {
        assertTrue(breakerOpenText(3).contains("連続で 3 件失敗"))
    }

    // ---- 権限の対応 ----

    @Test
    fun emergencyOperationsFollowTheRoles() {
        // 閲覧だけの利用者には、自律運転の操作も出さない。
        val v = enforced(viewer)
        assertFalse(v.can(GatedOperation.MANAGE_AUTOPILOT))
        assertFalse(v.can(GatedOperation.MANAGE_ORDER))

        // 運用者は自律運転と hierarchy の操作ができる。
        val o = enforced(operator)
        assertTrue(o.can(GatedOperation.MANAGE_AUTOPILOT))
        assertTrue(o.can(GatedOperation.MANAGE_ORDER))
    }

    @Test
    fun unknownPermissionsShowEverything() {
        // 取得できないときは何も隠さない(サーバーが判定する。旧 UI と同じ)。
        assertTrue(CallerPermissions.UNKNOWN.can(GatedOperation.MANAGE_AUTOPILOT))
    }

    // ---- 失敗の文言 ----

    @Test
    fun failuresUseTheFixedTexts() {
        // 409 は状態の競合の固定文言。サーバーの本文は出さない。
        assertEquals(writeFailureText(WriteFailure.STALE), operatorWriteFailureText(OperatorAction.STOP_GOAL, WriteFailure.STALE))
        // 403 は権限、404 は未検出、400 は入力の確認。
        assertEquals(writeFailureText(WriteFailure.FORBIDDEN), operatorWriteFailureText(OperatorAction.STOP_GOAL, WriteFailure.FORBIDDEN))
        assertEquals(writeFailureText(WriteFailure.NOT_FOUND), operatorWriteFailureText(OperatorAction.STOP_GOAL, WriteFailure.NOT_FOUND))
        assertTrue(operatorWriteFailureText(OperatorAction.STOP_GOAL, WriteFailure.BAD_REQUEST).contains("理由を確認"))
        // 503 は自律運転の無効(自律運転の操作)。
        assertTrue(operatorWriteFailureText(OperatorAction.PAUSE_AUTOPILOT, WriteFailure.DISABLED).contains("自律運転"))
        assertTrue(operatorWriteFailureText(OperatorAction.RESET_BREAKER, WriteFailure.DISABLED).contains("自律運転"))
    }
}
