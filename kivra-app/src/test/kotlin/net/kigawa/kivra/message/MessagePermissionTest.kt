package net.kigawa.kivra.message

import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.OrderId
import net.kigawa.kivra.core.hierarchy.TaskId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessagePermissionTest {
    private val a1 = EntityRef.Activity(ActivityId("A1"))
    private val a2 = EntityRef.Activity(ActivityId("A2"))
    private val o1 = EntityRef.Order(OrderId("O1"))
    private val o2 = EntityRef.Order(OrderId("O2"))
    private val o9 = EntityRef.Order(OrderId("O9"))
    private val t1 = EntityRef.Task(TaskId("T1"))
    private val t2 = EntityRef.Task(TaskId("T2"))
    private val t3 = EntityRef.Task(TaskId("T3"))

    /** O9 is deliberately missing from every map, so it has no known Activity or parent. */
    private val hierarchy = object : MessageHierarchy {
        private val activities = mapOf(o1 to a1, o2 to a2)
        private val parentOrders = mapOf(t1 to o1, t2 to o1, t3 to o2)
        private val parentTasks = mapOf(t2 to t1)

        override fun activityOf(order: EntityRef.Order) = activities[order]

        override fun parentOrderOf(task: EntityRef.Task) = parentOrders[task]

        override fun parentTaskOf(task: EntityRef.Task) = parentTasks[task]
    }

    private val entities = listOf(a1, a2, o1, o2, o9, t1, t2, t3)

    private fun send(sender: EntityRef, recipient: EntityRef) = canSend(sender, recipient, hierarchy)

    @Test
    fun `Activity may send to any Activity`() {
        assertTrue(send(a1, a1))
        assertTrue(send(a1, a2))
    }

    @Test
    fun `Activity may send to an Order of its own Activity only`() {
        assertTrue(send(a1, o1))
        assertFalse(send(a1, o2))
    }

    @Test
    fun `Activity may never send to a Task`() {
        assertFalse(send(a1, t1))
        assertFalse(send(a1, t2))
    }

    @Test
    fun `Order may send to the Activity it belongs to only`() {
        assertTrue(send(o1, a1))
        assertFalse(send(o1, a2))
    }

    @Test
    fun `Order may send to Orders of the same Activity only`() {
        assertTrue(send(o1, o1))
        assertFalse(send(o1, o2))
    }

    @Test
    fun `Order may send to its own child Tasks only`() {
        assertTrue(send(o1, t1))
        assertTrue(send(o1, t2))
        assertFalse(send(o1, t3))
    }

    @Test
    fun `Task may send to its parent Order only`() {
        assertTrue(send(t1, o1))
        assertTrue(send(t2, o1))
        assertFalse(send(t1, o2))
    }

    @Test
    fun `Task may never send to an Activity`() {
        assertFalse(send(t1, a1))
        assertFalse(send(t3, a2))
    }

    @Test
    fun `Task may send to a direct parent or child Task only`() {
        assertTrue(send(t1, t2))
        assertTrue(send(t2, t1))
        assertFalse(send(t1, t3))
        assertFalse(send(t1, t1))
    }

    @Test
    fun `an Order with no known Activity cannot send to or receive from Orders or Activities`() {
        assertFalse(send(o9, o1))
        assertFalse(send(o9, o9))
        assertFalse(send(o1, o9))
        assertFalse(send(o9, a1))
        assertFalse(send(a1, o9))
    }

    @Test
    fun `the full sender and recipient grid allows exactly the table's pairs`() {
        val allowed = setOf(
            a1 to a1, a1 to a2, a2 to a1, a2 to a2,
            a1 to o1, a2 to o2,
            o1 to a1, o2 to a2,
            o1 to o1, o2 to o2,
            o1 to t1, o1 to t2, o2 to t3,
            t1 to o1, t2 to o1, t3 to o2,
            t1 to t2, t2 to t1,
        )
        val actual = entities.flatMap { sender ->
            entities.filter { recipient -> send(sender, recipient) }.map { sender to it }
        }.toSet()

        assertEquals(18, allowed.size)
        assertEquals(allowed, actual)
    }
}
