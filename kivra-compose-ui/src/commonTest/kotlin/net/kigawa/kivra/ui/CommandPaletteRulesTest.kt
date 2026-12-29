package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CommandPaletteRulesTest {
    @Test
    fun blankQueryShowsEveryCommand() {
        assertEquals(PaletteCommand.entries, filterPaletteCommands("   "))
    }

    @Test
    fun filtersByLabelHintAndKeywords() {
        assertTrue(PaletteCommand.OPEN_PLANS in filterPaletteCommands("plans"))
        assertTrue(PaletteCommand.TOGGLE_BOTTOM in filterPaletteCommands("ctrl+j"))
        assertTrue(PaletteCommand.OPEN_ACTIVITIES in filterPaletteCommands("root"))
        assertTrue(PaletteCommand.OPEN_SEARCH in filterPaletteCommands("検索"))
        assertTrue(PaletteCommand.OPEN_PLANS in filterPaletteCommands("計画"))
        assertTrue(filterPaletteCommands("no-such-command").isEmpty())
    }

    @Test
    fun commandIdsAreUnique() {
        assertEquals(PaletteCommand.entries.size, PaletteCommand.entries.map { it.name }.toSet().size)
    }
}
