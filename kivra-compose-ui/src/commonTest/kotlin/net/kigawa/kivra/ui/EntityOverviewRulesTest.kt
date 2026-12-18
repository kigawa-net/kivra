package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiHierarchyOrder
import net.kigawa.kivra.ui.api.ApiHierarchyTask
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EntityOverviewRulesTest {

    private fun activity() = ApiHierarchyActivity(
        id = "a1", parentId = null, type = "AI", name = "Kivra",
        description = "root", operationKind = "event", operationConfig = emptyMap(),
        revision = 3, status = "ACTIVE", projectId = "p1",
    )

    private fun order() = ApiHierarchyOrder(
        id = "o1", activityId = "a1", parentId = null, title = "t",
        description = "do X", revision = 1, status = "OPEN",
    )

    private fun task() = ApiHierarchyTask(
        id = "t1", orderId = "o1", parentId = null, title = "impl",
        description = "write code", revision = 0, status = "PENDING",
    )

    @Test
    fun activityRowsShowParentAndCounts() {
        val rows = activityOverviewRows(activity(), childCount = 2, orderCount = null).associate { it.label to it.value }
        assertEquals("—", rows["親"])
        assertEquals("AI", rows["種別"])
        assertEquals("3", rows["Revision"])
        assertEquals("2 件", rows["子 Activity"])
        assertEquals("取得できません", rows["Order"])
    }

    @Test
    fun orderRowsShowRequirementAndBlankNote() {
        val rows = orderOverviewRows(order().copy(description = ""), taskCount = 0, childCount = 1)
            .associate { it.label to it.value }
        assertEquals("a1", rows["親 Activity"])
        assertEquals("—", rows["要求"])
        assertEquals("1 件", rows["子 Order"])
        assertTrue(ORDER_ACCEPTANCE_NOTE.isNotBlank())
    }

    @Test
    fun taskRowsShowInstructionAndExecPerms() {
        val rows = taskOverviewRows(task(), childCount = null, runCount = 4).associate { it.label to it.value }
        assertEquals("o1", rows["親 Order"])
        assertEquals("write code", rows["指示"])
        assertEquals("取得できません", rows["子 Task"])
        assertEquals("4 件", rows["Run"])
        assertEquals("0 件", rows["実行権限"])
        assertTrue(TASK_REVISION_NOTE.isNotBlank())
        assertTrue(ENTITY_STATUS_NOTE.isNotBlank())
    }

    @Test
    fun countTextRule() {
        assertEquals("0 件", overviewCountText(0))
        assertEquals("取得できません", overviewCountText(null))
    }
}
