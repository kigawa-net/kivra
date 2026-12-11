package net.kigawa.kivra.config

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UnpricedAutoReleaseSettingsTest {
    @Test
    fun `enabled is false when unset, empty or false`() {
        assertEquals(false, UnpricedAutoReleaseSettings.fromEnv(emptyMap()).enabled)
        assertEquals(false, UnpricedAutoReleaseSettings.fromEnv(env(ENABLED to "")).enabled)
        assertEquals(false, UnpricedAutoReleaseSettings.fromEnv(env(ENABLED to "false")).enabled)
    }

    @Test
    fun `enabled is true when true`() {
        assertEquals(true, UnpricedAutoReleaseSettings.fromEnv(env(ENABLED to "true")).enabled)
    }

    @Test
    fun `enabled other than true or false fails with only the variable name`() {
        val e = assertFailsWith<IllegalStateException> { UnpricedAutoReleaseSettings.fromEnv(env(ENABLED to "yes")) }
        assertTrue(e.message!!.contains(ENABLED))
        assertTrue(!e.message!!.contains("yes"))
    }

    @Test
    fun `grace defaults to 600 seconds when unset or empty`() {
        assertEquals(Duration.ofSeconds(600), UnpricedAutoReleaseSettings.fromEnv(emptyMap()).grace)
        assertEquals(Duration.ofSeconds(600), UnpricedAutoReleaseSettings.fromEnv(env(GRACE to "")).grace)
    }

    @Test
    fun `grace is read as whole seconds`() {
        assertEquals(Duration.ofSeconds(300), UnpricedAutoReleaseSettings.fromEnv(env(GRACE to "300")).grace)
    }

    @Test
    fun `grace below 60 fails with only the variable name`() {
        val e = assertFailsWith<IllegalStateException> { UnpricedAutoReleaseSettings.fromEnv(env(GRACE to "59")) }
        assertTrue(e.message!!.contains(GRACE))
        assertTrue(!e.message!!.contains("59"))
    }

    @Test
    fun `grace that is not a whole number fails with only the variable name`() {
        for (raw in listOf("abc", "1.5")) {
            val e = assertFailsWith<IllegalStateException> { UnpricedAutoReleaseSettings.fromEnv(env(GRACE to raw)) }
            assertTrue(e.message!!.contains(GRACE))
            assertTrue(!e.message!!.contains(raw))
        }
    }

    @Test
    fun `surrounding whitespace is trimmed`() {
        assertEquals(true, UnpricedAutoReleaseSettings.fromEnv(env(ENABLED to " true ")).enabled)
    }

    private fun env(vararg pairs: Pair<String, String>): Map<String, String> = mapOf(*pairs)

    private companion object {
        const val ENABLED = "KIVRA_BUDGET_UNPRICED_AUTO_RELEASE_ENABLED"
        const val GRACE = "KIVRA_BUDGET_UNPRICED_AUTO_RELEASE_GRACE_SECONDS"
    }
}
