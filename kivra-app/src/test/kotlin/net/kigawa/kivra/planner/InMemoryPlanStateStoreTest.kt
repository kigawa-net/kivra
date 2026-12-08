package net.kigawa.kivra.planner

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import net.kigawa.kivra.core.DevelopmentRunState
import net.kigawa.kivra.reviewer.ReviewState
import net.kigawa.kivra.reviewer.ReviewerVerdict

class InMemoryPlanStateStoreTest {
    private val runId = UUID.randomUUID()
    private val proposal = PlanProposal(listOf(
        PlannedChildTask("調査", "改行\nと引用\"を含む説明"),
        PlannedChildTask("実装", "調査結果を反映", listOf(0)),
    ))
    private val decomposition = DecompositionState(
        decompositionDepth = 2,
        childTaskIds = mapOf(0 to "child-a", 1 to "child-b"),
        childRunStates = mapOf("child-a" to DevelopmentRunState.COMPLETED, "child-b" to DevelopmentRunState.DEVELOPING),
        planProposal = proposal,
        planApproved = true,
    )
    private val review = ReviewState(2, setOf("finding-a", "finding-b"), ReviewerVerdict.REQUEST_CHANGES)

    @Test
    fun `missing keys return null`() {
        val store = InMemoryPlanStateStore()
        assertNull(store.getDecompositionState("parent"))
        assertNull(store.getReviewState(runId))
    }

    @Test
    fun `saved decomposition and review states round trip with all fields`() {
        val store = InMemoryPlanStateStore()
        store.saveDecompositionState("parent", decomposition)
        store.saveReviewState(runId, review)

        val restoredDecomposition = store.getDecompositionState("parent")
        assertEquals(2, restoredDecomposition?.decompositionDepth)
        assertEquals(decomposition.childTaskIds, restoredDecomposition?.childTaskIds)
        assertEquals(decomposition.childRunStates, restoredDecomposition?.childRunStates)
        assertEquals(proposal, restoredDecomposition?.planProposal)
        assertEquals(true, restoredDecomposition?.planApproved)
        assertEquals(decomposition, restoredDecomposition)

        val restoredReview = store.getReviewState(runId)
        assertEquals(2, restoredReview?.reviewRound)
        assertEquals(review.previousFindings, restoredReview?.previousFindings)
        assertEquals(ReviewerVerdict.REQUEST_CHANGES, restoredReview?.lastVerdict)
        assertEquals(review, restoredReview)
    }

    @Test
    fun `saving the same key again replaces the earlier value`() {
        val store = InMemoryPlanStateStore()
        store.saveDecompositionState("parent", decomposition)
        store.saveReviewState(runId, review)

        val updated = decomposition.copy(childRunStates = mapOf("child-b" to DevelopmentRunState.COMPLETED))
        val updatedReview = review.copy(reviewRound = 3, lastVerdict = ReviewerVerdict.APPROVE)
        store.saveDecompositionState("parent", updated)
        store.saveReviewState(runId, updatedReview)

        assertEquals(updated, store.getDecompositionState("parent"))
        assertEquals(updatedReview, store.getReviewState(runId))
    }

    @Test
    fun `later mutation of saved collections does not change the stored snapshot`() {
        val store = InMemoryPlanStateStore()
        val childTaskIds = mutableMapOf(0 to "child-a")
        val dependencies = mutableListOf(0)
        val childTasks = mutableListOf(PlannedChildTask("調査", "説明"), PlannedChildTask("実装", "反映", dependencies))
        val findings = mutableSetOf("finding-a")
        store.saveDecompositionState("parent", DecompositionState(
            childTaskIds = childTaskIds,
            planProposal = PlanProposal(childTasks),
        ))
        store.saveReviewState(runId, ReviewState(1, findings, ReviewerVerdict.REQUEST_CHANGES))

        childTaskIds[1] = "child-b"
        childTasks.add(PlannedChildTask("検証", "確認"))
        dependencies.add(1)
        findings.add("finding-b")

        assertEquals(
            DecompositionState(
                childTaskIds = mapOf(0 to "child-a"),
                planProposal = PlanProposal(listOf(
                    PlannedChildTask("調査", "説明"),
                    PlannedChildTask("実装", "反映", listOf(0)),
                )),
            ),
            store.getDecompositionState("parent"),
        )
        assertEquals(
            ReviewState(1, setOf("finding-a"), ReviewerVerdict.REQUEST_CHANGES),
            store.getReviewState(runId),
        )
    }
}
