package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RevocationTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))
    private val delete = ExecPerm(ResourceRef("repo"), setOf("delete"))

    private fun holder(domain: Set<ExecPerm>, scoped: Set<ExecPerm>) = object : BindPermHolder {
        override val domainBindPerms = setOf(DomainBindPerm(domain))
        override val scopedBindPerms = setOf(ScopedBindPerm(scoped))
    }

    private fun activity(id: String, parent: String? = null, scoped: Set<ExecPerm> = setOf(read, write)) = Activity(
        id = ActivityId(id),
        parentId = parent?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(setOf(read, write, delete))),
        scopedBindPerms = setOf(ScopedBindPerm(scoped)),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )

    @Test
    fun `revoke strips cascaded perms from entities and bumps revision`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        activities.put(activity("a"))
        activities.put(activity("b", parent = "a"))
        val permissions = PermissionManager(InMemoryBindingStore())
        val service = RevocationService(permissions, activities, orders, tasks)
        val granter = holder(setOf(read, write, delete), setOf(read, write))

        assertEquals(allowed(), permissions.grant(granter, EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b")), BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read, write)))
        assertEquals(allowed(), permissions.grant(holder(setOf(read, write), setOf(read, write)), EntityRef.Activity(ActivityId("b")), EntityRef.Activity(ActivityId("missing-task-target")), BindAssignment.ACTIVITY_TO_CHILD_DOMAIN, setOf(read)))

        val result = service.revoke(EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b")))
        assertEquals(2, result.revoked.size, "a->b and the derived b->missing are both removed")
        assertEquals(listOf(EntityRef.Activity(ActivityId("b"))), result.stripped, "the missing target has nothing to strip")
        val stripped = activities.get(ActivityId("b"))!!
        assertEquals(setOf(DomainBindPerm(setOf(delete))), stripped.domainBindPerms)
        assertTrue(stripped.scopedBindPerms.isEmpty(), "emptied bind entries are pruned")
        assertEquals(1, stripped.revision)
    }

    @Test
    fun `revoke with nothing recorded changes nothing`() {
        val service = RevocationService(
            PermissionManager(InMemoryBindingStore()),
            InMemoryActivityStore(), InMemoryOrderStore(), InMemoryTaskStore(),
        )
        val result = service.revoke(EntityRef.Activity(ActivityId("a")), EntityRef.Activity(ActivityId("b")))
        assertTrue(result.revoked.isEmpty())
        assertTrue(result.stripped.isEmpty())
    }
}
