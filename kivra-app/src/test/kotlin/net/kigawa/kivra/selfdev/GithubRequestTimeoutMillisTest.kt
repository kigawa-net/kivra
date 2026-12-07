package net.kigawa.kivra.selfdev

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GithubRequestTimeoutMillisTest {
    @Test
    fun `unset or blank keeps the default`() {
        assertEquals(DEFAULT_GITHUB_REQUEST_TIMEOUT_MILLIS, githubRequestTimeoutMillis(emptyMap()))
        assertEquals(DEFAULT_GITHUB_REQUEST_TIMEOUT_MILLIS, githubRequestTimeoutMillis(mapOf(ENV_GITHUB_REQUEST_TIMEOUT_MILLIS to "  ")))
    }

    @Test
    fun `a positive number is read and trimmed`() {
        assertEquals(120_000L, githubRequestTimeoutMillis(mapOf(ENV_GITHUB_REQUEST_TIMEOUT_MILLIS to " 120000 ")))
        assertEquals(1L, githubRequestTimeoutMillis(mapOf(ENV_GITHUB_REQUEST_TIMEOUT_MILLIS to "1")))
    }

    @Test
    fun `anything else fails the startup naming the variable only`() {
        for (bad in listOf("0", "-1", "abc", "12.5", "999999999999999999999")) {
            val e = assertFailsWith<IllegalStateException> { githubRequestTimeoutMillis(mapOf(ENV_GITHUB_REQUEST_TIMEOUT_MILLIS to bad)) }
            assertEquals(ENV_GITHUB_REQUEST_TIMEOUT_MILLIS, e.message?.substringBefore(" must"))
        }
    }
}
