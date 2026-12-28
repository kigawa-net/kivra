package net.kigawa.kivra.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PermissionsTest {

    private val ai = "1:i:ai"
    private val approver = "1:i:root"
    private val human = "1:i:human"

    private class Fake(
        val map: Map<String, AssigneeAccess> = emptyMap(),
        val fail: Boolean = false,
    ) : AssigneeLookup {
        override fun accessOf(ownerKey: String): AssigneeAccess? {
            if (fail) throw IllegalStateException("db down")
            return map[ownerKey]
        }
    }

    private fun svc(
        mode: PermissionMode,
        lookup: AssigneeLookup? = Fake(),
        default: RolesDefault = RolesDefault.OPERATOR,
    ) = PermissionService(mode, default, ai, approver, lookup)

    private fun allowed(s: PermissionService, key: String, p: Permission, admin: Boolean = true, scopeOk: Boolean = true) =
        s.check(s.access(key, admin), p, scopeOk) == Decision.Allow

    // The plan's table, one row per permission, columns ADMIN OPERATOR APPROVER AI VIEWER AI_APPROVER.
    private val table: Map<Permission, String> = mapOf(
        Permission.READ to "YYYYYY",
        Permission.READ_TEXT to "YYNNNN",
        Permission.ORDER_MANAGE to "YYNNNN",
        Permission.ORDER_ASSIGN to "YYNNNN",
        Permission.STOP_REQUEST to "YYYYNN",
        Permission.STOP_DECIDE to "YNYNNN",
        Permission.GOAL_WRITE to "YYNNNN",
        Permission.SPEND_START to "YYNYNN",
        Permission.BUDGET_OVERRIDE to "YYNNNN",
        Permission.ASSIGNEE_MANAGE to "YNNNNN",
        Permission.STOP_DECIDE_AUTO to "NNNNNY",
        Permission.REQUEST_SUBMIT to "YYNYNN",
        Permission.REQUEST_DECIDE to "YNYNNN",
        Permission.PRIVILEGED_MODE to "YNNNNN",
    )

    @Test
    fun `the table matches the plan for every role and permission`() {
        val roles = listOf(Role.ADMIN, Role.OPERATOR, Role.APPROVER, Role.AI, Role.VIEWER, Role.AI_APPROVER)
        assertEquals(Permission.entries.toSet(), table.keys)
        for ((p, row) in table) for ((i, r) in roles.withIndex()) {
            assertEquals(row[i] == 'Y', p in ROLE_PERMISSIONS.getValue(r), "$r $p")
        }
        assertEquals(roles.toSet(), ROLE_PERMISSIONS.keys)
    }

    @Test
    fun `admin and approver can decide a stop, and no other role can`() {
        assertTrue(Permission.STOP_DECIDE in ROLE_PERMISSIONS.getValue(Role.ADMIN))
        for (r in listOf(Role.OPERATOR, Role.AI, Role.VIEWER, Role.AI_APPROVER)) assertFalse(Permission.STOP_DECIDE in ROLE_PERMISSIONS.getValue(r), "$r")
        assertEquals(
            setOf(Permission.READ, Permission.STOP_REQUEST, Permission.STOP_DECIDE, Permission.REQUEST_DECIDE),
            ROLE_PERMISSIONS.getValue(Role.APPROVER),
        )
    }

    @Test
    fun `only AI_APPROVER has STOP_DECIDE_AUTO and it holds that and READ only`() {
        for (r in Role.entries) {
            assertEquals(r == Role.AI_APPROVER, Permission.STOP_DECIDE_AUTO in ROLE_PERMISSIONS.getValue(r), "$r")
        }
        assertEquals(setOf(Permission.STOP_DECIDE_AUTO, Permission.READ), ROLE_PERMISSIONS.getValue(Role.AI_APPROVER))
    }

    // ---- OFF parity: today's decisions ----

    @Test
    fun `off reproduces today's rules for the AI principal`() {
        val s = svc(PermissionMode.OFF)
        for (p in listOf(Permission.ORDER_MANAGE, Permission.STOP_DECIDE, Permission.GOAL_WRITE, Permission.ASSIGNEE_MANAGE)) {
            assertFalse(allowed(s, ai, p), "$p")
        }
        for (p in listOf(Permission.READ, Permission.STOP_REQUEST)) assertTrue(allowed(s, ai, p), "$p")
        // The known gap: the AI may start a run, use the Task API and release a budget today, so OFF keeps that.
        assertTrue(allowed(s, ai, Permission.SPEND_START))
        assertTrue(allowed(s, ai, Permission.BUDGET_OVERRIDE))
        assertEquals(Role.AI, s.access(ai, true).role)
    }

    @Test
    fun `off reproduces today's rules for the root approver and other operators`() {
        val s = svc(PermissionMode.OFF)
        // STOP_DECIDE_AUTO belongs to AI_APPROVER only (ADR 0021): OFF, which reproduces today's rules, grants it to nobody.
        val approverAllowed = Permission.entries - Permission.ASSIGNEE_MANAGE - Permission.STOP_DECIDE_AUTO
        for (p in Permission.entries) {
            assertEquals(p in approverAllowed, allowed(s, approver, p), "approver $p")
            val human = p != Permission.STOP_DECIDE && p != Permission.ASSIGNEE_MANAGE && p != Permission.STOP_DECIDE_AUTO &&
                p != Permission.REQUEST_DECIDE
            assertEquals(human, allowed(s, this.human, p), "operator $p")
        }
    }

    @Test
    fun `off ignores the assignee store and denies a caller who is not an operator`() {
        val s = svc(PermissionMode.OFF, Fake(fail = true))
        assertTrue(allowed(s, human, Permission.GOAL_WRITE))
        for (p in Permission.entries) {
            assertFalse(allowed(s, human, p, admin = false), "$p")
            assertFalse(allowed(s, ai, p, admin = false), "$p")
        }
    }

    @Test
    fun `off applies the scope intersection`() {
        val s = svc(PermissionMode.OFF)
        assertEquals(Decision.Deny(DENY_SCOPE), s.check(s.access(human, true), Permission.READ, scopeOk = false))
    }

    // ---- SHADOW ----

    @Test
    fun `shadow computes like enforce and marks the denial as would-deny`() {
        val map = mapOf(human to AssigneeAccess(Role.VIEWER, true))
        val shadow = svc(PermissionMode.SHADOW, Fake(map))
        val enforce = svc(PermissionMode.ENFORCE, Fake(map))
        for (p in Permission.entries) {
            val a = shadow.check(shadow.access(human, true), p)
            val b = enforce.check(enforce.access(human, true), p)
            when (b) {
                Decision.Allow -> assertEquals(Decision.Allow, a)
                is Decision.Deny -> {
                    assertEquals(Decision.Deny(b.code, wouldDeny = true), a)
                    assertFalse(b.wouldDeny)
                }
            }
        }
        // legacy remains available to the caller that acts on today's rules while shadowing.
        assertEquals(Role.OPERATOR, shadow.legacyAccess(human, true).role)
    }

    // ---- ENFORCE ----

    @Test
    fun `enforce applies the table to each assigned role`() {
        for (role in Role.entries) {
            val s = svc(PermissionMode.ENFORCE, Fake(mapOf(human to AssigneeAccess(role, true))))
            val access = s.access(human, true)
            assertEquals(AccessSource.ASSIGNEE, access.source)
            for (p in Permission.entries) assertEquals(p in ROLE_PERMISSIONS.getValue(role), allowed(s, human, p), "$role $p")
        }
    }

    @Test
    fun `enforce with no assignee uses the default`() {
        val op = svc(PermissionMode.ENFORCE, default = RolesDefault.OPERATOR)
        assertEquals(Role.OPERATOR, op.access(human, true).role)
        assertEquals(AccessSource.LEGACY_DEFAULT, op.access(human, true).source)
        // a caller without the admin role (member only) gets nothing, even with the operator default
        assertEquals(AccessSource.NONE, op.access(human, false).source)
        assertFalse(allowed(op, human, Permission.READ, admin = false))
        val none = svc(PermissionMode.ENFORCE, default = RolesDefault.NONE)
        assertEquals(null, none.access(human, true).role)
        assertEquals(Decision.Deny(DENY_NO_ROLE), none.check(none.access(human, true), Permission.READ))
    }

    @Test
    fun `enforce denies a disabled assignee`() {
        val s = svc(PermissionMode.ENFORCE, Fake(mapOf(human to AssigneeAccess(Role.ADMIN, false))))
        assertEquals(AccessSource.ASSIGNEE_DISABLED, s.access(human, true).source)
        for (p in Permission.entries) assertFalse(allowed(s, human, p))
    }

    @Test
    fun `the AI principal follows the store, and the env key grants nothing by itself`() {
        // bound to an ADMIN assignee: the store decides, ADMIN (the env key is the seed only)
        val s = svc(PermissionMode.ENFORCE, Fake(mapOf(ai to AssigneeAccess(Role.ADMIN, true))))
        val a = s.access(ai, true)
        assertEquals(Role.ADMIN, a.role)
        assertEquals(AccessSource.ASSIGNEE, a.source)
        assertTrue(allowed(s, ai, Permission.ORDER_MANAGE))
        // bound to an AI assignee: AI, from the store
        val s2 = svc(PermissionMode.ENFORCE, Fake(mapOf(ai to AssigneeAccess(Role.AI, true))))
        val a2 = s2.access(ai, true)
        assertEquals(Role.AI, a2.role)
        assertEquals(AccessSource.ASSIGNEE, a2.source)
        assertFalse(allowed(s2, ai, Permission.ORDER_MANAGE))
        assertFalse(allowed(s2, ai, Permission.BUDGET_OVERRIDE))
        assertTrue(allowed(s2, ai, Permission.SPEND_START))
        // disabled: refused like any disabled assignee
        assertEquals(
            AccessSource.ASSIGNEE_DISABLED,
            svc(PermissionMode.ENFORCE, Fake(mapOf(ai to AssigneeAccess(Role.AI, false)))).access(ai, true).source,
        )
        // unbound: the default, like anyone else
        assertEquals(AccessSource.LEGACY_DEFAULT, svc(PermissionMode.ENFORCE, Fake()).access(ai, true).source)
    }

    @Test
    fun `a failing or missing store denies and does not fall back to the default`() {
        for (lookup in listOf(Fake(fail = true), null)) {
            val s = svc(PermissionMode.ENFORCE, lookup)
            val a = s.access(human, true)
            assertEquals(AccessSource.LOOKUP_FAILED, a.source)
            for (p in Permission.entries) assertFalse(allowed(s, human, p))
        }
        assertEquals(AccessSource.LOOKUP_FAILED, svc(PermissionMode.ENFORCE, Fake(fail = true)).access(ai, true).source)
    }

    @Test
    fun `the root approver has no special power in enforce`() {
        assertFalse(allowed(svc(PermissionMode.ENFORCE), approver, Permission.STOP_DECIDE))
        val s = svc(PermissionMode.ENFORCE, Fake(mapOf(approver to AssigneeAccess(Role.ADMIN, true))))
        assertTrue(allowed(s, approver, Permission.STOP_DECIDE))
    }

    @Test
    fun `scope is intersected with the role`() {
        val s = svc(PermissionMode.ENFORCE, Fake(mapOf(human to AssigneeAccess(Role.ADMIN, true))))
        assertEquals(Decision.Deny(DENY_SCOPE), s.check(s.access(human, true), Permission.READ, scopeOk = false))
        assertEquals(Decision.Allow, s.check(s.access(human, true), Permission.READ, scopeOk = true))
        val viewer = svc(PermissionMode.ENFORCE, Fake(mapOf(human to AssigneeAccess(Role.VIEWER, true))))
        assertEquals(Decision.Deny(DENY_PERMISSION), viewer.check(viewer.access(human, true), Permission.GOAL_WRITE, scopeOk = true))
    }

    @Test
    fun `the AI principal must differ from the root approver`() {
        assertFailsWith<IllegalArgumentException> { PermissionService(PermissionMode.OFF, RolesDefault.NONE, ai, ai, null) }
    }

    @Test
    fun `nothing identifying is printed`() {
        val a = svc(PermissionMode.ENFORCE).access(human, true)
        assertFalse(a.toString().contains("human"))
    }
}
