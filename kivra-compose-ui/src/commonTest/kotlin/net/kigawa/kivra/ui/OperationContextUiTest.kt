package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiMe
import net.kigawa.kivra.ui.api.ApiOperationUserActivity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OperationContextUiTest {
    @Test
    fun subjectOptionsContainOnlyLinkedActiveUserActivities() {
        val options = selectableSubjectOptions(
            listOf(
                ApiOperationUserActivity("user-backend", "Backend", "root", "ACTIVE"),
                ApiOperationUserActivity("user-ops", "Ops", "root", "ACTIVE"),
            ),
        )
        assertEquals(listOf("user-backend", "user-ops"), options.map { it.id })
        assertTrue(options.all { it.kind == ActingKind.ACTIVITY })
        assertEquals("Backend", options.first().label)
        // 認証ユーザー自身 (Operator) は候補にしない。空なら主体なし。
        assertTrue(selectableSubjectOptions(emptyList()).isEmpty())
    }

    @Test
    fun privilegedStartRequiresTheServerPermission() {
        assertTrue(canStartPrivilegedMode(ApiMe("enforce", "ADMIN", listOf("READ", "PRIVILEGED_MODE"))))
        assertFalse(canStartPrivilegedMode(ApiMe("enforce", "OPERATOR", listOf("READ", "ORDER_MANAGE"))))
        assertFalse(canStartPrivilegedMode(ApiMe("enforce", "VIEWER", listOf("READ"))))
        // OFF/SHADOW でもサーバーの実効権限に無ければ出さない (can() の常時 true を流用しない)。
        assertFalse(canStartPrivilegedMode(ApiMe("shadow", "OPERATOR", listOf("READ", "ORDER_MANAGE"))))
        assertTrue(canStartPrivilegedMode(ApiMe("off", "OPERATOR", listOf("READ", "ORDER_MANAGE", "PRIVILEGED_MODE"))))
        assertFalse(canStartPrivilegedMode(null))
    }

    @Test
    fun subjectLabelDistinguishesNormalPrivilegedAndNoSubject() {
        val normal = subjectOfOperationContext(false, "user-1", "Backend")
        assertEquals(ActingKind.ACTIVITY, normal.kind)
        assertEquals("user-1", normal.id)
        assertEquals("Backend", normal.label)

        val none = subjectOfOperationContext(false, null, null)
        assertEquals(ActingKind.ACTIVITY, none.kind)
        assertEquals("", none.id)
        assertEquals("操作主体なし", none.label)

        val privileged = subjectOfOperationContext(true, "user-1", "Backend")
        assertEquals(ActingKind.PRIVILEGED, privileged.kind)
        assertEquals("privileged", privileged.id)
        // 特権は User Activity としての操作ではなく、本人の管理操作として扱う。
        assertTrue(actingMatches(privileged, "any-activity"))
        assertFalse(actingMatches(privileged, null))
    }

    @Test
    fun contextSwitchLeavesInaccessibleDetailScreens() {
        assertEquals(
            Route.Page(NavDestination.Activities),
            safeRouteOnContextChange(Route.ActivityDetail("a1")),
        )
        assertEquals(
            Route.Page(NavDestination.Activities),
            safeRouteOnContextChange(Route.PlanDetail("p1")),
        )
        // 一覧は留まり、読み直しで新しい主体の内容だけを表示する。
        assertEquals(Route.Page(NavDestination.Plans), safeRouteOnContextChange(Route.Page(NavDestination.Plans)))
        assertEquals(Route.Page(NavDestination.Activities), safeRouteOnContextChange(Route.Page(NavDestination.Activities)))
    }
}
