package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 権限の利用可否 (仕様判断 #6、2026-12-19 確定: 失効後は新規の権限利用を拒否する)。
 *
 * 保持している Exec Perm が要求を覆うときだけ許可し、失効の巻き戻し直後から拒否する (fail-closed)。
 */
class PermUseTest {
    private val read = ExecPerm(ResourceRef("repo"), setOf("read"))
    private val write = ExecPerm(ResourceRef("repo"), setOf("write"))
    private val delete = ExecPerm(ResourceRef("repo"), setOf("delete"))

    private fun task(id: String, order: String, exec: Set<ExecPerm>) = Task(
        id = TaskId(id),
        orderId = OrderId(order),
        parentId = null,
        title = id,
        description = "",
        execPerms = exec,
        revision = 0,
        status = TaskStatus.PENDING,
    )

    private fun order(id: String, activity: String, domain: Set<ExecPerm>) = Order(
        id = OrderId(id),
        activityId = ActivityId(activity),
        parentId = null,
        title = id,
        description = "",
        acceptanceCriteria = emptyList(),
        domainBindPerms = setOf(DomainBindPerm(domain)),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = OrderStatus.OPEN,
    )

    @Test
    fun `held exec perms may be used and others are refused`() {
        val holder = task("t", "o", setOf(read, write))
        assertEquals(allowed(), checkExecPermUse(holder, setOf(read)))
        assertEquals(allowed(), checkExecPermUse(holder, setOf(read, write)))
        assertEquals(allowed(), checkExecPermUse(holder, emptySet()))
        // 保持していない操作は fail-closed で拒否する。
        assertEquals(refused(Refusal.EXCEEDS_HELD_PERMS), checkExecPermUse(holder, setOf(delete)))
        assertEquals(refused(Refusal.EXCEEDS_HELD_PERMS), checkExecPermUse(holder, setOf(read, delete)))
        // 同じ resource でも action が違えば拒否する。
        assertEquals(
            refused(Refusal.EXCEEDS_HELD_PERMS),
            checkExecPermUse(task("t2", "o", setOf(read)), setOf(write)),
        )
    }

    @Test
    fun `revocation refuses a new permission use immediately`() {
        val activities = InMemoryActivityStore()
        val orders = InMemoryOrderStore()
        val tasks = InMemoryTaskStore()
        val bindings = InMemoryBindingStore()
        val permissions = PermissionManager(bindings)
        val service = RevocationService(permissions, activities, orders, tasks)
        orders.put(order("o", "root", setOf(read, write)))
        val taskMgr = TaskManager(orders, tasks, bindings)
        assertEquals(allowed(), taskMgr.create(orders.get(OrderId("o"))!!, task("t", "o", setOf(read))))

        val before = tasks.get(TaskId("t"))!!
        assertEquals(allowed(), checkExecPermUse(before, setOf(read)), "the task may use what it holds")

        // 失効の巻き戻しは Task の保持集合から該当 Perm をその場で取り除く。
        val result = service.revoke(EntityRef.Order(OrderId("o")), EntityRef.Task(TaskId("t")))
        assertEquals(1, result.revoked.size)

        val after = tasks.get(TaskId("t"))!!
        assertEquals(emptySet(), after.execPerms)
        assertEquals(
            refused(Refusal.EXCEEDS_HELD_PERMS),
            checkExecPermUse(after, setOf(read)),
            "a revoked permission cannot be used for a new operation",
        )
    }
}
