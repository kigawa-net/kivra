package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyEntityRef
import net.kigawa.kivra.ui.api.ApiHierarchyModification
import net.kigawa.kivra.ui.api.ApiHierarchyPerm
import kotlin.test.Test
import kotlin.test.assertEquals

class GovernanceRulesTest {

    private fun perm(resource: String, vararg actions: String) = ApiHierarchyPerm(resource, actions.toList())

    private fun perm(resource: String, actions: List<String>, constraints: List<String>) =
        ApiHierarchyPerm(resource, actions, constraints)

    @Test
    fun coversMatchesResourceActionsAndConstraints() {
        val granted = listOf(perm("repo", listOf("read", "write"), listOf("branch=main")))
        assertEquals(true, permCovers(granted, perm("repo", listOf("read"), listOf("branch=main"))))
        assertEquals(true, permCovers(granted, perm("repo", listOf("read"), listOf("branch=main", "env=dev"))))
        assertEquals(false, permCovers(granted, perm("repo", listOf("delete"), listOf("branch=main"))), "action is not a subset")
        assertEquals(false, permCovers(granted, perm("git", listOf("read"), listOf("branch=main"))), "different resource")
        assertEquals(false, permCovers(granted, perm("repo", listOf("read"), emptyList())), "requested constraints are weaker")
    }

    @Test
    fun coverageRowsMarkEachRequestedPerm() {
        val granted = listOf(perm("repo", "read", "write"))
        val rows = permCoverageRows(
            granted,
            listOf(perm("repo", "read"), perm("repo", "delete"), perm("k8s", "read")),
        )
        assertEquals(listOf(true, false, false), rows.map { it.covered })
        assertEquals("repo", rows[1].requested.resource)
    }

    @Test
    fun grantSourceKindFollowsAssignment() {
        assertEquals("Domain", grantSourceKind("ACTIVITY_TO_OWN_ORDER_DOMAIN"))
        assertEquals("Domain", grantSourceKind("ORDER_TO_OWN_TASK_EXEC"))
        assertEquals("Scoped", grantSourceKind("ACTIVITY_TO_CHILD_DOMAIN"))
        assertEquals("Scoped", grantSourceKind("ORDER_TO_CHILD_SCOPED"))
        assertEquals("—", grantSourceKind("UNKNOWN"))
        val domain = listOf(perm("repo", "write"))
        val scoped = listOf(perm("repo", "read"))
        assertEquals(domain, grantSourcePerms("ORDER_TO_OWN_TASK_EXEC", domain, scoped))
        assertEquals(scoped, grantSourcePerms("ACTIVITY_TO_CHILD_SCOPED", domain, scoped))
        assertEquals(emptyList(), grantSourcePerms("UNKNOWN", domain, scoped))
    }

    @Test
    fun unassignedParentPermsListsOnlyWhatTheChildDoesNotHold() {
        val parent = listOf(perm("repo", listOf("read", "write"), listOf("branch=main")), perm("k8s", "read"))
        val child = listOf(perm("repo", listOf("read"), listOf("branch=main")))
        val unassigned = unassignedParentPerms(parent, child)
        assertEquals(2, unassigned.size, "partially held repo and absent k8s are both unassigned")
        assertEquals(emptyList(), unassignedParentPerms(parent, parent))
    }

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

    private fun modification(
        requester: ApiHierarchyEntityRef,
        target: ApiHierarchyEntityRef,
    ) = ApiHierarchyModification(
        id = "m1",
        target = target,
        requester = requester,
        approver = ApiHierarchyEntityRef("ACTIVITY", "parent"),
        expectedRevision = 0,
        status = "REQUESTED",
        modificationKind = "UPDATE",
        targetPath = "name",
        newValue = "new",
        reason = "理由",
    )

    @Test
    fun selfModificationIsDistinctFromParentModifyingChild() {
        val activity = ApiHierarchyEntityRef("ACTIVITY", "a1")
        val order = ApiHierarchyEntityRef("ORDER", "o1")
        val self = modification(activity, activity)
        val child = modification(order, order)
        val parentOnChild = modification(activity, order)
        assertEquals(true, isSelfModification(self))
        assertEquals(true, isSelfModification(child))
        assertEquals(false, isSelfModification(parentOnChild))
        assertEquals("自己改変 (親の承認)", modificationOriginLabel(self))
        assertEquals("子からの改変 (親が承認)", modificationOriginLabel(parentOnChild))
        assertEquals(
            "申請者 ACTIVITY/a1 · 承認者 ACTIVITY/parent · 対象 ORDER/o1",
            modificationActorsText(parentOnChild),
        )
    }
}
