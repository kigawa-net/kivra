package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PermissionManagerTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))
    private val delete = ExecPerm(ResourceRef("repo"), setOf("delete"))

    private fun holder(domain: Set<ExecPerm>, scoped: Set<ExecPerm>) = object : BindPermHolder {
        override val domainBindPerms = setOf(DomainBindPerm(domain))
        override val scopedBindPerms = setOf(ScopedBindPerm(scoped))
    }

    private val a = EntityRef.Activity(ActivityId("a"))
    private val b = EntityRef.Activity(ActivityId("b"))
    private val c = EntityRef.Activity(ActivityId("c"))

    @Test
    fun `grant records only in-range assignments`() {
        val mgr = PermissionManager(InMemoryBindingStore())
        val granter = holder(setOf(read, write, delete), setOf(read, write))

        assertEquals(
            allowed(),
            mgr.grant(granter, a, b, BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read)),
        )
        assertEquals(
            refused(Refusal.EXCEEDS_HELD_PERMS),
            mgr.grant(granter, a, b, BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(delete)),
        )
        val recorded = mgr.bindingsFor(b)
        assertEquals(1, recorded.size)
        assertEquals(setOf(read), recorded.single().perms)
        assertEquals(BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, recorded.single().assignment)
    }

    @Test
    fun `revoke cascades to derived bindings`() {
        val mgr = PermissionManager(InMemoryBindingStore())
        val granter = holder(setOf(read, write), setOf(read, write))

        // a -> b (read, write), b -> c (read): c は b 経由の派生
        assertEquals(allowed(), mgr.grant(granter, a, b, BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read, write)))
        assertEquals(allowed(), mgr.grant(granter, b, c, BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read)))

        assertEquals(2, mgr.revoke(a, b))
        assertTrue(mgr.bindingsFor(b).isEmpty())
        assertTrue(mgr.bindingsFor(c).isEmpty())
    }

    @Test
    fun `revoke keeps unrelated bindings and returns zero when absent`() {
        val mgr = PermissionManager(InMemoryBindingStore())
        val granter = holder(setOf(read, write), setOf(read, write))

        mgr.grant(granter, a, b, BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read))
        mgr.grant(granter, a, c, BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read))

        assertEquals(0, mgr.revoke(a, EntityRef.Activity(ActivityId("missing"))))
        assertEquals(1, mgr.revoke(a, b))
        assertEquals(1, mgr.bindingsFor(c).size)
    }
}
