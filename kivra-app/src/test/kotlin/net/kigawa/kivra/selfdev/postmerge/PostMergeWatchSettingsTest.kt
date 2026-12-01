package net.kigawa.kivra.selfdev.postmerge

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The window of the post-merge watch (ADR 0030): the 60 minutes of ADR 0014 by default, an override in 1..1440. */
class PostMergeWatchSettingsTest {
    @Test
    fun `the default is sixty minutes`() {
        assertEquals(Duration.ofMinutes(60), PostMergeWatchSettings.fromEnv(emptyMap()).window)
    }

    @Test
    fun `a whole number of minutes overrides it`() {
        assertEquals(
            Duration.ofMinutes(180),
            PostMergeWatchSettings.fromEnv(mapOf(PostMergeWatchSettings.ENV_WINDOW_MINUTES to "180")).window,
        )
        assertEquals(
            Duration.ofMinutes(1440),
            PostMergeWatchSettings.fromEnv(mapOf(PostMergeWatchSettings.ENV_WINDOW_MINUTES to "1440")).window,
        )
    }

    @Test
    fun `a bad value fails, naming the variable but never the value`() {
        for (bad in listOf("0", "-5", "1441", "soon", "")) {
            val e = assertFailsWith<IllegalArgumentException>(bad) {
                PostMergeWatchSettings.fromEnv(mapOf(PostMergeWatchSettings.ENV_WINDOW_MINUTES to bad))
            }
            assertTrue(e.message.orEmpty().contains(PostMergeWatchSettings.ENV_WINDOW_MINUTES), e.message)
        }
    }
}
