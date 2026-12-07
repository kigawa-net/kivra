package net.kigawa.kivra.agent

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.slf4j.Logger as SlfLogger

/**
 * The allowlist refresh log (ADR 0010 追補 9-1). An operator reads the size to see that a registered account was picked up, and
 * nothing here may ever carry an id: the size is the whole message.
 */
class ClaudeAccountRefreshTest {
    private fun captureLogs(block: suspend () -> Unit): List<ILoggingEvent> {
        val root = LoggerFactory.getLogger(SlfLogger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.context = root.loggerContext; it.start(); root.addAppender(it) }
        try {
            runBlocking { block() }
        } finally {
            root.detachAppender(appender)
        }
        return appender.list
    }

    private fun client(ids: String): KivraAgentClient {
        val recorded = synchronizedList()
        return KivraAgentClient(fakeKivraHttp(recorded) { Canned(200, """{"ids":$ids}""") }, KIVRA_BASE, FixedTokens())
    }

    @Test
    fun aChangedSetIsLoggedAsItsSizeAndNeverAsAnId() {
        val allowlist = ClaudeAccountAllowlist(refreshable = true)
        val events = captureLogs { refreshClaudeAccounts(client("""["repo-a","repo-b"]"""), allowlist, logger) }

        val messages = events.map { it.formattedMessage }
        assertTrue(messages.any { it == "claude account allowlist refreshed; size=2" }, messages.toString())
        assertEquals(setOf("repo-a", "repo-b"), allowlist.toSet())
        assertTrue(messages.none { it.contains("repo-a") || it.contains("repo-b") }, messages.toString())
    }

    @Test
    fun anUnchangedSetLogsNothing() {
        val allowlist = ClaudeAccountAllowlist(refreshable = true)
        runBlocking { refreshClaudeAccounts(client("""["repo-a"]"""), allowlist, logger) }

        val events = captureLogs { refreshClaudeAccounts(client("""["repo-a"]"""), allowlist, logger) }
        assertTrue(events.none { it.formattedMessage.contains("allowlist refreshed") }, events.toString())
        assertEquals(setOf("repo-a"), allowlist.toSet())
    }

    @Test
    fun aFailedFetchKeepsTheSetAndLogsOneFixedMessage() {
        val allowlist = ClaudeAccountAllowlist(refreshable = true)
        runBlocking { refreshClaudeAccounts(client("""["repo-a"]"""), allowlist, logger) }

        val recorded = synchronizedList()
        val broken = KivraAgentClient(fakeKivraHttp(recorded) { Canned(500, "detail") }, KIVRA_BASE, FixedTokens())
        val events = captureLogs { refreshClaudeAccounts(broken, allowlist, logger) }

        assertEquals(listOf("claude account allowlist refresh failed; keeping the previous set"), events.map { it.formattedMessage })
        assertEquals(setOf("repo-a"), allowlist.toSet())
    }

    @Test
    fun anInvalidIdIsRefusedAndThePreviousSetStands() {
        val allowlist = ClaudeAccountAllowlist(refreshable = true)
        runBlocking { refreshClaudeAccounts(client("""["repo-a"]"""), allowlist, logger) }

        val events = captureLogs { refreshClaudeAccounts(client("""["repo-a","BAD/ID"]"""), allowlist, logger) }

        assertEquals(listOf("claude account refresh refused; keeping the previous set"), events.map { it.formattedMessage })
        assertEquals(setOf("repo-a"), allowlist.toSet())
        assertFalse(events.any { it.formattedMessage.contains("BAD") }, events.toString())
    }

    private val logger = LoggerFactory.getLogger("claudeAccountRefreshTest")
}
