package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HierarchyPermsTest {
    @Test
    fun blankAndCommentsAreIgnored() {
        val (perms, error) = parsePermLines("\n# comment\n\nrepo: read\n")
        assertNull(error)
        assertEquals(1, perms.size)
        assertEquals("repo", perms[0].resource)
        assertEquals(listOf("read"), perms[0].actions)
        assertTrue(perms[0].constraints.isEmpty())
    }

    @Test
    fun actionsAndConstraintsSplitOnCommas() {
        val (perms, error) = parsePermLines("repo: read, write | branch=main, tag")
        assertNull(error)
        assertEquals(listOf("read", "write"), perms.single().actions)
        assertEquals(listOf("branch=main", "tag"), perms.single().constraints)
    }

    @Test
    fun malformedLinesNameTheirRow() {
        assertEquals("1行目: `resource: action1,action2` の形で入力してください。", parsePermLines("just-text").second)
        assertEquals("2行目: `resource: action1,action2` の形で入力してください。", parsePermLines("repo: read\nno-colon").second)
        assertTrue(parsePermLines(": read").second!!.startsWith("1行目"))
        assertTrue(parsePermLines("repo: ").second!!.startsWith("1行目"))
        assertTrue(parsePermLines("repo: read |").second!!.startsWith("1行目"))
    }

    @Test
    fun tooLongValuesAreRejected() {
        val long = "x".repeat(257)
        assertTrue(parsePermLines("$long: read").second!!.startsWith("1行目"))
        assertTrue(parsePermLines("repo: $long").second!!.startsWith("1行目"))
        assertTrue(parsePermLines("repo: read | $long").second!!.startsWith("1行目"))
    }
}
