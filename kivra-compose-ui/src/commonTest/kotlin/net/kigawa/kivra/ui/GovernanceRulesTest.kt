package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class GovernanceRulesTest {

    @Test
    fun revisionConsistencyNeedsTheCurrentValue() {
        assertEquals("一致", revisionConsistencyText(3, 3))
        assertEquals("不一致（競合の可能性）", revisionConsistencyText(3, 4))
        assertEquals("取得できません", revisionConsistencyText(3, null))
    }
}
