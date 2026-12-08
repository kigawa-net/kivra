package net.kigawa.kivra.agent

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import net.kigawa.kivra.exkes.ExecutionType

/**
 * AgentProfile validation and parse tests.
 */
class AgentProfileTest {

    private val valid = AgentProfile(name = "developer", version = "1", templateId = "tpl-dev")

    @Test
    fun `rejects blank name`() {
        assertFailsWith<IllegalArgumentException> { valid.copy(name = " ") }
    }

    @Test
    fun `rejects blank version`() {
        assertFailsWith<IllegalArgumentException> { valid.copy(version = "") }
    }

    @Test
    fun `rejects blank templateId`() {
        assertFailsWith<IllegalArgumentException> { valid.copy(templateId = " ") }
    }

    @Test
    fun `rejects unknown executionType`() {
        assertFailsWith<IllegalArgumentException> { valid.copy(executionType = "UNKNOWN") }
    }

    @Test
    fun `rejects zero and negative timeoutSeconds`() {
        assertFailsWith<IllegalArgumentException> { valid.copy(timeoutSeconds = 0) }
        assertFailsWith<IllegalArgumentException> { valid.copy(timeoutSeconds = -1) }
    }

    @Test
    fun `allows null timeoutSeconds`() {
        assertNull(valid.copy(timeoutSeconds = null).timeoutSeconds)
    }

    @Test
    fun `ref is name at version`() {
        assertEquals("developer@1", valid.ref)
    }

    @Test
    fun `type matches executionType and defaults to AGENT`() {
        assertEquals("AGENT", valid.executionType)
        assertEquals(ExecutionType.AGENT, valid.type)
        assertEquals(ExecutionType.COMMAND, valid.copy(executionType = "COMMAND").type)
    }

    @Test
    fun `timeout is a Duration of timeoutSeconds or null`() {
        assertEquals(Duration.ofSeconds(90), valid.copy(timeoutSeconds = 90).timeout)
        assertNull(valid.timeout)
    }

    @Test
    fun `parse restores a valid profile`() {
        val text = """{"name":"developer","version":"2","role":"reviewer","templateId":"tpl-rev","executionType":"SYSTEM","timeoutSeconds":60}"""

        val profile = AgentProfile.parse(text)

        assertEquals(
            AgentProfile(
                name = "developer",
                version = "2",
                role = "reviewer",
                templateId = "tpl-rev",
                executionType = "SYSTEM",
                timeoutSeconds = 60,
            ),
            profile,
        )
    }

    @Test
    fun `encodeToString and parse round-trip`() {
        val profile = valid.copy(commandJson = "{}", agentConfigJson = "{}", timeoutSeconds = 30)
        val text = Json.encodeToString(AgentProfile.serializer(), profile)

        assertEquals(profile, AgentProfile.parse(text))
    }

    @Test
    fun `parse accepts a matching pinned version`() {
        val text = """{"name":"developer","version":"3","templateId":"tpl-dev"}"""

        assertEquals("3", AgentProfile.parse(text, pinnedVersion = "3").version)
    }

    @Test
    fun `parse rejects a mismatched pinned version`() {
        val text = """{"name":"developer","version":"3","templateId":"tpl-dev"}"""

        assertFailsWith<IllegalArgumentException> { AgentProfile.parse(text, pinnedVersion = "4") }
    }

    @Test
    fun `parse rejects unknown fields`() {
        val text = """{"name":"developer","version":"1","templateId":"tpl-dev","unknownField":true}"""

        assertFailsWith<SerializationException> { AgentProfile.parse(text) }
    }
}
