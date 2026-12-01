package net.kigawa.kivra.memory

import kotlin.test.Test
import kotlin.test.assertEquals

/** The citation tags of an agent summary (design #6 section 5.3, T-CITE-1): ids only, deduplicated, capped. */
class CitationTagsTest {
    @Test
    fun `bracketed and bare tags are read in first-seen order, duplicates once`() {
        val text = "fixed it [M:mem-1@v2] and also M:mem-2@v1. Again [M:mem-1@v2]."
        assertEquals(listOf("M:mem-1@v2", "M:mem-2@v1"), CitationTags.extract(text).map { it.value })
    }

    @Test
    fun `a malformed or foreign tag is not a citation`() {
        val text = "M:mem-1@x [M:@v1] M:mem-1@v9999999999 [m:mem-1@v1] plain text"
        assertEquals(emptyList(), CitationTags.extract(text))
    }

    @Test
    fun `the list is capped`() {
        val text = (1..100).joinToString(" ") { "[M:mem-$it@v1]" }
        assertEquals(CitationTags.MAX_TAGS, CitationTags.extract(text).size)
    }

    @Test
    fun `citation ids carry their memory id and version`() {
        val id = CitationTags.extract("[M:abc.def-1@v7]").single()
        assertEquals("abc.def-1", id.memoryId.value)
        assertEquals(7, id.version)
    }
}
