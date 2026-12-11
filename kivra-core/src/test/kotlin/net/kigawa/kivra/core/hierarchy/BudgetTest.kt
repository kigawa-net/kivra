package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BudgetTest {
    private fun jpy(amount: Long) = Money(amount, "JPY")

    @Test
    fun `available subtracts allocations reservations and own consumption`() {
        // 上限 4000、割当 3200、自身の消費 480、予約 120 → 利用可能 200 (§6 の例)。
        assertEquals(jpy(200), availableBudget(jpy(4000), jpy(3200), jpy(120), jpy(480)))
    }

    @Test
    fun `available never goes negative`() {
        assertEquals(jpy(0), availableBudget(jpy(100), jpy(80), jpy(30), jpy(10)))
    }

    @Test
    fun `allocation within the parent limit only`() {
        assertTrue(canAllocate(jpy(6000), jpy(3200), jpy(2000)))
        assertFalse(canAllocate(jpy(6000), jpy(3200), jpy(2801)))
        assertTrue(canAllocate(jpy(6000), jpy(3200), jpy(2800)))
    }

    @Test
    fun `money refuses negative and mixed currency`() {
        assertFailsWith<IllegalArgumentException> { Money(-1) }
        assertFailsWith<IllegalArgumentException> { jpy(100).plus(Money(50, "USD")) }
        assertFailsWith<IllegalArgumentException> { jpy(100).minusOrRefuse(jpy(101)) }
    }

    @Test
    fun `budget needs a policy`() {
        assertFailsWith<IllegalArgumentException> {
            Budget(newBudgetId(), ActivityId("a"), jpy(1000), BudgetPeriod.MONTHLY, emptySet(), 0)
        }
    }
}
