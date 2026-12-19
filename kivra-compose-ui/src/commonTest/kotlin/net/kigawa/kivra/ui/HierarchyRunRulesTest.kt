package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyRun
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HierarchyRunRulesTest {

    private fun run(id: String, status: String) = ApiHierarchyRun(id, "t", status, "2026-12-09T00:00:00Z")

    @Test
    fun statusLabelsAreJapanese() {
        assertEquals("実行中", hierarchyRunStatusLabel("RUNNING"))
        assertEquals("停止要求中", hierarchyRunStatusLabel("CANCELLING"))
        assertEquals("成功", hierarchyRunStatusLabel("SUCCEEDED"))
        assertEquals("失敗", hierarchyRunStatusLabel("FAILED"))
        assertEquals("取消", hierarchyRunStatusLabel("CANCELLED"))
        assertEquals("WEIRD", hierarchyRunStatusLabel("WEIRD"))
    }

    @Test
    fun stopIsRequestedFromRunningAndConfirmedFromCancelling() {
        // 停止要求は RUNNING のみ (RUNNING → CANCELLING)
        assertTrue(canStopHierarchyRun("RUNNING"))
        assertFalse(canStopHierarchyRun("CANCELLING"))
        assertFalse(canStopHierarchyRun("SUCCEEDED"))
        // 停止の確認 (CANCELLED) は CANCELLING のみ。確認前に CANCELLED にしない
        assertTrue(canConfirmStopHierarchyRun("CANCELLING"))
        assertFalse(canConfirmStopHierarchyRun("RUNNING"))
        assertFalse(canConfirmStopHierarchyRun("SUCCEEDED"))
    }

    @Test
    fun finishOptionsFollowTheStateMachine() {
        assertEquals(listOf("SUCCEEDED", "FAILED"), hierarchyRunFinishOptions("RUNNING"))
        assertEquals(listOf("CANCELLED"), hierarchyRunFinishOptions("CANCELLING"))
        assertEquals(emptyList(), hierarchyRunFinishOptions("SUCCEEDED"))
        assertEquals(emptyList(), hierarchyRunFinishOptions("FAILED"))
        assertEquals(emptyList(), hierarchyRunFinishOptions("CANCELLED"))
    }

    @Test
    fun summaryCountsByStatus() {
        val runs = listOf(
            run("a", "RUNNING"), run("b", "SUCCEEDED"), run("c", "SUCCEEDED"),
            run("d", "WEIRD"), run("e", "CANCELLING"),
        )
        assertEquals("実行中 1 · 停止要求中 1 · 成功 2 · WEIRD 1", hierarchyRunStatusSummary(runs))
        assertEquals("Run はありません", hierarchyRunStatusSummary(emptyList()))
    }

    @Test
    fun artifactNameRejectsBlankAndOverLimit() {
        assertEquals("入力してください。", hierarchyArtifactNameError("  "))
        assertEquals("256 文字以内で入力してください。", hierarchyArtifactNameError("x".repeat(257)))
        assertNull(hierarchyArtifactNameError("design.md"))
    }
}
