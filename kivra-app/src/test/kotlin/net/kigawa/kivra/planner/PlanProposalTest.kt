package net.kigawa.kivra.planner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class PlanProposalTest {
    @Test
    fun `planned child task defaults to no dependencies`() {
        assertEquals(emptyList(), PlannedChildTask("調査", "説明").dependencies)
    }

    @Test
    fun `plan proposal can hold an empty child task list`() {
        assertEquals(emptyList(), PlanProposal(emptyList()).childTasks)
    }

    @Test
    fun `equal values produce equal instances with the same hash code`() {
        val task = PlannedChildTask("実装", "反映", listOf(0))
        val same = PlannedChildTask("実装", "反映", listOf(0))
        assertEquals(task, same)
        assertEquals(task.hashCode(), same.hashCode())

        val proposal = PlanProposal(listOf(task))
        val sameProposal = PlanProposal(listOf(same))
        assertEquals(proposal, sameProposal)
        assertEquals(proposal.hashCode(), sameProposal.hashCode())
    }

    @Test
    fun `copy with a changed field is not equal to the original`() {
        val task = PlannedChildTask("実装", "反映", listOf(0))
        val changed = task.copy(dependencies = listOf(1))
        assertFalse(task == changed)
        assertNotEquals(task, changed)

        val proposal = PlanProposal(listOf(task))
        assertNotEquals(proposal, proposal.copy(childTasks = emptyList()))
    }

    @Test
    fun `multiple child tasks keep their order content and dependencies`() {
        val proposal = PlanProposal(listOf(
            PlannedChildTask("調査", "現状を確認"),
            PlannedChildTask("実装", "調査結果を反映", listOf(0)),
            PlannedChildTask("検証", "両方に依存", listOf(0, 1)),
        ))

        assertEquals(3, proposal.childTasks.size)
        assertEquals(listOf("調査", "実装", "検証"), proposal.childTasks.map { it.title })
        assertEquals("調査結果を反映", proposal.childTasks[1].description)
        assertEquals(emptyList(), proposal.childTasks[0].dependencies)
        assertEquals(listOf(0), proposal.childTasks[1].dependencies)
        assertEquals(listOf(0, 1), proposal.childTasks[2].dependencies)
    }
}
