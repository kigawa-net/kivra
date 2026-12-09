package net.kigawa.kivra.permission

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PermissionAssignmentTest {

    private val read = ExecPerm("activity", "read")
    private val write = ExecPerm("activity", "write")
    private val delete = ExecPerm("activity", "delete")

    private val domainAll = BindPerm.Domain(setOf(read, write, delete))
    private val scopedReadWrite = BindPerm.Scoped(setOf(read, write))
    private val scopedRead = BindPerm.Scoped(setOf(read))

    @Test
    fun assignableRefusesPermissionOutsideHeldRange() {
        assertFalse(assignable(scopedRead, write))
        assertTrue(assignable(scopedReadWrite, write))
    }

    @Test
    fun grantFailsWhenGranterDoesNotHoldPermission() {
        assertTrue(grant(domainAll, write, scopedRead).isFailure)
    }

    @Test
    fun bindCannotBeUsedAsExec() {
        assertTrue(useBindAsExec(domainAll).isFailure)
        assertTrue(useBindAsExec(scopedReadWrite).isFailure)
    }

    @Test
    fun domainCannotBecomeScoped() {
        assertTrue(scopeFromDomain(domainAll).isFailure)
    }

    @Test
    fun grantRecordsGranter() {
        val holder = BindPerm.Domain(setOf(read))

        val granted = grant(holder, read, domainAll).getOrThrow()

        assertEquals(Grant(holder, read, domainAll), granted)
        assertEquals(domainAll, granted.granter)
    }

    @Test
    fun deleteIsNotInheritedByChildActivityOrItsDescendants() {
        // Activity A: the domain binding holds delete, but its scoped binding holds only read and write.
        assertTrue(assignable(domainAll, delete))
        assertFalse(assignable(scopedReadWrite, delete))

        // Child activity B, Order A, and Task A each sit below the one before them.
        // Each receives read and write from the scoped binding above it, and never delete.
        var granter: BindPerm = scopedReadWrite
        for (name in listOf("child activity B", "order A", "task A")) {
            val holder = BindPerm.Scoped(setOf(read, write))
            assertTrue(grant(holder, read, granter).isSuccess, name)
            assertTrue(grant(holder, write, granter).isSuccess, name)
            assertTrue(grant(holder, delete, granter).isFailure, name)
            granter = holder
        }
    }
}
