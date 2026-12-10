package net.kigawa.kivra.orchestrator

import kotlin.test.*

class KillSwitchTest {
    @Test
    fun `initial state is OFF with no restrictions`() {
        val killSwitch = KillSwitch()
        assertEquals(KillSwitchState.OFF, killSwitch.currentState)
        assertFalse(killSwitch.shouldBlockAdmission)
        assertFalse(killSwitch.shouldStopAll)
    }

    @Test
    fun `STOP_NEW blocks admission only`() {
        val killSwitch = KillSwitch()
        killSwitch.activate(KillSwitchState.STOP_NEW)
        assertEquals(KillSwitchState.STOP_NEW, killSwitch.currentState)
        assertTrue(killSwitch.shouldBlockAdmission)
        assertFalse(killSwitch.shouldStopAll)
    }

    @Test
    fun `STOP_ALL blocks admission and stops all runs`() {
        val killSwitch = KillSwitch()
        killSwitch.activate(KillSwitchState.STOP_ALL)
        assertEquals(KillSwitchState.STOP_ALL, killSwitch.currentState)
        assertTrue(killSwitch.shouldBlockAdmission)
        assertTrue(killSwitch.shouldStopAll)
    }

    @Test
    fun `STOP_NEW can be overwritten by STOP_ALL`() {
        val killSwitch = KillSwitch()
        killSwitch.activate(KillSwitchState.STOP_NEW)
        killSwitch.activate(KillSwitchState.STOP_ALL)
        assertEquals(KillSwitchState.STOP_ALL, killSwitch.currentState)
        assertTrue(killSwitch.shouldBlockAdmission)
        assertTrue(killSwitch.shouldStopAll)
    }

    @Test
    fun `activating OFF is rejected and points to deactivate`() {
        val killSwitch = KillSwitch()
        val error = assertFailsWith<IllegalArgumentException> {
            killSwitch.activate(KillSwitchState.OFF)
        }
        assertTrue(error.message.orEmpty().contains("deactivate()"), error.message)
        assertEquals(KillSwitchState.OFF, killSwitch.currentState)
    }

    @Test
    fun `deactivate returns STOP_ALL to OFF`() {
        val killSwitch = KillSwitch(KillSwitchState.STOP_ALL)
        killSwitch.deactivate()
        assertEquals(KillSwitchState.OFF, killSwitch.currentState)
        assertFalse(killSwitch.shouldBlockAdmission)
        assertFalse(killSwitch.shouldStopAll)
    }

    @Test
    fun `deactivate returns STOP_NEW to OFF`() {
        val killSwitch = KillSwitch(KillSwitchState.STOP_NEW)
        killSwitch.deactivate()
        assertEquals(KillSwitchState.OFF, killSwitch.currentState)
        assertFalse(killSwitch.shouldBlockAdmission)
        assertFalse(killSwitch.shouldStopAll)
    }

    @Test
    fun `deactivate while already OFF completes normally`() {
        val killSwitch = KillSwitch()
        killSwitch.deactivate()
        assertEquals(KillSwitchState.OFF, killSwitch.currentState)
        assertFalse(killSwitch.shouldBlockAdmission)
        assertFalse(killSwitch.shouldStopAll)
    }

    @Test
    fun `missing, empty, blank, or invalid env value yields OFF`() {
        val envs = listOf(
            emptyMap(),
            mapOf("KIVRA_ORCHESTRATOR_KILL_SWITCH" to ""),
            mapOf("KIVRA_ORCHESTRATOR_KILL_SWITCH" to "   "),
            mapOf("KIVRA_ORCHESTRATOR_KILL_SWITCH" to "yes"),
            mapOf("KIVRA_ORCHESTRATOR_KILL_SWITCH" to "stop"),
        )
        for (env in envs) {
            assertEquals(KillSwitchState.OFF, KillSwitch.initialStateFromEnv(env), env.toString())
        }
    }

    @Test
    fun `stop_new and stop_all env values are case-insensitive`() {
        val variants = mapOf(
            "stop_new" to KillSwitchState.STOP_NEW,
            "STOP_NEW" to KillSwitchState.STOP_NEW,
            "Stop_New" to KillSwitchState.STOP_NEW,
            "stop_all" to KillSwitchState.STOP_ALL,
            "STOP_ALL" to KillSwitchState.STOP_ALL,
            "Stop_All" to KillSwitchState.STOP_ALL,
        )
        for ((value, expected) in variants) {
            val env = mapOf("KIVRA_ORCHESTRATOR_KILL_SWITCH" to value)
            assertEquals(expected, KillSwitch.initialStateFromEnv(env), value)
        }
    }
}
