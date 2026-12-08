package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Hierarchy の作成の検証 (サーバーの validatedText と同じ条件)。 */
class HierarchyCreateRulesTest {
    @Test
    fun blankIsRejected() {
        assertNull(validatedHierarchyText(""))
        assertNull(validatedHierarchyText("   "))
    }

    @Test
    fun surroundingSpacesAreTrimmed() {
        assertEquals("a", validatedHierarchyText("  a  "))
    }

    @Test
    fun maxIs256CodePoints() {
        assertEquals("あ".repeat(256), validatedHierarchyText("あ".repeat(256)))
        assertNull(validatedHierarchyText("あ".repeat(257)))
    }

    @Test
    fun controlAndBidiCharactersAreRejected() {
        assertNull(validatedHierarchyText("a\nb"))
        assertNull(validatedHierarchyText("a‮b"))
    }

    @Test
    fun activityTypesAndOperationKindsMatchTheServerNames() {
        assertEquals(listOf("AI", "USER", "SYSTEM"), HIERARCHY_ACTIVITY_TYPES.map { it.first })
        assertEquals(listOf("Manual", "Noop", "Polling", "Reactive"), HIERARCHY_OPERATION_KINDS.map { it.first })
    }

    @Test
    fun failureTextDoesNotLeakTheServerBody() {
        assertEquals("権限がありません (運用者のみ)。", hierarchyCreateFailureText(403))
        val unknown = hierarchyCreateFailureText(500)
        assertEquals(loadFailureText(500, null), unknown)
    }
}
