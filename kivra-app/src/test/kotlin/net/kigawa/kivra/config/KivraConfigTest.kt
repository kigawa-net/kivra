package net.kigawa.kivra.config

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Validation of the config data classes, built directly (no ApplicationConfig). */
class KivraConfigTest {
    @Test
    fun `metrics can be disabled without a token`() {
        val config = MetricsConfig(enabled = false, bearerToken = null)
        assertFalse(config.enabled)
    }

    @Test
    fun `enabled metrics without a token is rejected`() {
        assertFailsWith<IllegalArgumentException> { MetricsConfig(enabled = true, bearerToken = null) }
    }

    @Test
    fun `enabled metrics with an empty or blank token is rejected`() {
        assertFailsWith<IllegalArgumentException> { MetricsConfig(enabled = true, bearerToken = "") }
        assertFailsWith<IllegalArgumentException> { MetricsConfig(enabled = true, bearerToken = "   ") }
    }

    @Test
    fun `enabled metrics with a token is accepted`() {
        val config = MetricsConfig(enabled = true, bearerToken = "tok2")
        assertTrue(config.enabled)
        assertEquals("tok2", config.bearerToken)
    }

    @Test
    fun `migration credentials are optional when both are unset`() {
        val config = DatabaseConfig(jdbcUrl = "jdbc:h2:mem:cfg", user = "app", password = "pw1")
        assertNull(config.migrationUser)
        assertNull(config.migrationPassword)
    }

    @Test
    fun `migration credentials are accepted when both are set`() {
        val config = DatabaseConfig(
            jdbcUrl = "jdbc:h2:mem:cfg",
            user = "app",
            password = "pw1",
            migrationUser = "mig",
            migrationPassword = "pw2",
        )
        assertEquals("mig", config.migrationUser)
        assertEquals("pw2", config.migrationPassword)
    }

    @Test
    fun `migration user without migration password is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            DatabaseConfig(jdbcUrl = "jdbc:h2:mem:cfg", user = "app", password = "pw1", migrationUser = "mig")
        }
    }

    @Test
    fun `migration password without migration user is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            DatabaseConfig(jdbcUrl = "jdbc:h2:mem:cfg", user = "app", password = "pw1", migrationPassword = "pw2")
        }
    }

    @Test
    fun `toString masks both passwords`() {
        val config = DatabaseConfig(
            jdbcUrl = "jdbc:h2:mem:cfg",
            user = "app",
            password = "pw1",
            migrationUser = "mig",
            migrationPassword = "pw2",
        )
        val text = config.toString()
        assertTrue("password=***" in text)
        assertTrue("migrationPassword=***" in text)
        assertFalse("pw1" in text)
        assertFalse("pw2" in text)
    }

    @Test
    fun `lease ttl must be positive`() {
        assertFailsWith<IllegalArgumentException> { LeaseConfig(ttl = Duration.ZERO, grace = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { LeaseConfig(ttl = Duration.ofSeconds(-1), grace = Duration.ZERO) }
    }

    @Test
    fun `lease grace may be zero but not negative`() {
        val config = LeaseConfig(ttl = Duration.ofSeconds(30), grace = Duration.ZERO)
        assertEquals(Duration.ZERO, config.grace)
        assertFailsWith<IllegalArgumentException> { LeaseConfig(ttl = Duration.ofSeconds(30), grace = Duration.ofSeconds(-1)) }
    }
}
