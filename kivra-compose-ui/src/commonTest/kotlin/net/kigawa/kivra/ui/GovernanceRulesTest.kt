package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyPerm
import kotlin.test.Test
import kotlin.test.assertEquals

class GovernanceRulesTest {

    private fun perm(resource: String, vararg actions: String) = ApiHierarchyPerm(resource, actions.toList())

    @Test
    fun bindSummaryCountsEachKind() {
        assertEquals("Domain 2 · Scoped 1 · Exec 0", bindSummaryText(2, 1, 0))
    }

    @Test
    fun matrixMergesDomainAndScopedByResource() {
        val rows = permMatrixRows(
            domain = listOf(perm("Git", "Read", "Write"), perm("K8s", "Read")),
            scoped = listOf(perm("Git", "Read")),
        )
        assertEquals(listOf("Git", "K8s"), rows.map { it.resource })
        assertEquals(listOf("Read", "Write"), rows[0].domainActions)
        assertEquals(listOf("Read"), rows[0].scopedActions)
        assertEquals(emptyList(), rows[1].scopedActions)
    }

    @Test
    fun emptyActionsShowADash() {
        assertEquals("—", permActionsText(emptyList()))
        assertEquals("Read, Write", permActionsText(listOf("Read", "Write")))
    }

    @Test
    fun revisionConsistencyNeedsTheCurrentValue() {
        assertEquals("一致", revisionConsistencyText(3, 3))
        assertEquals("不一致（競合の可能性）", revisionConsistencyText(3, 4))
        assertEquals("取得できません", revisionConsistencyText(3, null))
    }

    @Test
    fun diffRowsShowCurrentAndNew() {
        val rows = modificationDiffRows("name", "old", "new").associate { it.label to it.value }
        assertEquals("name", rows["対象パス"])
        assertEquals("old", rows["現在値"])
        assertEquals("new", rows["新値"])
        assertEquals("取得できません", modificationDiffRows("status", null, "ACTIVE").associate { it.label to it.value }["現在値"])
    }
}
