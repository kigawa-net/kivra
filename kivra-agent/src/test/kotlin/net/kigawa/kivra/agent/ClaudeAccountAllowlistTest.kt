package net.kigawa.kivra.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClaudeAccountAllowlistTest {
    @Test
    fun refreshReplacesTheRefreshedPartAndKeepsTheFixedOne() {
        val list = ClaudeAccountAllowlist(fixed = setOf("pinned-a"), refreshable = true)
        assertTrue(list.refresh(listOf("repo-a", "repo-b")))
        assertEquals(setOf("pinned-a", "repo-a", "repo-b"), list.toSet())

        assertTrue(list.refresh(listOf("repo-c")))
        assertEquals(setOf("pinned-a", "repo-c"), list.toSet())
        assertFalse("repo-a" in list)
    }

    @Test
    fun refreshFoldsDuplicatesAway() {
        val list = ClaudeAccountAllowlist(refreshable = true)
        assertTrue(list.refresh(listOf("repo-a", "repo-a", "repo-a")))
        assertEquals(setOf("repo-a"), list.toSet())
        assertEquals(1, list.size)
    }

    @Test
    fun refreshRefusesAnInvalidIdAndKeepsThePreviousSet() {
        val list = ClaudeAccountAllowlist(refreshable = true)
        assertTrue(list.refresh(listOf("repo-a")))
        for (id in listOf("Repo-a", "repo/a", "a".repeat(64), "sk-ant-example", "")) {
            assertFalse(list.refresh(listOf(id)), id)
            assertEquals(setOf("repo-a"), list.toSet())
        }
    }

    @Test
    fun aPinnedListIsNeverRefreshed() {
        val list = ClaudeAccountAllowlist(fixed = setOf("pinned-a"))
        assertFalse(list.isRefreshable)
        assertFalse(list.refresh(listOf("repo-a")))
        assertEquals(setOf("pinned-a"), list.toSet())
        assertTrue("pinned-a" in list)
        assertFalse("repo-a" in list)
    }

    @Test
    fun anEmptyRefreshClearsTheRefreshedPartButNeverTheFixedOne() {
        val list = ClaudeAccountAllowlist(fixed = setOf("pinned-a"), refreshable = true)
        assertTrue(list.refresh(listOf("repo-a")))
        assertTrue(list.refresh(emptyList()))
        assertEquals(setOf("pinned-a"), list.toSet())
    }

    @Test
    fun toStringNeverShowsAnId() {
        val list = ClaudeAccountAllowlist(fixed = setOf("pinned-a"), refreshable = true)
        list.refresh(listOf("repo-a"))
        val text = list.toString()
        assertFalse(text.contains("pinned-a"))
        assertFalse(text.contains("repo-a"))
    }
}
