package net.kigawa.kivra.coding

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kigawa.kivra.coding.TaskBodyText.MAX_CHARS
import net.kigawa.kivra.coding.TaskBodyText.MIN_REFERENCE_CHARS
import net.kigawa.kivra.coding.TaskBodyText.REFERENCE_SEPARATOR
import net.kigawa.kivra.coding.TaskBodyText.TRUNCATION_MARK

class TaskBodyTextTest {
    private fun markCount(text: String) = text.split(TRUNCATION_MARK).size - 1

    @Test
    fun `codePoints counts ASCII as characters and a surrogate pair as one code point`() {
        assertEquals(0, TaskBodyText.codePoints(""))
        assertEquals(3, TaskBodyText.codePoints("abc"))
        assertEquals(1, TaskBodyText.codePoints("😀"))
        assertEquals(3, TaskBodyText.codePoints("a😀b"))
    }

    @Test
    fun `isTruncated is true only when the text ends with the truncation mark`() {
        assertTrue(TaskBodyText.isTruncated("body" + TRUNCATION_MARK))
        assertTrue(TaskBodyText.isTruncated(TRUNCATION_MARK))
        assertFalse(TaskBodyText.isTruncated("body"))
        assertFalse(TaskBodyText.isTruncated(""))
        assertFalse(TaskBodyText.isTruncated(TRUNCATION_MARK + "body"))
        assertFalse(TaskBodyText.isTruncated("body" + TRUNCATION_MARK + "\n"))
        assertFalse(TaskBodyText.isTruncated(TRUNCATION_MARK.dropLast(1)))
    }

    @Test
    fun `clip returns the same text when it fits`() {
        val text = "a".repeat(MAX_CHARS)
        assertTrue(TaskBodyText.clip(text, MAX_CHARS) === text)
        assertEquals("short", TaskBodyText.clip("short", 10))
    }

    @Test
    fun `clip cuts an overlong text to max code points and ends it with the truncation mark`() {
        val clipped = TaskBodyText.clip("a".repeat(MAX_CHARS + 10), MAX_CHARS)
        assertEquals(MAX_CHARS, TaskBodyText.codePoints(clipped))
        assertTrue(clipped.endsWith(TRUNCATION_MARK))
        assertTrue(clipped.startsWith("a"))
    }

    @Test
    fun `clip counts surrogate pairs as one code point when it cuts`() {
        val text = "😀".repeat(MAX_CHARS)
        val max = TaskBodyText.codePoints(TRUNCATION_MARK) + 5
        val clipped = TaskBodyText.clip(text, max)
        assertEquals(max, TaskBodyText.codePoints(clipped))
        assertEquals("😀".repeat(5) + TRUNCATION_MARK, clipped)
    }

    @Test
    fun `clip does not add a second truncation mark to a text that already has one`() {
        val once = TaskBodyText.clip("a".repeat(MAX_CHARS + 10), MAX_CHARS)
        assertEquals(once, TaskBodyText.clip(once, MAX_CHARS))

        val smaller = TaskBodyText.clip(once, MAX_CHARS - 10)
        assertEquals(MAX_CHARS - 10, TaskBodyText.codePoints(smaller))
        assertTrue(smaller.endsWith(TRUNCATION_MARK))
        assertEquals(1, markCount(smaller))
    }

    @Test
    fun `compose returns the resolved text alone when there is no manual body`() {
        assertEquals("resolved", TaskBodyText.compose(null, "resolved"))
        assertEquals("resolved", TaskBodyText.compose("", "resolved"))
    }

    @Test
    fun `compose joins the manual body and the resolved text with the reference separator`() {
        assertEquals("manual" + REFERENCE_SEPARATOR + "resolved", TaskBodyText.compose("manual", "resolved"))
    }

    @Test
    fun `compose returns null when the manual body leaves less than the minimum for the reference`() {
        val sepLength = TaskBodyText.codePoints(REFERENCE_SEPARATOR)
        val tooLong = "m".repeat(MAX_CHARS - sepLength - MIN_REFERENCE_CHARS + 1)
        assertNull(TaskBodyText.compose(tooLong, "resolved"))

        val exactlyMin = "m".repeat(MAX_CHARS - sepLength - MIN_REFERENCE_CHARS)
        assertEquals(exactlyMin + REFERENCE_SEPARATOR + "resolved", TaskBodyText.compose(exactlyMin, "resolved"))
    }

    @Test
    fun `compose clips a long resolved text to the room left and keeps the whole within MAX_CHARS`() {
        val manual = "m"
        val composed = TaskBodyText.compose(manual, "r".repeat(MAX_CHARS))!!
        assertEquals(MAX_CHARS, TaskBodyText.codePoints(composed))
        assertTrue(composed.startsWith(manual + REFERENCE_SEPARATOR + "r"))
        assertTrue(composed.endsWith(TRUNCATION_MARK))
        assertEquals(1, markCount(composed))
    }

    @Test
    fun `plainLine turns control characters into spaces and trims the ends`() {
        assertEquals("a b c d", TaskBodyText.plainLine("a\nb\tc\u0001d"))
        assertEquals("a  b", TaskBodyText.plainLine("a\r\nb"))
        assertEquals("x", TaskBodyText.plainLine("  \tx\n "))
        assertEquals("a b", TaskBodyText.plainLine("a\u007Fb"))
        assertEquals("a b", TaskBodyText.plainLine("a\u0085b"))
    }

    @Test
    fun `plainText keeps line feeds and tabs and removes other control characters`() {
        assertEquals("line1\n\tline2x", TaskBodyText.plainText("line1\n\tline2\u0001\u0085x\u007F"))
        assertEquals("a\nb", TaskBodyText.plainText("a\r\nb"))
    }
}
