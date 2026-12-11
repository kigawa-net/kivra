package net.kigawa.kivra.db

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import net.kigawa.kivra.auth.AssigneeAccess
import net.kigawa.kivra.auth.Role

private const val ALICE = "5:oidc:alice"
private const val BOB = "3:oidc:bob"
private const val ADMIN_KEY = "6:oidc:root"

/** The lookup over the assignee repository (ADR 0020) on H2 (MariaDB with `KIVRA_TEST_DB=mariadb`). The repository is final, so it is not faked. */
class AssigneeStoreLookupTest {

    private val db = TestDb()
    private val repo = SelfDevAssigneeRepository(db.database)
    private val lookup = AssigneeStoreLookup(repo)

    @AfterTest
    fun close() = db.close()

    /** Creates an assignee of [role] and binds [ownerKey] to it. Returns the assignee id. */
    private fun bound(role: AssigneeRole, ownerKey: String): String {
        val id = assertIs<AssigneeResult.Moved<Assignee>>(repo.create("member-${role.name}", role, ADMIN_KEY)).value.assigneeId
        if (role == AssigneeRole.AI_APPROVER) {
            bindToAiApproverForTest(db, id, ownerKey)
        } else {
            assertIs<AssigneeResult.Moved<Unit>>(repo.bindMember(id, ownerKey, ADMIN_KEY))
        }
        return id
    }

    @Test
    fun `each assignee role maps onto the service role`() {
        val expected = mapOf(
            AssigneeRole.ADMIN to Role.ADMIN,
            AssigneeRole.OPERATOR to Role.OPERATOR,
            AssigneeRole.APPROVER to Role.APPROVER,
            AssigneeRole.AI to Role.AI,
            AssigneeRole.VIEWER to Role.VIEWER,
            AssigneeRole.AI_APPROVER to Role.AI_APPROVER,
        )
        for ((role, serviceRole) in expected) {
            val key = "5:oidc:${role.name.lowercase()}"
            val id = bound(role, key)
            assertEquals(AssigneeAccess(serviceRole, true, id), lookup.accessOf(key), "role $role")
        }
    }

    @Test
    fun `an ACTIVE assignee is active and a DISABLED one is not`() {
        val id = bound(AssigneeRole.OPERATOR, ALICE)
        assertEquals(true, lookup.accessOf(ALICE)?.active)

        assertIs<AssigneeResult.Moved<Assignee>>(repo.setState(id, AssigneeState.DISABLED, repo.find(id)!!.version, ADMIN_KEY))
        assertEquals(AssigneeAccess(Role.OPERATOR, false, id), lookup.accessOf(ALICE))
    }

    @Test
    fun `an owner key bound to no assignee gives null`() {
        bound(AssigneeRole.ADMIN, ALICE)
        assertNull(lookup.accessOf(BOB))
    }

    @Test
    fun `the assignee id is the one of the assignee the owner key is bound to`() {
        val other = bound(AssigneeRole.VIEWER, BOB)
        val id = bound(AssigneeRole.APPROVER, ALICE)
        assertEquals(id, lookup.accessOf(ALICE)?.assigneeId)
        assertEquals(other, lookup.accessOf(BOB)?.assigneeId)
    }
}
