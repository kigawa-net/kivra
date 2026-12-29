package net.kigawa.kivra.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 一覧と作成の path(ADR 0022 PR-E)。選択なし(null)は旧ルート、選択ありは別名ルート。 */
class ProjectApiPathTest {

    @Test
    fun withoutAProjectTheOldRoutesAreUsed() {
        assertEquals("/api/selfdev/orders", ProjectApi.orders(null))
        assertEquals("/api/selfdev/stop-requests?state=PENDING", ProjectApi.approvals(null))
        assertEquals("/api/selfdev/assignees", ProjectApi.assignees(null))
        assertEquals("/api/selfdev/memory", ProjectApi.memory(null))
    }

    @Test
    fun withAProjectTheAliasesAreUsed() {
        assertEquals("/api/projects/p1/orders", ProjectApi.orders("p1"))
        assertEquals("/api/projects/p1/approvals?state=PENDING", ProjectApi.approvals("p1"))
        assertEquals("/api/projects/p1/assignees", ProjectApi.assignees("p1"))
        assertEquals("/api/projects/p1/memory", ProjectApi.memory("p1"))
    }

    @Test
    fun creationsGoToTheProjectInTheirPath() {
        assertEquals("/api/projects/p1/orders", ProjectApi.orderCreate("p1"))
    }

    @Test
    fun aRunIsSubmittedOnTheAliasOfItsProjectAndOnTheOldRouteOnlyForUnassigned() {
        assertEquals("/api/projects/p1/runs", ProjectApi.runSubmit("p1"))
        assertEquals("/api/selfdev/tasks", ProjectApi.runSubmit("unassigned"))
    }

    @Test
    fun runDetailsUseTheOwnRouteAndTheAdminRouteAsFallback() {
        assertEquals("/api/runs/01M9H7ARJTKSRA3SEVN59DFWX5", ProjectApi.runDetail("01M9H7ARJTKSRA3SEVN59DFWX5"))
        assertEquals("/api/admin/runs/01M9H7ARJTKSRA3SEVN59DFWX5", ProjectApi.adminRunDetail("01M9H7ARJTKSRA3SEVN59DFWX5"))
        assertEquals("/api/runs/a%20b%2Fc", ProjectApi.runDetail("a b/c"))
        assertEquals("/api/admin/runs/a%20b%2Fc", ProjectApi.adminRunDetail("a b/c"))
    }

    @Test
    fun unassignedListsUseTheOldRoutesWithTheProjectIdQuery() {
        assertEquals("/api/selfdev/orders?projectId=unassigned", ProjectApi.orders("unassigned"))
        assertEquals("/api/selfdev/stop-requests?state=PENDING&projectId=unassigned", ProjectApi.approvals("unassigned"))
        assertEquals("/api/selfdev/memory?projectId=unassigned", ProjectApi.memory("unassigned"))
    }

    @Test
    fun withQueryJoinsWithAmpersandWhenThePathAlreadyHasAQuery() {
        assertEquals("/api/selfdev/memory?projectId=unassigned&limit=20", ProjectApi.withQuery(ProjectApi.memory("unassigned"), "limit=20"))
        assertEquals("/api/projects/p1/memory?limit=20", ProjectApi.withQuery(ProjectApi.memory("p1"), "limit=20"))
        assertEquals("/api/selfdev/memory?limit=20", ProjectApi.withQuery(ProjectApi.memory(null), "limit=20"))
    }

    @Test
    fun creationsNeverGoToTheUnassignedPseudoProject() {
        assertFailsWith<IllegalArgumentException> { ProjectApi.orderCreate("unassigned") }
    }

    @Test
    fun theProjectIdIsEncodedInThePath() {
        assertEquals("/api/projects/a%20b%2Fc/orders", ProjectApi.orders("a b/c"))
    }

    @Test
    fun taskRequestsAreAlwaysUnderTheirProject() {
        // 依頼(ADR 0025)はプロジェクトに属するので、旧ルートは無い。未分類でも呼べない。
        assertEquals("/api/projects/p1/requests", ProjectApi.taskRequests("p1"))
        assertEquals("/api/projects/p1/requests/r1", ProjectApi.taskRequest("p1", "r1"))
        assertEquals("/api/projects/p1/requests/r1/approve", ProjectApi.taskRequest("p1", "r1", "approve"))
        assertEquals("/api/projects/p1/requests/r1/reject", ProjectApi.taskRequest("p1", "r1", "reject"))
        assertEquals("/api/projects/p1/requests/r1/cancel", ProjectApi.taskRequest("p1", "r1", "cancel"))
        assertFailsWith<IllegalArgumentException> { ProjectApi.taskRequests("unassigned") }
        assertEquals("/api/projects/a%20b%2Fc/requests", ProjectApi.taskRequests("a b/c"))
        assertEquals("/api/projects/p1/requests/a%20b%2Fc", ProjectApi.taskRequest("p1", "a b/c"))
    }
}
