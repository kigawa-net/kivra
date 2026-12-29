package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyActivity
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
    fun actingMatchesOnlyTheSubjectActivity() {
        val operator = ActingIdentity(ActingKind.OPERATOR, "operator", "Operator (ADMIN)")
        val backend = ActingIdentity(ActingKind.ACTIVITY, "act-backend", "Backend")
        // Operator は対象の Activity と一致しない (本人操作は Activity として行う)。
        assertFalse(actingMatches(operator, "act-backend"))
        assertTrue(actingMatches(backend, "act-backend"))
        assertFalse(actingMatches(backend, "act-security"))
        assertFalse(actingMatches(backend, null))
    }

    @Test
    fun actingAsOptionsStartWithTheOperator() {
        val options = actingAsOptions(
            ApiMe("enforce", "OPERATOR", listOf("ORDER_MANAGE")),
            listOf(
                ApiHierarchyActivity("a1", null, "AI", "Kivra", "", "event", emptyMap(), 1, "ACTIVE"),
                ApiHierarchyActivity("a2", "a1", "AI", "Backend", "", "event", emptyMap(), 1, "ACTIVE"),
            ),
        )
        assertEquals(2, options.size)
        assertEquals(ActingKind.OPERATOR, options[0].kind)
        // 子 Activity は選択肢に入らない(最上位だけ)。
        assertEquals("a1", options[1].id)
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
        // 上限を超えたら古いものから詰める。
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
}

class ShellCustomizationTest {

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

    @Test
    fun tabLabelsDropTheAppNameAndClamp() {
        assertEquals("ホーム", tabLabelOf(Route.Page(NavDestination.Home)))
        assertEquals("Activity", tabLabelOf(Route.Page(NavDestination.Activities)))
        assertEquals("Run の詳細", tabLabelOf(Route.RunDetail("r1")))
        assertEquals("Kivra", tabLabelOf(Route.Invalid("#/x")))
        assertEquals("計画", tabLabelOf(Route.PlanDetail("p".repeat(40))))
    }

    @Test
    fun realtimeStatusLabelsDistinguishConnectionStates() {
        assertEquals("SSE 接続中", realtimeStatusLabel("open"))
        assertEquals("SSE 再接続中 (ポーリング継続)", realtimeStatusLabel("error"))
        assertEquals("SSE 未接続 (ポーリング継続)", realtimeStatusLabel("unsupported"))
    }
}
