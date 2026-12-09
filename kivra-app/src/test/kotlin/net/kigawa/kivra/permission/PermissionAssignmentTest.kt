package net.kigawa.kivra.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PermissionAssignmentTest {
    private val read = ExecPerm("order", "read")
    private val delete = ExecPerm("order", "delete")

    private val granter = BindPerm.Domain(setOf(read))
    private val holder = BindPerm.Scoped(setOf(read))

    @Test
    fun `assignment outside the holder's range is refused`() {
        assertFalse(assignable(holder, delete))
        assertTrue(grant(holder, delete, granter).isFailure)
    }

    @Test
    fun `a BindPerm cannot be used as an ExecPerm`() {
        assertTrue(useBindAsExec(granter).isFailure)
        assertTrue(useBindAsExec(holder).isFailure)
    }

    @Test
    fun `a Domain binding never yields a Scoped binding`() {
        assertTrue(scopeFromDomain(granter).isFailure)
    }

    @Test
    fun `grant records the granter`() {
        val result = grant(holder, read, granter).getOrThrow()

        assertEquals(Grant(holder, read, granter), result)
        assertEquals(granter, result.granter)
    }
}
