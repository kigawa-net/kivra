package net.kigawa.kivra.modification

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ModificationFlowTest {
    private val parents = mapOf("activity:2" to "activity:1", "activity:1" to null)

    private fun request(status: ModificationStatus, expectedRevision: Long = 3L) = ModificationRequest(
        id = "m1",
        target = "activity:2",
        requester = "activity:2",
        approver = "activity:1",
        expectedRevision = expectedRevision,
        modification = "rename",
        reason = "clarity",
        status = status,
    )

    @Test
    fun `approver of a target with a parent is the parent`() {
        assertEquals("activity:1", approverFor("activity:2", parents))
    }

    @Test
    fun `approver of a target with a null parent is the target itself as Root`() {
        assertEquals("activity:1", approverFor("activity:1", parents))
    }

    @Test
    fun `approver of an unregistered target is the target itself as Root`() {
        assertEquals("activity:9", approverFor("activity:9", parents))
    }

    @Test
    fun `APPROVED request with matching revision is applied`() {
        val applied = applyIfRevisionMatches(request(ModificationStatus.APPROVED), currentRevision = 3L)

        assertEquals(ModificationStatus.APPLIED, applied?.status)
        assertEquals(request(ModificationStatus.APPROVED).copy(status = ModificationStatus.APPLIED), applied)
    }

    @Test
    fun `APPROVED request with mismatched revision is not applied`() {
        assertNull(applyIfRevisionMatches(request(ModificationStatus.APPROVED), currentRevision = 4L))
    }

    @Test
    fun `REQUESTED request is not applied`() {
        assertNull(applyIfRevisionMatches(request(ModificationStatus.REQUESTED), currentRevision = 3L))
    }

    @Test
    fun `REJECTED request is not applied`() {
        assertNull(applyIfRevisionMatches(request(ModificationStatus.REJECTED), currentRevision = 3L))
    }
}
