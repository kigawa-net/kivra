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
        assertEquals("成功", hierarchyRunStatusLabel("SUCCEEDED"))
        assertEquals("失敗", hierarchyRunStatusLabel("FAILED"))
        assertEquals("取消", hierarchyRunStatusLabel("CANCELLED"))
        assertEquals("WEIRD", hierarchyRunStatusLabel("WEIRD"))
    }

    @Test
    fun onlyRunningCanFinish() {
        assertTrue(canFinishHierarchyRun("RUNNING"))
        assertFalse(canFinishHierarchyRun("SUCCEEDED"))
        assertFalse(canFinishHierarchyRun("FAILED"))
        assertEquals(listOf("SUCCEEDED", "FAILED", "CANCELLED"), HIERARCHY_RUN_FINISH_OPTIONS)
    }

    @Test
    fun summaryCountsByStatus() {
        val runs = listOf(run("a", "RUNNING"), run("b", "SUCCEEDED"), run("c", "SUCCEEDED"), run("d", "WEIRD"))
        assertEquals("実行中 1 · 成功 2 · WEIRD 1", hierarchyRunStatusSummary(runs))
        assertEquals("Run はありません", hierarchyRunStatusSummary(emptyList()))
    }

    @Test
    fun artifactNameRejectsBlankAndOverLimit() {
        assertEquals("入力してください。", hierarchyArtifactNameError("  "))
        assertEquals("256 文字以内で入力してください。", hierarchyArtifactNameError("x".repeat(257)))
        assertNull(hierarchyArtifactNameError("design.md"))
    }
}
