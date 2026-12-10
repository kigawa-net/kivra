package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiMe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceShellRulesTest {

    @Test
    fun paneTogglesFlipVisibility() {
        val base = ShellLayout()
        assertTrue(base.explorerVisible)
        assertFalse(base.toggleExplorer().explorerVisible)
        assertFalse(base.toggleInspector().inspectorVisible)
        assertTrue(base.toggleBottom().bottomVisible)
    }

    @Test
    fun selectingActivityOpensExplorer() {
        val closed = ShellLayout(explorerVisible = false, activity = ShellActivity.EXPLORER)
        val next = closed.selectActivity(ShellActivity.GRAPH)
        assertEquals(ShellActivity.GRAPH, next.activity)
        assertTrue(next.explorerVisible)
        assertEquals("Graph", explorerTitleOf(next.activity))
    }

    @Test
    fun paneSizesFollowTheProposal() {
        assertEquals(44, TITLE_BAR_HEIGHT_DP)
        assertEquals(48, ACTIVITY_BAR_WIDTH_DP)
        assertEquals(260, EXPLORER_WIDTH_DP)
        assertEquals(320, INSPECTOR_WIDTH_DP)
        assertEquals(24, STATUS_BAR_HEIGHT_DP)
    }

    @Test
    fun actingAsStartsWithTheOperator() {
        val options = actingAsOptions(ApiMe("enforce", "OPERATOR", listOf("ORDER_MANAGE")))
        assertEquals(listOf(ActingIdentity(ActingKind.OPERATOR, "operator", "Operator (OPERATOR)")), options)
    }

    @Test
    fun rootNeedsOrderManage() {
        assertTrue(canActAsRoot(ApiMe("enforce", "OPERATOR", listOf("ORDER_MANAGE"))))
        assertFalse(canActAsRoot(ApiMe("enforce", "VIEWER", listOf("READ"))))
        assertFalse(canActAsRoot(null))
    }

    @Test
    fun tabsDedupeAndEvictOldest() {
        var tabs = WorkspaceTabs()
        tabs = tabs.openTab("#/")
        tabs = tabs.openTab("#/projects")
        tabs = tabs.openTab("#/")
        assertEquals(listOf("#/projects", "#/"), tabs.open)
        assertEquals("#/", tabs.selected)
        tabs = tabs.closeTab("#/")
        assertEquals(listOf("#/projects"), tabs.open)
        assertEquals("#/projects", tabs.selected)
        var many = WorkspaceTabs()
        repeat(WORKSPACE_TABS_MAX + 2) { many = many.openTab("#/$it") }
        assertEquals(WORKSPACE_TABS_MAX, many.open.size)
        assertEquals("#/${WORKSPACE_TABS_MAX + 1}", many.selected)
    }

    @Test
    fun selectingUnopenedTabIsIgnored() {
        val tabs = WorkspaceTabs(open = listOf("#/"), selected = "#/")
        assertEquals(tabs, tabs.selectTab("#/missing"))
    }

    @Test
    fun layoutRoundTrips() {
        val layout = ShellLayout(explorerVisible = false, inspectorVisible = true, bottomVisible = true, activity = ShellActivity.GRAPH)
        assertEquals(layout, decodeShellLayout(encodeShellLayout(layout)))
        assertEquals(ShellLayout(), decodeShellLayout(""))
        assertEquals(ShellLayout(), decodeShellLayout("broken"))
        assertEquals(ShellLayout(), decodeShellLayout("E1I1B0:UNKNOWN"))
    }

    @Test
    fun tabsRoundTripAndDropInvalid() {
        val tabs = WorkspaceTabs(open = listOf("#/", "#/projects"), selected = "#/projects")
        assertEquals(tabs, decodeWorkspaceTabs(encodeWorkspaceTabs(tabs)))
        assertEquals(WorkspaceTabs(), decodeWorkspaceTabs(""))
        val mixed = decodeWorkspaceTabs("#/|#/projects/%ZZ|#/messages")
        assertEquals(listOf("#/", "#/messages"), mixed.open)
        assertEquals("#/messages", mixed.selected)
    }

    @Test
    fun tabsEvictOldestOnRestore() {
        val raw = (0 until WORKSPACE_TABS_MAX + 3).joinToString("|") { "#/$it" }
        val restored = decodeWorkspaceTabs(raw)
        assertEquals(WORKSPACE_TABS_MAX, restored.open.size)
        assertEquals("#/${WORKSPACE_TABS_MAX + 2}", restored.selected)
    }

    @Test
    fun shortcutsMapToShellActions() {
        assertEquals(ShellShortcut.TOGGLE_EXPLORER, shellShortcutOf("b"))
        assertEquals(ShellShortcut.TOGGLE_EXPLORER, shellShortcutOf("B"))
        assertEquals(ShellShortcut.TOGGLE_BOTTOM, shellShortcutOf("j"))
        assertEquals(ShellShortcut.SEARCH, shellShortcutOf("p"))
        assertEquals(ShellShortcut.COMMAND, shellShortcutOf("k"))
        assertNull(shellShortcutOf("x"))
    }
}
