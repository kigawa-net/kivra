package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiMe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShellRulesTest {

    @Test
    fun roleHeaderShowsTheRoleAndTheModeNote() {
        assertEquals(RoleHeader("役割: OPERATOR", null), roleHeaderOf(ApiMe("enforce", "OPERATOR", listOf("READ"))))
        assertEquals(
            RoleHeader("役割: VIEWER", "判定は従来どおり（shadow）。役割の権限はまだ強制されていません"),
            roleHeaderOf(ApiMe("shadow", "VIEWER", listOf("READ"))),
        )
        assertEquals(RoleHeader("役割: ADMIN", "役割による判定は無効です（off）"), roleHeaderOf(ApiMe("off", "ADMIN", emptyList())))
    }

    @Test
    fun roleHeaderIsAbsentWhenTheAnswerIsMissingOrMalformed() {
        assertNull(roleHeaderOf(null))
        assertNull(roleHeaderOf(ApiMe("weird", "ADMIN", listOf("READ"))))
        assertNull(roleHeaderOf(ApiMe("enforce", "admin", listOf("READ"))))
        assertNull(roleHeaderOf(ApiMe("enforce", "ADMIN", listOf("read"))))
    }

    @Test
    fun autopilotDependentItemsNeedTheAutopilotToBeOn() {
        val on = AutopilotAvailability.ENABLED
        val off = AutopilotAvailability.HIDDEN
        assertTrue(navVisibleForSections(NavDestination.Goals, on, budgetVisible = false))
        assertFalse(navVisibleForSections(NavDestination.Goals, off, budgetVisible = true))
        assertFalse(navVisibleForSections(NavDestination.Goals, AutopilotAvailability.LOADING, false))
    }

    @Test
    fun budgetNeedsAnAnswerFromTheBudgetApi() {
        assertTrue(navVisibleForSections(NavDestination.Budget, AutopilotAvailability.HIDDEN, budgetVisible = true))
        assertFalse(navVisibleForSections(NavDestination.Budget, AutopilotAvailability.ENABLED, budgetVisible = false))
    }

    @Test
    fun otherItemsAreNotHiddenByTheApi() {
        assertTrue(navVisibleForSections(NavDestination.Tasks, AutopilotAvailability.HIDDEN, false))
        assertTrue(navVisibleForSections(NavDestination.Home, AutopilotAvailability.HIDDEN, false))
        assertTrue(navVisibleForSections(NavDestination.Memory, AutopilotAvailability.HIDDEN, false))
    }

    @Test
    fun titleFollowsThePageAndTheRunDetailRule() {
        assertEquals("Kivra — タスク", documentTitleOf(Route.ProjectPage("p1", NavDestination.Tasks)))
        assertEquals("Kivra — プロジェクト", documentTitleOf(Route.ProjectChooser(NavDestination.Goals)))
        assertEquals("Kivra — Run の詳細", documentTitleOf(Route.RunDetail("01ARZ")))
        assertEquals("Kivra — 開発目標", documentTitleOf(Route.GoalDetail("01ARZ", "p1")))
        assertEquals("Kivra", documentTitleOf(Route.Invalid("#/x/")))
    }
}
